#![windows_subsystem = "windows"]

mod browser;
mod hfx;
mod paths;
mod ui;

use anyhow::{bail, ensure, Context, Result};
use std::{
    collections::VecDeque,
    io,
    net::{IpAddr, Shutdown, SocketAddr, TcpStream},
    os::windows::{io::AsRawSocket, process::CommandExt},
    path::PathBuf,
    process::Command,
    sync::{
        atomic::{AtomicBool, AtomicU64, Ordering},
        mpsc, Arc, Mutex, OnceLock,
    },
    thread,
    time::{Duration, Instant},
};
use windows_sys::Win32::System::{Threading::CREATE_NO_WINDOW, IO::CancelIoEx};

#[derive(Default)]
struct State {
    secondary: OnceLock<SocketAddr>,
    cancelled: AtomicBool,
    sockets: Mutex<Vec<TcpStream>>,
    log: Mutex<VecDeque<String>>,
    bytes: AtomicU64,
}

#[derive(Clone, Default)]
pub struct Session(Arc<State>);

impl Session {
    pub fn track(&self, socket: &TcpStream) -> Result<()> {
        let mut sockets = self.0.sockets.lock().unwrap();
        ensure!(!self.stopped(), "连接已停止");
        sockets.push(socket.try_clone()?);
        Ok(())
    }

    pub fn stopped(&self) -> bool {
        self.0.cancelled.load(Ordering::Acquire)
    }

    pub fn status(&self, msg: impl Into<String>) {
        let mut log = self.0.log.lock().unwrap();
        if log.len() == 256 {
            log.pop_front();
        }
        log.push_back(msg.into().replace(['\r', '\n', '\0'], " "));
    }

    pub fn add_bytes(&self, n: u64) {
        self.0.bytes.fetch_add(n, Ordering::Relaxed);
    }

    pub fn shutdown(&self) {
        for socket in self.0.sockets.lock().unwrap().drain(..) {
            let _ = socket.shutdown(Shutdown::Both);
            // Best effort on Windows, where synchronous reads can remain pending.
            unsafe { CancelIoEx(socket.as_raw_socket() as _, std::ptr::null()) };
        }
    }

    fn stop(&self) {
        self.0.cancelled.store(true, Ordering::Release);
        self.shutdown();
    }
}

#[derive(Clone)]
struct Settings {
    address: String,
    port: u16,
    root: PathBuf,
    code: Option<String>,
}

enum Request {
    List(String),
    Get(String, PathBuf),
    Preview(String),
}

enum Event {
    List(String, Vec<browser::Entry>),
    Saved(PathBuf),
    Preview(String, Vec<u8>),
    Failed(String),
    Ended(String),
}

struct Worker {
    session: Session,
    commands: mpsc::Sender<Request>,
    events: mpsc::Receiver<Event>,
}

impl Worker {
    fn start(settings: Settings) -> Self {
        let session = Session::default();
        let (commands, rx) = mpsc::channel();
        let (tx, events) = mpsc::channel();
        let s = session.clone();
        thread::spawn(move || {
            let result = work(settings, &s, rx, &tx);
            s.shutdown();
            let reason = if s.stopped() {
                "已停止".to_owned()
            } else {
                match result {
                    Ok(()) => "连接已关闭".to_owned(),
                    Err(e) => format!("{e:#}"),
                }
            };
            let _ = tx.send(Event::Ended(reason));
        });
        Self {
            session,
            commands,
            events,
        }
    }
}

fn connect(address: SocketAddr, session: &Session) -> Result<TcpStream> {
    ensure!(!session.stopped(), "连接已停止");
    let socket = TcpStream::connect_timeout(&address, Duration::from_secs(3))?;
    socket.set_nodelay(true)?;
    session.track(&socket)?;
    Ok(socket)
}

