#![windows_subsystem = "windows"]

mod browser;
#[cfg(feature = "bundled-adb")]
mod bundled_adb;
mod diagnostics;
mod hfx;
mod net_guard;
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
    probing_usb: AtomicBool,
    usb_routes: Mutex<net_guard::UsbRouteGuard>,
    routes: hfx::Routes,
    transfers: [TransferSlot; 5],
    diagnostics: diagnostics::TransferLog,
    secondary: OnceLock<SocketAddr>,
    cancelled: AtomicBool,
    log: Mutex<VecDeque<String>>,
    bytes: AtomicU64,
}

// Slot 0 is the original connection. Each additional archive owns its own
// socket lifetime and checkpoint, including across a control reconnect.
#[derive(Default)]
struct TransferSlot {
    resume: Mutex<Option<hfx::PausedStream>>,
    sockets: Mutex<Vec<TcpStream>>,
    routes: hfx::Routes,
}

#[derive(Clone, Default)]
pub struct Session(Arc<State>, usize);

impl Session {
    fn slot(&self) -> &TransferSlot {
        &self.0.transfers[self.1]
    }

    fn has_resume(&self) -> bool {
        self.0.transfers.iter().any(|slot| slot.resume.lock().unwrap().is_some())
    }

    pub fn track(&self, socket: &TcpStream) -> Result<()> {
        let mut sockets = self.slot().sockets.lock().unwrap();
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

    // Only structured counters and lifecycle events belong in the on-disk log.
    // UI status messages may contain paths, ADB serials and network addresses.
    fn diagnostic(&self, msg: &str) {
        if self.1 == 0 {
            self.0.diagnostics.record(msg);
        } else {
            self.0.diagnostics.record(&format!("{msg} slot={}", self.1));
        }
    }

    pub fn shutdown(&self) {
        self.0.routes.disconnect();
        for slot in &self.0.transfers {
            Self::close_slot(slot);
        }
    }

    fn close_slot(slot: &TransferSlot) {
        for socket in slot.sockets.lock().unwrap().drain(..) {
            Self::cancel_socket(&socket);
        }
    }

    // Winsock shutdown prevents new reads but a synchronous recv already in
    // flight on another thread can stay blocked until the peer sends a FIN.
    fn cancel_socket(socket: &TcpStream) {
        let _ = socket.shutdown(Shutdown::Both);
        // SAFETY: the borrowed socket remains open throughout the cancellation.
        unsafe { CancelIoEx(socket.as_raw_socket() as _, std::ptr::null()) };
    }

    fn stop(&self) {
        self.0.cancelled.store(true, Ordering::Release);
        self.shutdown();
        // shutdown() is also used between connections, where the staged
        // file must survive. Only an explicit stop or worker exit discards it.
        for slot in &self.0.transfers {
            let paused = slot.resume.lock().unwrap().take();
            drop(paused);
        }
        // Serialize restoration with both the background probe and the handshake.
        if let Err(err) = self.0.usb_routes.lock().unwrap().restore() {
            self.status(format!("未能恢复 USB 网卡跃点数，Windows 错误 {err}"));
        }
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
    RootReady(PathBuf),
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
            if !settings.browsing {
                s.0.diagnostics.start();
            }
            let result = work(settings, &s, rx, &tx);
            let reason = if s.stopped() {
                "已停止".to_owned()
            } else {
                match result {
                    Ok(()) => "连接已关闭".to_owned(),
                    Err(e) => format!("{e:#}"),
                }
            };
            s.stop();
            s.0.diagnostics.finish();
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
    let mut target = Target::new(primary, settings.port, s)?;
    let usb_mode = target.usb.is_some();
    s.0.adb.store(usb_mode, Ordering::Relaxed);
    let root = paths::prepare(&settings.root)?;
    // Keep the selected spelling, not the canonical Windows extended path.
    let _ = tx.send(Event::RootReady(settings.root));
    if let Some(usb) = &target.usb {
        if usb.mode == AdbMode::Auto && s.0.secondary.get().is_none() {
            let _ = s.0.auto_device.set((usb.serial.clone(), settings.port));
            if !settings.browsing {
                spawn_usb_route_guard(usb.serial.clone(), s.clone());
            }
        }
    }
    if settings.browsing {
        s.status("正在连接手机文件互览…");
        return browser::run(target.addr, &root, s, rx, tx);
    }
    let mut waiting = false;
    let mut last_forward = Instant::now();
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
                        if usb_mode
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
                        // A stale local ADB listener can accept then immediately
                        // close every socket after a USB reset. While a stream
                        // is paused, periodically renew the mapping even if the
                        // local connect() itself keeps succeeding.
                        if last_forward.elapsed() >= Duration::from_secs(5)
                            && s.has_resume()
                        {
                            target = target.reconnect(settings.port, s)?;
                            last_forward = Instant::now();
                            waiting = false;
                            continue;
                        }
                        if !waiting {
                            s.status("等待手机发起备份或恢复…");
                        }
                        waiting = true;
                        pause(s);
                        continue;
                    }
                    Err(e) => {
                        s.status(format!("会话中断，将重新连接。{e:#}"));
                        s.diagnostic("link state=interrupted");
                        if usb_mode {
                            target = target.reconnect(settings.port, s)?;
                            last_forward = Instant::now();
                            waiting = false;
                            continue;
                        }
                    }
                }
                waiting = false;
            }
            Err(e) => {
                if usb_mode {
                    target = target.reconnect(settings.port, s)?;
                    last_forward = Instant::now();
                    waiting = false;
                    continue;
                }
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

fn spawn_usb_route_guard(serial: String, session: Session) {
    if session.0.probing_usb.swap(true, Ordering::AcqRel) {
        return;
    }
    thread::spawn(move || {
        let mut warned_denied = false;
        let deadline = Instant::now() + Duration::from_secs(8);
        while !session.stopped() && Instant::now() < deadline {
            // ADB may reappear before Android publishes the NCM address or
            // before DHCP finishes on Windows.
            let ips = active_ipv4(&serial, &session)
                .map(|output| hfx::usb_tether_ipv4s(&output))
                .unwrap_or_default();
            let mut need_retry = ips.is_empty();
            for ip in ips {
                if matches!(
                    net_guard::protect_usb_tether_ip(ip, &session, &mut warned_denied),
                    net_guard::RouteGuardOutcome::NotReady
                ) {
                    need_retry = true;
                }
            }
            if !need_retry {
                break;
            }
            for _ in 0..20 {
                if session.stopped() || Instant::now() >= deadline {
                    break;
                }
                thread::sleep(Duration::from_millis(100));
            }
        }
        session.0.probing_usb.store(false, Ordering::Release);
    });
}

// Forward to a fresh ephemeral port. Never overwrite another program's mapping.
struct Forward {
    serial: String,
    port: u16,
    mode: AdbMode,
}
struct Target {
    addr: SocketAddr,
    usb: Option<Forward>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum AdbMode {
    Auto,
    Only,
    Burst,
}

fn adb_command(mode: AdbMode) -> Result<Command> {
    #[cfg(feature = "bundled-adb")]
    let mut cmd = bundled_adb::command().context("无法准备内置 ADB，请检查当前用户的本地缓存目录")?;
    #[cfg(not(feature = "bundled-adb"))]
    let mut cmd = Command::new("adb.exe");
    cmd.creation_flags(CREATE_NO_WINDOW);
    // Only a newly launched ADB server can inherit this request. Never
    // restart an existing server or change the environment of other tools.
    if mode == AdbMode::Burst {
        cmd.env("ADB_BURST_MODE", "1");
    }
    Ok(cmd)
}

fn adb(mode: AdbMode, serial: &str, args: &[&str], session: Option<&Session>) -> Result<String> {
    ensure!(!session.is_some_and(Session::stopped), "连接已停止");
    let mut cmd = adb_command(mode)?;
    if !serial.is_empty() {
        cmd.args(["-s", serial]);
    }
    let mut child = cmd
        .args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .context("无法启动 ADB，请检查运行权限或换用局域网 IP")?;
    // A broken server or a disappearing handset must not block the retry
    // loop indefinitely. Removal in Forward::drop is best effort and short.
    let timeout = if session.is_some() {
        Duration::from_secs(5)
    } else {
        Duration::from_millis(750)
    };
    let deadline = Instant::now() + timeout;
    while child.try_wait()?.is_none() {
        if Instant::now() >= deadline || session.is_some_and(Session::stopped) {
            let _ = child.kill();
            let _ = child.wait();
            bail!("ADB 命令超时或已取消");
        }
        thread::sleep(Duration::from_millis(20));
    }
    let out = child.wait_with_output()?;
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
    let mut child = adb_command(AdbMode::Auto)?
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

fn adb_mode(input: &str) -> Result<(AdbMode, Option<&str>)> {
    let (mode, serial) = input
        .split_once(':')
        .map_or((input, None), |(mode, s)| (mode, Some(s)));
    let mode = if mode.eq_ignore_ascii_case("adb") {
        AdbMode::Auto
    } else if mode.eq_ignore_ascii_case("adb-only") {
        AdbMode::Only
    } else if mode.eq_ignore_ascii_case("adb-burst") {
        AdbMode::Burst
    } else {
        bail!("请输入手机 IP、adb、adb-only 或 adb-burst，可在 ADB 模式后加 :设备序列号");
    };
    ensure!(
        !serial.is_some_and(|s| s.trim().is_empty()),
        "请填写 ADB 设备序列号"
    );
    Ok((mode, serial))
}

// 'features' is filtered by the client. The already running server may
// have started without Burst, so check its own capabilities separately.
fn burst_status(mut query: impl FnMut(&str) -> Result<String>) -> &'static str {
    let supports = |raw: &str| {
        raw.split([',', ' ', '\t', '\r', '\n']).any(|s| s == "delayed_ack")
    };
    let Ok(host) = query("host-features") else {
        return "无法查询 ADB 服务的 Burst 状态，保留当前连接";
    };
    if !supports(&host) {
        return "当前 ADB 服务未启用或不支持 Burst，继续使用普通 ADB";
    }
    match query("features") {
        Ok(features) if supports(&features) => "ADB 服务和所选设备已支持 Burst（delayed_ack）",
        Ok(_) => "所选设备与 ADB 客户端未共同支持 Burst，继续使用普通 ADB",
        Err(_) => "无法确认所选设备的 Burst 状态，保留当前连接",
    }
}

impl Target {
    fn new(input: &str, port: u16, session: &Session) -> Result<Self> {
        ensure!(port != 0, "端口范围为 1–65535");
        if let Ok(ip) = input.parse::<IpAddr>() {
            ensure!(!ip.is_unspecified() && !ip.is_multicast(), "请输入手机 IP");
            return Ok(Self {
                addr: SocketAddr::new(ip, port),
                usb: None,
            });
        }
        let (mode, serial) = adb_mode(input)?;
        let serial = match serial {
            None => adb(mode, "", &["get-serialno"], Some(session))?,
            Some(serial) => serial.to_string(),
        };
        ensure!(
            !serial.is_empty() && serial != "unknown",
            "没有已授权的 ADB 设备"
        );
        match Self::forward(&serial, port, mode, session) {
            Ok(target) => Ok(target),
            // The handset may switch USB profiles between get-serialno and
            // the first forward. If we already know its identity, keep it.
            Err(err)
                if err.downcast_ref::<io::Error>().is_some_and(|e| {
                    matches!(
                        e.kind(),
                        io::ErrorKind::NotFound | io::ErrorKind::PermissionDenied
                    )
                }) =>
            {
                Err(err)
            }
            Err(_) => Self::wait_for_forward(serial, port, mode, session),
        }
    }

    fn reconnect(self, port: u16, session: &Session) -> Result<Self> {
        // Re-enumeration after an NCM/RNDIS switch invalidates the forward.
        // Never re-resolve bare "adb" to a different connected handset.
        let usb = self.usb.context("此连接不使用 ADB")?;
        let serial = usb.serial.clone();
        let mode = usb.mode;
        drop(usb);
        Self::wait_for_forward(serial, port, mode, session)
    }

    fn wait_for_forward(serial: String, port: u16, mode: AdbMode, session: &Session) -> Result<Self> {
        session.status("USB 正在重连，等待原设备的 ADB 恢复…");
        session.diagnostic("link state=reconnecting");
        loop {
            ensure!(!session.stopped(), "连接已停止");
            if let Ok(target) = Self::forward(&serial, port, mode, session) {
                if session.0.auto_device.get().is_some() {
                    spawn_usb_route_guard(serial, session.clone());
                }
                session.diagnostic("link state=forwarded");
                session.status("ADB 已重连，等待手机发起备份或恢复…");
                return Ok(target);
            }
            pause(session);
        }
    }

    fn forward(serial: &str, port: u16, mode: AdbMode, session: &Session) -> Result<Self> {
        let local: u16 = adb(
            mode,
            serial,
            &["forward", "tcp:0", &format!("tcp:{port}")],
            Some(session),
        )?
        .parse()
        .context("无法取得 ADB 转发端口")?;
        ensure!(local != 0, "ADB 返回了无效的转发端口");
        if mode == AdbMode::Burst {
            session.status(burst_status(|name| adb(mode, serial, &[name], Some(session))));
        }
        Ok(Self {
            addr: ([127, 0, 0, 1], local).into(),
            usb: Some(Forward {
                serial: serial.to_owned(),
                port: local,
                mode,
            }),
        })
    }
}

impl Drop for Forward {
    fn drop(&mut self) {
        let _ = adb(
            self.mode,
            &self.serial,
            &["forward", "--remove", &format!("tcp:{}", self.port)],
            None,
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
