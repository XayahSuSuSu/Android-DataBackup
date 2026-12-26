//! HFX v401. The phone owns the control socket's request/response order.
//! Keep this transport separate from the interactive, read-only browser.
use crate::{paths::resolve, Session};
use anyhow::{bail, ensure, Context, Result};
use socket2::SockRef;
use std::{
    collections::HashMap,
    fs::{self, Metadata},
    io::{BufWriter, Read, Write},
    net::TcpStream,
    path::{Path, PathBuf},
    time::{Duration, UNIX_EPOCH},
};

mod transfer;
use transfer::{Channels, Staged};
#[cfg(test)]
mod tests;

const VERSION: u32 = 401;
const MAX_CHANNELS: usize = 32;
const BLOCK: usize = 1024 * 1024;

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

fn handshake(ct: &mut TcpStream, session: &Session) -> Result<Channels> {
    let peer = ct.peer_addr()?;
    let timeout = Some(Duration::from_secs(15));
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
    for _ in 0..count {
        let name = ct.utf()?;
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
        let endpoint = session
            .0
            .secondary
            .get()
            .copied()
            .filter(|a| a.ip() == ip)
            .unwrap_or(peer);
        names.push((name, endpoint));
    }
    let mut sockets = Vec::with_capacity(count);
    let mut secondary_used = false;
    for (name, endpoint) in names {
        ensure!(!session.stopped(), "连接已取消");
        let socket = if endpoint == peer {
            TcpStream::connect_timeout(&peer, Duration::from_secs(5))
        } else {
            match TcpStream::connect_timeout(&endpoint, Duration::from_secs(2)) {
                Ok(stream) => {
                    secondary_used = true;
                    Ok(stream)
                }
                Err(_) => TcpStream::connect_timeout(&peer, Duration::from_secs(5)),
            }
        };
        let mut answer = vec![u8::from(socket.is_ok())];
        utf(&mut answer, &name)?;
        ct.write_all(&answer)?;
        let socket = socket?;
        session.track(&socket)?;
        socket.set_nodelay(true)?;
        let io_timeout = Some(Duration::from_secs(180));
        socket.set_read_timeout(io_timeout)?;
        socket.set_write_timeout(io_timeout)?;
        let options = SockRef::from(&socket);
        let _ = options.set_recv_buffer_size(4 * BLOCK);
        let _ = options.set_send_buffer_size(4 * BLOCK);
        ensure!(ct.flag()?, "手机拒绝数据通道");
        sockets.push(socket);
    }
    // The old receiver eagerly committed hundreds of MiB here. The native
    // receiver reuses exactly one transfer block per socket across commands.
    let _requested_megabytes = ct.int()?;
    let channels = Channels::new(sockets);
    ct.write_all(&[1])?;
    ensure!(ct.flag()?, "手机分配缓冲区失败");
    ct.write_all(&[0, 0, 0, 0, 0, 1, b'/'])?; // UNIX filesystem, virtual root
    ct.set_read_timeout(None)?;
    let route = match (session.0.secondary.get(), secondary_used) {
        (Some(_), true) if channels.uses_peer(peer) => " · USB + 局域网",
        (Some(_), true) => " · 局域网数据通道",
        (Some(_), false) => " · 未匹配局域网，使用 USB",
        _ => "",
    };
    session.status(format!("备份已连接 · {count} 条并行通道{route}"));
    Ok(channels)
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
    let mut streams: HashMap<String, Staged> = HashMap::new();
    while !session.stopped() {
        let op = ct.short()?;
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
                ct.write_all(&[1])?;
                break;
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
            _ => bail!("未知 HFX 命令 {op}"),
        }
    }
    Ok(())
}
