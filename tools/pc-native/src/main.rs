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
    process::{Command, Stdio},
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
    adb: AtomicBool,
    auto_device: OnceLock<(String, u16)>,
    routes: hfx::Routes,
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
        self.0.routes.disconnect();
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
    browsing: bool,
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
            !settings.browsing && (usb == "adb" || usb.starts_with("adb:")),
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
    s.0.adb.store(target.usb.is_some(), Ordering::Relaxed);
    if let Some(usb) = &target.usb {
        if usb.auto && s.0.secondary.get().is_none() {
            let _ = s.0.auto_device.set((usb.serial.clone(), settings.port));
        }
    }
    let root = paths::prepare(&settings.root)?;
    if settings.browsing {
        s.status("正在连接手机文件互览…");
        return browser::run(target.addr, &root, s, rx, tx);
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
    auto: bool,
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

// Query only the device that owns this forwarding rule. A stale or unavailable
// device must never stall the HFX handshake or cause a scan of the LAN.
fn active_ipv4(serial: &str, session: &Session) -> Result<String> {
    let mut child = Command::new("adb.exe")
        .creation_flags(CREATE_NO_WINDOW)
        .args([
            "-s",
            serial,
            "shell",
            // Some Android ip implementations lack the one-line switch.
            "ip -o -4 addr show up 2>/dev/null || ip -4 addr show up",
        ])
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()?;
    let deadline = Instant::now() + Duration::from_secs(2);
    while child.try_wait()?.is_none() {
        if session.stopped() || Instant::now() >= deadline {
            let _ = child.kill();
            let _ = child.wait();
            bail!("读取手机网卡超时或已取消");
        }
        thread::sleep(Duration::from_millis(15));
    }
    let output = child.wait_with_output()?;
    ensure!(output.status.success(), "手机不支持查询活动 IPv4 地址");
    Ok(String::from_utf8(output.stdout)?)
}

fn adb_mode(input: &str) -> Result<(bool, Option<&str>)> {
    let (mode, serial) = input
        .split_once(':')
        .map_or((input, None), |(mode, s)| (mode, Some(s)));
    let auto = if mode.eq_ignore_ascii_case("adb") {
        true
    } else if mode.eq_ignore_ascii_case("adb-only") {
        false
    } else {
        bail!("请输入手机 IP、adb、adb-only 或 adb:设备序列号");
    };
    ensure!(
        !serial.is_some_and(|s| s.trim().is_empty()),
        "请填写 ADB 设备序列号"
    );
    Ok((auto, serial))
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
        let (auto, serial) = adb_mode(input)?;
        let serial = match serial {
            None => adb("", &["get-serialno"])?,
            Some(serial) => serial.to_string(),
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
                auto,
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
