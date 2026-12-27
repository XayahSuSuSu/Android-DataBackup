//! HFX v401. The phone owns the control socket's request/response order.
//! Keep this transport separate from the interactive, read-only browser.
use crate::{paths::resolve, Session};
use anyhow::{bail, ensure, Context, Result};
use socket2::SockRef;
use std::{
    collections::{HashMap, HashSet},
    fs::{self, Metadata},
    io::{BufWriter, Read, Write},
    net::{IpAddr, Ipv4Addr, SocketAddr, TcpStream},
    os::windows::io::AsRawSocket,
    path::{Path, PathBuf},
    sync::atomic::{AtomicU64, AtomicUsize, Ordering},
    thread,
    time::{Duration, Instant, UNIX_EPOCH},
};

mod parallel;
mod transfer;
pub(crate) use transfer::PausedStream;
use transfer::{Channels, Staged};
#[cfg(test)]
mod tests;

const VERSION: u32 = 401;
const MAX_CHANNELS: usize = 32;
const BLOCK: usize = 1024 * 1024;
const DATA_TIMEOUT: Duration = Duration::from_secs(180);
const SKIP_MARKER: &str = "#HFX-SKIP1";
// Old Android peers supporting SKIP read and discard the root UTF string.
// Advertising HFX2 in the capability word + "/#HFX3" in the root UTF string
// enables full 4-way compatibility between HFX2 and HFX3 peers.
const HFX2: u32 = 0x4846_5832;
const ROOT_CAPABILITIES: &str = "/#HFX3#PAR1#FLEX1#REPAIR1#ADB1";

// The accepted sockets do not change during a transfer. Save the handles of
// the direct connections once at handshake, without a syscall or a mutex for
// every block. Counters span reconnects, just like Session::bytes.
#[derive(Default)]
pub(super) struct Routes {
    active: [AtomicUsize; 2],
    bytes: [AtomicU64; 2],
    direct: [AtomicUsize; MAX_CHANNELS],
}

#[derive(Clone, Copy, Default, PartialEq)]
pub(super) struct RouteSample {
    pub channels: usize,
    pub bytes: u64,
}

impl Routes {
    pub(super) fn disconnect(&self) {
        for count in &self.active {
            count.store(0, Ordering::Relaxed);
        }
    }

    pub(super) fn samples(&self) -> [RouteSample; 2] {
        std::array::from_fn(|i| RouteSample {
            channels: self.active[i].load(Ordering::Relaxed),
            bytes: self.bytes[i].load(Ordering::Relaxed),
        })
    }

    fn register(
        &self,
        sockets: &[TcpStream],
        adb_peer: Option<SocketAddr>,
    ) -> Result<(usize, usize)> {
        let mut direct = 0;
        for socket in sockets {
            if Some(socket.peer_addr()?) != adb_peer {
                self.direct[direct].store(socket.as_raw_socket() as usize, Ordering::Relaxed);
                direct += 1;
            }
        }
        let adb = sockets.len() - direct;
        self.active[0].store(adb, Ordering::Relaxed);
        self.active[1].store(direct, Ordering::Relaxed);
        Ok((adb, direct))
    }
}

impl Session {
    fn add_channel_bytes(&self, wire: &TcpStream, n: u64) {
        let routes = if self.1 == 0 {
            &self.0.routes
        } else {
            &self.slot().routes
        };
        let direct = !self.0.adb.load(Ordering::Relaxed)
            || routes.direct[..routes.active[1].load(Ordering::Relaxed)]
                .iter()
                .any(|h| h.load(Ordering::Relaxed) == wire.as_raw_socket() as usize);
        self.0.routes.bytes[usize::from(direct)].fetch_add(n, Ordering::Relaxed);
        self.add_bytes(n);
    }
}