fn work(
    settings: Settings,
    s: &Session,
    rx: mpsc::Receiver<Request>,
    tx: &mpsc::Sender<Event>,
) -> Result<()> {
    let mut primary = settings.address.as_str();
    if let Some((usb, lan)) = primary.split_once('+') {
        ensure!(
            settings.code.is_none() && (usb == "adb" || usb.starts_with("adb:")),
            "双路仅用于备份，请填写 adb+手机IP"
        );
        let ip: IpAddr = lan.trim().parse().context("请核对双路连接的手机 IP")?;
        ensure!(
            !ip.is_loopback() && !ip.is_multicast() && !ip.is_unspecified(),
            "请填写局域网手机 IP"
        );
        let _ = s.0.secondary.set(SocketAddr::new(ip, settings.port));
        primary = usb;
    }
    let target = Target::new(primary, settings.port)?;
    let root = paths::prepare(&settings.root)?;
    if let Some(code) = settings.code {
        s.status("正在与手机配对…");
        return browser::run(target.addr, &root, &code, s, rx, tx);
    }
    let mut waiting = false;
    while !s.stopped() {
        match connect(target.addr, s) {
            Ok(socket) => {
                let started = Instant::now();
                let result = hfx::run(socket, &root, s);
                s.shutdown();
                if s.stopped() {
                    break;
                }
                match result {
                    Ok(()) => s.status("本次会话完成，等待下一个任务"),
                    // ADB accepts locally even when the phone isn't listening.
                    Err(ref e)
                        if target.usb.is_some()
                            && started.elapsed() < Duration::from_secs(1)
                            && e.downcast_ref::<io::Error>().is_some_and(|e| {
                                matches!(
                                    e.kind(),
                                    io::ErrorKind::UnexpectedEof
                                        | io::ErrorKind::ConnectionAborted
                                        | io::ErrorKind::ConnectionReset
                                        | io::ErrorKind::BrokenPipe
                                )
                            }) =>
                    {
                        if !waiting {
                            s.status("等待手机发起备份或恢复…");
                        }
                        waiting = true;
                        pause(s);
                        continue;
                    }
                    Err(e) => s.status(format!("会话中断，将重新连接。{e:#}")),
                }
                waiting = false;
            }
            Err(e) => {
                if !waiting {
                    s.status(format!("等待手机发起备份或恢复…  {e}"));
                }
                waiting = true;
            }
        }
        pause(s);
    }
    Ok(())
}

fn pause(s: &Session) {
    for _ in 0..10 {
        if s.stopped() {
            return;
        }
        thread::sleep(Duration::from_millis(100));
    }
}

// Forward to a fresh ephemeral port. Never overwrite another program's mapping.
struct Forward {
    serial: String,
    port: u16,
}
struct Target {
    addr: SocketAddr,
    usb: Option<Forward>,
}

fn adb(serial: &str, args: &[&str]) -> Result<String> {
    let mut cmd = Command::new("adb.exe");
    cmd.creation_flags(CREATE_NO_WINDOW);
    if !serial.is_empty() {
        cmd.args(["-s", serial]);
    }
    let out = cmd
        .args(args)
        .output()
        .context("USB 模式需要已安装的 adb.exe，请配置 PATH 或换用局域网 IP")?;
    ensure!(
        out.status.success(),
        "ADB 连接失败，请检查 USB 调试和授权。{}",
        String::from_utf8_lossy(&out.stderr).trim()
    );
    Ok(String::from_utf8(out.stdout)?.trim().to_string())
}

impl Target {
    fn new(input: &str, port: u16) -> Result<Self> {
        ensure!(port != 0, "端口范围为 1–65535");
        if let Ok(ip) = input.parse::<IpAddr>() {
            ensure!(!ip.is_unspecified() && !ip.is_multicast(), "请输入手机 IP");
            return Ok(Self {
                addr: SocketAddr::new(ip, port),
                usb: None,
            });
        }
        let serial = if input.eq_ignore_ascii_case("adb") {
            adb("", &["get-serialno"])?
        } else if let Some(value) = input.strip_prefix("adb:") {
            value.to_string()
        } else {
            bail!("请输入手机 IP、adb 或 adb:设备序列号");
        };
        ensure!(
            !serial.is_empty() && serial != "unknown",
            "没有已授权的 ADB 设备"
        );
        let local: u16 = adb(&serial, &["forward", "tcp:0", &format!("tcp:{port}")])?
            .parse()
            .context("无法取得 ADB 转发端口")?;
        Ok(Self {
            addr: ([127, 0, 0, 1], local).into(),
            usb: Some(Forward {
                serial,
                port: local,
            }),
        })
    }
}

impl Drop for Forward {
    fn drop(&mut self) {
        let _ = adb(
            &self.serial,
            &["forward", "--remove", &format!("tcp:{}", self.port)],
        );
    }
}

fn main() {
    ui::run();
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{io::Read, net::TcpListener};

    #[test]
    fn stop_interrupts_idle_and_concurrent_readers() -> Result<()> {
        let listener = TcpListener::bind(("127.0.0.1", 0))?;
        let s = Session::default();
        let (done, rx) = mpsc::channel();
        let mut peers = Vec::new();
        for _ in 0..3 {
            let mut socket = connect(listener.local_addr()?, &s)?;
            peers.push(listener.accept()?.0);
            let done = done.clone();
            thread::spawn(move || {
                let _ = socket.read_exact(&mut [0; 4]);
                let _ = done.send(());
            });
        }
        thread::sleep(Duration::from_millis(100));
        s.stop();
        for _ in 0..3 {
            rx.recv_timeout(Duration::from_secs(2))?;
        }
        assert!(s.track(&peers[0]).is_err());
        Ok(())
    }
}