/// The command asks the selected ADB transport for UP interfaces only.
fn active_addresses(output: &str) -> impl Iterator<Item = (u8, &str, Ipv4Addr)> {
    let mut current = None;
    output.lines().filter_map(move |line| {
        let mut words = line.split_whitespace();
        let first = words.next()?;
        let iface = if first == "inet" {
            current?
        } else {
            first.strip_suffix(':')?.parse::<u32>().ok()?;
            current = None;
            let name = words.next()?.trim_end_matches(':').split('@').next()?;
            let next = words.next()?;
            if next.starts_with('<') {
                if next
                    .trim_matches(['<', '>'])
                    .split(',')
                    .any(|flag| flag == "UP")
                    && !line.contains("state DOWN")
                {
                    current = Some(name);
                }
                return None;
            }
            if next != "inet" {
                return None;
            }
            name
        };
        let rank = if ["wlan", "wifi", "swlan", "ap_br_wlan", "ap0"]
            .iter()
            .any(|p| iface.starts_with(p))
        {
            0
        } else if ["eth", "rndis", "ncm", "usb"]
            .iter()
            .any(|p| iface.starts_with(p))
        {
            1
        } else {
            return None;
        };
        let addr = words.next()?.split('/').next()?.parse::<Ipv4Addr>().ok()?;
        if addr.is_loopback()
            || addr.is_multicast()
            || addr.is_unspecified()
            || addr.is_broadcast()
            || words.any(|w| matches!(w, "tentative" | "deprecated" | "dadfailed" | "DOWN"))
        {
            return None;
        }
        Some((rank, iface, addr))
    })
}

fn wifi_address(output: &str) -> Option<Ipv4Addr> {
    active_addresses(output)
        .find(|(rank, _, _)| *rank == 0)
        .map(|(_, _, ip)| ip)
}

/// For the file browser, which may listen on WLAN instead of USB loopback.
/// No host discovery or probing beyond the phone selected for ADB.
pub(crate) fn device_wifi(serial: &str, session: &Session) -> Option<Ipv4Addr> {
    wifi_address(&crate::active_ipv4(serial, session).ok()?)
}

fn is_adb_channel(name: &str) -> bool {
    name == "USB_ADB" || name.starts_with("USB_ADB_")
}

fn base_iface_name(name: &str) -> &str {
    if is_adb_channel(name) {
        return name;
    }
    if let Some((base, suffix)) = name.rsplit_once('_') {
        if !suffix.is_empty() && suffix.bytes().all(|b| b.is_ascii_digit()) {
            return base;
        }
    }
    name
}

fn is_usb_tether(iface: &str) -> bool {
    let lower = iface.to_ascii_lowercase();
    if lower == "usb_adb" || lower.starts_with("usb_adb_") {
        return false;
    }
    ["rndis", "ncm", "usb"].iter().any(|p| lower.starts_with(p))
}

pub(crate) fn usb_tether_ipv4s(output: &str) -> Vec<Ipv4Addr> {
    let mut seen = HashSet::new();
    let mut ips = Vec::new();
    for (_, iface, ip) in active_addresses(output) {
        if is_usb_tether(iface) && seen.insert(ip) {
            ips.push(ip);
        }
    }
    ips
}

/// HFX only trusts interface/address pairs present both on the selected ADB
/// device and in this handshake. Never follow addresses from a network peer.
fn verified_lans(
    output: &str,
    offered: &[(String, IpAddr)],
    port: u16,
) -> Vec<(String, SocketAddr)> {
    let mut matches: Vec<(u8, String, SocketAddr)> = Vec::new();
    let mut seen: HashSet<(String, SocketAddr)> = HashSet::new();
    for (rank, iface, addr) in active_addresses(output) {
        let ip = IpAddr::V4(addr);
        if offered.iter().any(|(name, offered_ip)| {
            (name == iface || base_iface_name(name) == iface) && *offered_ip == ip
        }) {
            let endpoint = SocketAddr::new(ip, port);
            if seen.insert((iface.to_string(), endpoint)) {
                matches.push((rank, iface.to_string(), endpoint));
            }
        }
    }
    matches.sort_by(|a, b| a.0.cmp(&b.0).then_with(|| a.1.cmp(&b.1)));
    matches
        .into_iter()
        .map(|(_, iface, endpoint)| (iface, endpoint))
        .collect()
}

#[cfg(test)]
fn verified_lan<'a>(
    output: &str,
    offered: &'a [(String, IpAddr)],
    port: u16,
) -> Option<(&'a str, SocketAddr)> {
    let (iface, endpoint) = verified_lans(output, offered, port).into_iter().next()?;
    let (name, _) = offered.iter().find(|(name, ip)| {
        (name == &iface || base_iface_name(name) == iface) && *ip == endpoint.ip()
    })?;
    Some((name.as_str(), endpoint))
}

// Reread the selected phone's addresses on every handshake. ADB can return
// before Android publishes the NCM address after a USB configuration change.
fn discover_lans(
    session: &Session,
    offered: &[(String, IpAddr)],
    port: u16,
    mut read: impl FnMut() -> Result<String>,
) -> Result<Vec<(String, SocketAddr)>> {
    if offered.iter().all(|(_, ip)| ip.is_loopback()) {
        return Ok(Vec::new());
    }
    let expect_usb = offered
        .iter()
        .any(|(name, ip)| is_usb_tether(name) && !ip.is_loopback());
    let deadline = Instant::now() + Duration::from_secs(2);
    let mut best = Vec::new();
    loop {
        ensure!(!session.stopped(), "连接已取消");
        let result = read().map(|output| verified_lans(&output, offered, port));
        if let Ok(found) = &result {
            if !expect_usb || found.iter().any(|(name, _)| is_usb_tether(name)) {
                return result;
            }
            best.clone_from(found);
        }
        if !expect_usb || Instant::now() >= deadline {
            return if best.is_empty() { result } else { Ok(best) };
        }
        thread::sleep(Duration::from_millis(150));
    }
}

fn secondary_endpoints(
    session: &Session,
    offered: &[(String, IpAddr)],
) -> Vec<(Option<String>, SocketAddr)> {
    if let Some(&addr) = session.0.secondary.get() {
        if !offered.iter().any(|(_, ip)| *ip == addr.ip()) {
            session.status(format!("手机未公布指定 IP {}，跳过该直连地址", addr.ip()));
            return Vec::new();
        }
        return vec![(None, addr)];
    }
    let Some((serial, port)) = session.0.auto_device.get() else {
        return Vec::new();
    };
    if offered.iter().all(|(_, ip)| ip.is_loopback()) {
        session.status("手机仅启用了 ADB。启用 Wi-Fi 或 USB 共享后可自动多路加速");
        return Vec::new();
    }
    match discover_lans(session, offered, *port, || {
        crate::active_ipv4(serial, session)
    }) {
        Ok(found) => {
            if found.is_empty() {
                session.status("未匹配到手机已启用的局域网地址");
                Vec::new()
            } else {
                let summary: Vec<String> = found
                    .iter()
                    .map(|(name, addr)| format!("{name} ({})", addr.ip()))
                    .collect();
                session.status(format!("自动识别手机网卡 {}", summary.join(", ")));
                found
                    .into_iter()
                    .map(|(name, addr)| (Some(name), addr))
                    .collect()
            }
        }
        Err(e) => {
            session.status(format!("自动识别手机网络失败。{e}"));
            Vec::new()
        }
    }
}

/// Map announced interfaces to approved endpoints. With a legacy phone every
/// entry must have a socket. Modern phones explicitly allow redundant routes
/// to be skipped. An ADB control connection does not imply permission to
/// transfer the payload over ADB if no loopback data channels were offered.
fn plan_endpoints(
    offered: &[(String, IpAddr)],
    peer: SocketAddr,
    adb: bool,
    secondaries: &[(Option<String>, SocketAddr)],
    can_skip: bool,
) -> Vec<Option<SocketAddr>> {
    let mut chosen: Vec<_> = offered
        .iter()
        .map(|(name, ip)| {
            if adb && is_adb_channel(name) && ip.is_loopback() {
                return Some(peer);
            }
            let base = base_iface_name(name);
            if let Some((_, confirmed)) = secondaries.iter().find(|(iface_opt, addr)| {
                addr.ip() == *ip
                    && iface_opt
                        .as_deref()
                        .is_none_or(|iface| iface == name || iface == base)
            }) {
                Some(*confirmed)
            } else if !can_skip || (!adb && peer.ip() == *ip) {
                Some(peer)
            } else {
                None
            }
        })
        .collect();
    if !adb && !chosen.is_empty() && chosen.iter().all(Option::is_none) {
        chosen[0] = Some(peer);
    }
    chosen
}

#[cfg(test)]
fn endpoints(
    offered: &[(String, IpAddr)],
    peer: SocketAddr,
    adb: bool,
    secondary: Option<SocketAddr>,
    can_skip: bool,
) -> Vec<Option<SocketAddr>> {
    let list: Vec<_> = secondary.into_iter().map(|addr| (None, addr)).collect();
    plan_endpoints(offered, peer, adb, &list, can_skip)
}

// DataByteChannel uses big endian integers and *standard* UTF-8, with a
// 16-bit byte length. Java DataInputStream's modified UTF-8 is incompatible.
trait WireRead: Read {
    fn field<const N: usize>(&mut self) -> Result<[u8; N]> {
        let mut bytes = [0; N];
        self.read_exact(&mut bytes)?;
        Ok(bytes)
    }
    fn flag(&mut self) -> Result<bool> {
        match self.field::<1>()?[0] {
            0 => Ok(false),
            1 => Ok(true),
            _ => bail!("HFX 布尔字段错误"),
        }
    }
    fn short(&mut self) -> Result<u16> {
        Ok(u16::from_be_bytes(self.field()?))
    }
    fn int(&mut self) -> Result<u32> {
        Ok(u32::from_be_bytes(self.field()?))
    }
    fn long(&mut self) -> Result<u64> {
        Ok(u64::from_be_bytes(self.field()?))
    }
    fn utf(&mut self) -> Result<String> {
        let mut encoded = vec![0; self.short()? as usize];
        self.read_exact(&mut encoded)?;
        Ok(String::from_utf8(encoded)?)
    }
}
impl<T: Read> WireRead for T {}

fn utf(out: &mut impl Write, s: &str) -> Result<()> {
    out.write_all(&u16::try_from(s.len())?.to_be_bytes())?;
    out.write_all(s.as_bytes())?;
    Ok(())
}

fn failure(out: &mut impl Write, error: &anyhow::Error, resume: bool) -> Result<()> {
    let mut frame = vec![0];
    if resume {
        frame.extend(0u64.to_be_bytes());
    }
    utf(
        &mut frame,
        &format!("{error:#}").chars().take(2048).collect::<String>(),
    )?;
    out.write_all(&frame)?;
    Ok(())
}

fn connect_usb_tether(
    addr: SocketAddr,
    session: &Session,
    max_wait: Duration,
) -> std::io::Result<TcpStream> {
    let deadline = Instant::now() + max_wait;
    let mut warned_route_denied = false;
    loop {
        if session.stopped() {
            return Err(std::io::Error::from(std::io::ErrorKind::Interrupted));
        }
        if let IpAddr::V4(v4) = addr.ip() {
            crate::net_guard::protect_usb_tether_ip(v4, session, &mut warned_route_denied);
        }
        let remaining = deadline.saturating_duration_since(Instant::now());
        if remaining.is_zero() {
            return Err(std::io::Error::from(std::io::ErrorKind::TimedOut));
        }
        match TcpStream::connect_timeout(&addr, remaining.min(Duration::from_millis(1200))) {
            Ok(stream) => {
                if let IpAddr::V4(v4) = addr.ip() {
                    crate::net_guard::protect_usb_tether_ip(v4, session, &mut warned_route_denied);
                }
                return Ok(stream);
            }
            Err(err) => {
                if session.stopped() || Instant::now() >= deadline {
                    return Err(err);
                }
                for _ in 0..5 {
                    if session.stopped() || Instant::now() >= deadline {
                        return Err(err);
                    }
                    thread::sleep(Duration::from_millis(50));
                }
            }
        }
    }
}

fn handshake(ct: &mut TcpStream, session: &Session) -> Result<Channels> {
    let peer = ct.peer_addr()?;
    let timeout = Some(Duration::from_secs(25));
    ct.set_read_timeout(timeout)?;
    ct.set_write_timeout(timeout)?;
    ct.set_nodelay(true)?;
    let mut hello = b"HFXC".to_vec();
    hello.extend(VERSION.to_be_bytes());
    ct.write_all(&hello)?;
    if !ct.flag()? {
        bail!("HFX 版本不一致，手机 v{}，电脑 v{VERSION}", ct.int()?);
    }
    let count = ct.int()? as usize;
    ensure!((1..=MAX_CHANNELS).contains(&count), "HFX 通道数错误");
    let mut names = Vec::with_capacity(count);
    let mut can_skip = false;
    for i in 0..count {
        let mut name = ct.utf()?;
        if i == 0 && name.ends_with(SKIP_MARKER) {
            can_skip = true;
            name.truncate(name.len() - SKIP_MARKER.len());
        }
        // The handset can only use the endpoints explicitly approved by
        // the operator. Never follow an arbitrary address sent by a peer.
        let ip = match ct.field::<1>()?[0] {
            4 => std::net::IpAddr::from(ct.field::<4>()?),
            16 => std::net::IpAddr::from(ct.field::<16>()?),
            _ => bail!("HFX 地址长度错误"),
        };
        let bind_len = ct.field::<1>()?[0] as usize;
        ensure!(matches!(bind_len, 0 | 4 | 16), "HFX 绑定地址长度错误");
        ct.read_exact(&mut [0; 16][..bind_len])?;
        names.push((name, ip));
    }
    let adb = session.0.adb.load(Ordering::Relaxed);
    let secondaries = secondary_endpoints(session, &names);
    let mut warned_route_denied = false;
    for (iface_opt, addr) in &secondaries {
        if iface_opt.as_deref().is_some_and(is_usb_tether) {
            if let IpAddr::V4(v4) = addr.ip() {
                crate::net_guard::protect_usb_tether_ip(v4, session, &mut warned_route_denied);
            }
        }
    }
    let plan = plan_endpoints(&names, peer, adb, &secondaries, can_skip);
    if adb && secondaries.is_empty() && names.iter().any(|(_, ip)| !ip.is_loopback()) {
        if !can_skip {
            session.status("旧版手机需保留全部通道，局域网通道也将使用 ADB");
        } else if session.0.auto_device.get().is_none()
            && session.0.secondary.get().is_none()
            && plan.contains(&Some(peer))
        {
            session.diagnostic("link state=adb_locked");
            session.status("已锁定 ADB。要跟随手机切换 NCM，请将电脑地址改为 adb");
        }
    } else if !adb && names.iter().all(|(_, ip)| *ip != peer.ip()) {
        session.status(format!("未匹配手机网卡，使用手填 IP {} 直连", peer.ip()));
    }
    let mut sockets = Vec::with_capacity(count);
    let mut failed_direct: HashSet<SocketAddr> = HashSet::new();
    let mut logged_direct: HashSet<(String, SocketAddr)> = HashSet::new();
    let mut usb_tether_connected = false;
    for (index, ((name, ip), endpoint)) in names.into_iter().zip(plan).enumerate() {
        ensure!(!session.stopped(), "连接已取消");
        let base_name = base_iface_name(&name).to_string();
        let socket = match endpoint {
            Some(_)
                if adb
                    && can_skip
                    && usb_tether_connected
                    && is_adb_channel(&name)
                    && ip.is_loopback() =>
            {
                None
            }
            Some(addr) if addr != peer && failed_direct.contains(&addr) => {
                if can_skip {
                    None
                } else {
                    Some(TcpStream::connect_timeout(&peer, Duration::from_secs(5)))
                }
            }
            Some(addr) if addr != peer => {
                let dial = if is_usb_tether(&base_name) && !usb_tether_connected {
                    connect_usb_tether(addr, session, Duration::from_secs(8))
                } else {
                    TcpStream::connect_timeout(&addr, Duration::from_secs(2))
                };
                match dial {
                    Ok(stream) => {
                        if is_usb_tether(&base_name) {
                            if !usb_tether_connected {
                                session.diagnostic(if base_name.starts_with("ncm") {
                                    "link state=ncm_connected"
                                } else {
                                    "link state=tether_connected"
                                });
                            }
                            usb_tether_connected = true;
                        }
                        if logged_direct.insert((base_name.clone(), addr)) {
                            session.status(format!("已直连 {addr}，手机网卡 {base_name}"));
                        }
                        Some(Ok(stream))
                    }
                    Err(e) => {
                        failed_direct.insert(addr);
                        if logged_direct.insert((base_name.clone(), addr)) {
                            session.status(format!("直连 {addr} 失败。{e}"));
                        }
                        if can_skip {
                            None
                        } else {
                            Some(TcpStream::connect_timeout(&peer, Duration::from_secs(5)))
                        }
                    }
                }
            }
            Some(_) => Some(TcpStream::connect_timeout(&peer, Duration::from_secs(5))),
            None => None,
        };
        let Some(socket) = socket else {
            let mut skip = vec![0];
            if sockets.is_empty() && index + 1 == count {
                // Sending SKIP for the final channel with no accepted sockets
                // cannot succeed. Explicitly end the handshake on both peers.
                utf(&mut skip, &name)?;
                ct.write_all(&skip)?;
                bail!("手机未启用 ADB 数据通道，且没有可用的直连通道");
            }
            utf(&mut skip, SKIP_MARKER)?;
            ct.write_all(&skip)?;
            ensure!(ct.flag()?, "手机拒绝跳过未使用的通道");
            continue;
        };
        let mut answer = vec![u8::from(socket.is_ok())];
        utf(&mut answer, &name)?;
        ct.write_all(&answer)?;
        let socket = socket?;
        session.track(&socket)?;
        socket.set_nodelay(true)?;
        let io_timeout = Some(DATA_TIMEOUT);
        socket.set_read_timeout(io_timeout)?;
        socket.set_write_timeout(io_timeout)?;
        let options = SockRef::from(&socket);
        let _ = options.set_recv_buffer_size(8 * BLOCK);
        let _ = options.set_send_buffer_size(8 * BLOCK);
        ensure!(ct.flag()?, "手机拒绝数据通道");
        sockets.push(socket);
    }
    // The old receiver eagerly committed hundreds of MiB here. The native
    // receiver reuses exactly one transfer block per socket across commands.
    let _requested_megabytes = ct.int()?;
    ct.write_all(&[1])?;
    ensure!(ct.flag()?, "手机分配缓冲区失败");
    // Always keep HFX2 in the capability word so old Android peers stay on op 26,
    // NewLink peers inspect the root tag for HFX3 and optional PAR1 (op 28).
    let root: &[u8] = if can_skip {
        let mut buf = Vec::with_capacity(12);
        buf.extend_from_slice(&HFX2.to_be_bytes());
        utf(&mut buf, ROOT_CAPABILITIES)?;
        ct.write_all(&buf)?;
        &[]
    } else {
        &[0, 0, 0, 0, 0, 1, b'/']
    };
    if !root.is_empty() {
        ct.write_all(root)?;
    }
    ct.set_read_timeout(None)?;
    ensure!(!sockets.is_empty(), "没有可用的传输通道");
    let (usb, direct) = session.0.routes.register(&sockets, adb.then_some(peer))?;
    session.status(format!(
        "备份已连接 · ADB {usb} 路 · IP 直连 {direct} 路 · 跳过 {} 路{}",
        count - sockets.len(),
        if can_skip { " · HFX2/HFX3" } else { "" }
    ));
    Ok(Channels::new(sockets))
}

fn modified(meta: &Metadata) -> u64 {
    meta.modified()
        .ok()
        .and_then(|m| m.duration_since(UNIX_EPOCH).ok())
        .map_or(0, |t| t.as_millis() as u64)
}

fn path(root: &Path, name: &str) -> Result<PathBuf> {
    ensure!(
        !name
            .split('/')
            .any(|s| s.to_ascii_lowercase().ends_with(".hfxtmp")),
        "保留的临时文件名"
    );
    resolve(root, name)
}

fn target(root: &Path, name: &str) -> Result<PathBuf> {
    let p = path(root, name)?;
    ensure!(p != root, "不能修改备份根目录");
    Ok(p)
}

fn list(ct: &mut TcpStream, root: &Path) -> Result<()> {
    let name = ct.utf()?;
    let Ok(dir) = path(root, &name).and_then(|p| Ok(fs::read_dir(p)?)) else {
        ct.write_all(&(-1i32).to_be_bytes())?;
        return Ok(());
    };
    let mut entries = Vec::new();
    for item in dir {
        let item = item?;
        let Ok(child) = item.file_name().into_string() else {
            continue;
        };
        // The parent is already validated. Windows directory enumeration
        // carries each child's attributes, so avoid stat-ing every ancestor
        // again for every file in a large folder.
        if crate::paths::component(&child).is_err()
            || child.to_ascii_lowercase().ends_with(".hfxtmp")
        {
            continue;
        }
        let Ok(meta) = item.metadata() else { continue };
        if !crate::paths::is_link(&meta) {
            entries.push((child, meta));
        }
    }
    let mut out = BufWriter::with_capacity(64 * 1024, ct);
    out.write_all(&i32::try_from(entries.len())?.to_be_bytes())?;
    for (child, meta) in entries {
        let vpath = format!("{}/{child}", name.trim_end_matches('/'));
        utf(&mut out, &child)?;
        utf(&mut out, &vpath)?;
        out.write_all(&modified(&meta).to_be_bytes())?;
        out.write_all(&if meta.is_dir() { 0 } else { meta.len() }.to_be_bytes())?;
        out.write_all(&[u8::from(meta.is_dir())])?;
    }
    out.flush()?;
    Ok(())
}

fn stat(ct: &mut TcpStream, root: &Path) -> Result<()> {
    let mut frame = [0; 18];
    if let Some(meta) = path(root, &ct.utf()?).ok().and_then(|p| p.metadata().ok()) {
        frame[0] = 1;
        frame[1] = u8::from(meta.is_dir());
        if !meta.is_dir() {
            frame[2..10].copy_from_slice(&meta.len().to_be_bytes());
        }
        frame[10..].copy_from_slice(&modified(&meta).to_be_bytes());
    }
    ct.write_all(&frame)?;
    Ok(())
}

fn mutate(root: &Path, op: u16, from: &str, to: &str) -> Result<()> {
    match op {
        2 => {
            let p = target(root, from)?;
            if p.is_dir() {
                fs::remove_dir_all(p)?;
            } else {
                fs::remove_file(p)?;
            }
        }
        3 => fs::create_dir_all(path(root, &format!("{}/{to}", from.trim_end_matches('/')))?)?,
        5 => {
            let src = target(root, from)?;
            let dst = target(root, to)?;
            fs::create_dir_all(dst.parent().context("目标目录无效")?)?;
            fs::rename(src, dst)?;
        }
        _ => unreachable!(),
    }
    Ok(())
}

/// One connection. The caller owns retry, cancellation and ADB forwarding.
pub fn run(mut ct: TcpStream, root: &Path, session: &Session) -> Result<()> {
    let mut channels = handshake(&mut ct, session)?;
    let mut workers = parallel::Workers::new(session);
    let mut streams: HashMap<String, Staged> = HashMap::new();
    while !session.stopped() {
        let op = ct.short()?;
        if matches!(op, 10 | 20 | 24 | 25) {
            // A new upload supersedes the one resumable archive in this session.
            let previous = session.slot().resume.lock().unwrap().take();
            drop(previous);
        }
        match op {
            0 => break,
            1 => list(&mut ct, root)?,
            2 | 3 | 5 => {
                let from = ct.utf()?;
                let to = if op == 2 { String::new() } else { ct.utf()? };
                let result = mutate(root, op, &from, &to);
                ct.write_all(&[u8::from(result.is_ok())])?;
                if let Err(e) = result {
                    session.status(format!("文件操作失败 · {e:#}"));
                }
            }
            4 => stat(&mut ct, root)?,
            6 => {
                // A clean detach ends this backup. Transport loss instead
                // preserves each slot for its matching UUID on reconnect.
                drop(workers);
                for slot in &session.0.transfers[1..] {
                    let previous = slot.resume.lock().unwrap().take();
                    drop(previous);
                }
                ct.write_all(&[1])?;
                return Ok(());
            }
            10 => channels.receive_files(&mut ct, root, session)?,
            11 => channels.send_files(&mut ct, root, session)?,
            20 | 24 => {
                let id = ct.utf()?;
                let dest = ct.utf()?;
                let mtime = ct.long()?;
                let resume = op == 24;
                let opened = (|| -> Result<_> {
                    ensure!(
                        streams.len() < 32 || streams.contains_key(&id),
                        "分片会话过多"
                    );
                    streams.remove(&id);
                    let stage = Staged::open(root, &dest, mtime, Some(resume))?;
                    let offset = stage.len()?;
                    streams.insert(id, stage);
                    Ok(offset)
                })();
                match opened {
                    Ok(offset) => {
                        ct.write_all(&[1])?;
                        if resume {
                            ct.write_all(&offset.to_be_bytes())?;
                        }
                        session.status(format!("分片接收 · {dest}"));
                    }
                    Err(err) => failure(&mut ct, &err, resume)?,
                }
            }
            21 => {
                let id = ct.utf()?;
                channels.append(&mut ct, streams.get_mut(&id), &id, session)?;
            }
            22 => {
                let id = ct.utf()?;
                let size = ct.long()?;
                let result = streams
                    .remove(&id)
                    .context("找不到分片会话")
                    .and_then(|stage| stage.commit(size));
                match result {
                    Ok(()) => {
                        ct.write_all(&[1])?;
                        session.status("分片备份已保存");
                    }
                    Err(err) => failure(&mut ct, &err, false)?,
                }
            }
            23 => {
                let id = ct.utf()?;
                let mut ok = true;
                if let Some(stage) = streams.remove(&id) {
                    ok = stage.abort().is_ok();
                }
                ct.write_all(&[u8::from(ok)])?;
            }
            25 => channels.continuous(&mut ct, root, session)?,
            26 => channels.windowed(&mut ct, root, session, false)?,
            27 => channels.windowed(&mut ct, root, session, true)?,
            28 | 29 => workers.open(&mut ct, &channels, root, op == 29)?,
            30 => workers.repair(&mut ct, &channels)?,
            _ => bail!("未知 HFX 命令 {op}"),
        }
    }
    Ok(())
}
