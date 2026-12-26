//! DBF1: two separately authenticated, read-only request streams. No TCP
//! listener is needed on Windows. Directory frames are buffered, file contents
//! are streamed and no buffers scale with the size of a downloaded file.
use crate::{connect, paths, Event, Request, Session};
use anyhow::{bail, ensure, Context, Result};
use hmac::{Hmac, Mac};
use sha2::Sha256;
use std::{
    fs::{self, File},
    io::{self, BufReader, BufWriter, Read, Write},
    net::{SocketAddr, TcpStream},
    os::windows::ffi::OsStrExt,
    path::{Path, PathBuf},
    sync::mpsc::{self, Receiver, Sender},
    thread,
    time::{Duration, UNIX_EPOCH},
};
use windows_sys::Win32::Storage::FileSystem::MoveFileW;

const TIMEOUT: Duration = Duration::from_secs(60);
const MAX_ENTRIES: usize = 100_000;
pub(crate) const MAX_PREVIEW: u64 = 16 * 1024 * 1024;
#[cfg(test)]
mod tests;
const CHUNK: usize = 256 * 1024;

#[derive(Debug)]
pub(crate) struct Entry {
    pub name: String,
    pub directory: bool,
    pub size: u64,
    pub modified: i64,
}

fn field<const N: usize>(r: &mut impl Read) -> Result<[u8; N]> {
    let mut bytes = [0; N];
    r.read_exact(&mut bytes)?;
    Ok(bytes)
}

fn string(r: &mut impl Read) -> Result<String> {
    let n = u32::from_be_bytes(field(r)?) as usize;
    ensure!(n <= 65536, "字符串过长");
    let mut value = vec![0; n];
    r.read_exact(&mut value)?;
    Ok(String::from_utf8(value)?)
}

fn write_string(w: &mut impl Write, value: &str) -> Result<()> {
    ensure!(value.len() <= 65536, "字符串过长");
    w.write_all(&(value.len() as u32).to_be_bytes())?;
    w.write_all(value.as_bytes())?;
    Ok(())
}

fn sign(code: &str, label: &[u8], nonce: &[u8], client: &[u8], role: u8) -> Hmac<Sha256> {
    let mut mac = Hmac::new_from_slice(code.as_bytes()).unwrap();
    mac.update(label);
    mac.update(nonce);
    mac.update(client);
    mac.update(&[role]);
    mac
}

fn pair(addr: SocketAddr, code: &str, role: u8, s: &Session) -> Result<TcpStream> {
    let mut socket = connect(addr, s).context("请先在手机上开启文件互览，并核对地址和端口")?;
    socket.set_read_timeout(Some(Duration::from_secs(6)))?;
    socket.set_write_timeout(Some(TIMEOUT))?;
    ensure!(
        &field::<4>(&mut socket)? == b"DBF1",
        "端口不匹配，请使用文件互览端口"
    );
    let nonce = field::<32>(&mut socket)?;
    let mut client = [0; 32];
    getrandom::fill(&mut client).map_err(|_| anyhow::anyhow!("无法生成随机数"))?;
    let mut proof = vec![role];
    proof.extend(client);
    proof.extend(
        sign(code, b"PC", &nonce, &client, role)
            .finalize()
            .into_bytes(),
    );
    socket.write_all(&proof)?;
    ensure!(
        field::<1>(&mut socket)? == [0],
        "配对失败，请查看手机上的 8 位配对码"
    );
    let response = field::<32>(&mut socket)?;
    ensure!(
        sign(code, b"PHONE", &nonce, &client, role)
            .verify_slice(&response)
            .is_ok(),
        "手机身份验证失败"
    );
    socket.set_read_timeout(Some(TIMEOUT))?;
    Ok(socket)
}

fn mtime(meta: &fs::Metadata) -> i64 {
    meta.modified()
        .ok()
        .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
        .map_or(0, |d| d.as_millis() as i64)
}

fn listing(path: &Path) -> Result<Vec<Entry>> {
    let mut entries = Vec::new();
    for item in path.read_dir()? {
        let item = item?;
        let Ok(name) = item.file_name().into_string() else {
            continue;
        };
        if paths::component(&name).is_err()
            || name.ends_with(".dbfpart")
            || name.to_ascii_lowercase().ends_with(".hfxtmp")
        {
            continue;
        }
        let Ok(meta) = item.metadata() else { continue };
        if paths::is_link(&meta) || !(meta.is_dir() || meta.is_file()) {
            continue;
        }
        entries.push(Entry {
            name,
            directory: meta.is_dir(),
            size: meta.len(),
            modified: mtime(&meta),
        });
        ensure!(entries.len() <= MAX_ENTRIES, "目录条目过多");
    }
    Ok(entries)
}

fn copy_exact(
    from: &mut impl Read,
    to: &mut impl Write,
    mut bytes: u64,
    s: &Session,
) -> Result<()> {
    let mut buffer = vec![0; bytes.min(CHUNK as u64) as usize];
    while bytes > 0 {
        ensure!(!s.stopped(), "传输已取消");
        let want = bytes.min(buffer.len() as u64) as usize;
        let n = from.read(&mut buffer[..want])?;
        ensure!(n > 0, "传输中断，文件长度不符");
        to.write_all(&buffer[..n])?;
        bytes -= n as u64;
        s.add_bytes(n as u64);
    }
    Ok(())
}

enum Reply {
    Entries(Vec<Entry>),
    Data(File, u64, i64),
}

fn reply(cmd: u8, name: &str, root: &Path) -> Result<Reply> {
    ensure!(
        name.is_empty()
            || name.split('/').all(|n| !n.is_empty()
                && !n.to_ascii_lowercase().ends_with(".hfxtmp")
                && !n.ends_with(".dbfpart")),
        "路径无效"
    );
    let path = paths::resolve(root, name)?;
    match cmd {
        1 => Ok(Reply::Entries(listing(&path)?)),
        2 => {
            let f = File::open(path)?;
            let meta = f.metadata()?;
            ensure!(meta.is_file(), "请选择文件");
            Ok(Reply::Data(f, meta.len(), mtime(&meta)))
        }
        _ => bail!("不支持的请求"),
    }
}

fn serve(mut socket: TcpStream, root: &Path, s: &Session) -> Result<()> {
    loop {
        socket.set_read_timeout(None)?;
        let cmd = field::<1>(&mut socket)?[0];
        socket.set_read_timeout(Some(TIMEOUT))?;
        let name = string(&mut socket)?;
        let mut out = BufWriter::with_capacity(65536, &socket);
        match reply(cmd, &name, root) {
            Err(e) => {
                out.write_all(&[1])?;
                write_string(
                    &mut out,
                    &e.to_string().chars().take(512).collect::<String>(),
                )?;
            }
            Ok(Reply::Entries(entries)) => {
                out.write_all(&[0])?;
                out.write_all(&(entries.len() as u32).to_be_bytes())?;
                for entry in entries {
                    write_string(&mut out, &entry.name)?;
                    out.write_all(&[u8::from(entry.directory)])?;
                    out.write_all(&entry.size.to_be_bytes())?;
                    out.write_all(&entry.modified.to_be_bytes())?;
                }
            }
            Ok(Reply::Data(mut f, size, modified)) => {
                out.write_all(&[0])?;
                out.write_all(&size.to_be_bytes())?;
                out.write_all(&modified.to_be_bytes())?;
                s.status(format!("正在向手机发送  {name}"));
                copy_exact(&mut f, &mut out, size, s)?;
                out.flush()?;
                s.status(format!("已发送  {name}"));
            }
        }
        out.flush()?;
    }
}

fn read_list(r: &mut impl Read) -> Result<Vec<Entry>> {
    let count = u32::from_be_bytes(field(r)?) as usize;
    ensure!(count <= MAX_ENTRIES, "手机目录条目过多");
    let mut rows = Vec::with_capacity(count);
    let mut bytes = 0;
    for _ in 0..count {
        let name = string(r)?;
        bytes += name.len();
        ensure!(bytes <= 32 * 1024 * 1024, "文件名总长度超出限制");
        ensure!(
            !matches!(name.as_str(), "" | "." | "..") && !name.contains(['/', '\\', '\0']),
            "手机文件名无效"
        );
        let kind = field::<1>(r)?[0];
        let size = u64::from_be_bytes(field(r)?);
        let modified = i64::from_be_bytes(field(r)?);
        ensure!(kind <= 1 && size <= i64::MAX as u64, "手机目录数据无效");
        rows.push(Entry {
            name,
            directory: kind == 1,
            size,
            modified,
        });
    }
    rows.sort_unstable_by(|a, b| {
        b.directory
            .cmp(&a.directory)
            .then_with(|| a.name.cmp(&b.name))
    });
    Ok(rows)
}

struct Partial(PathBuf);
impl Drop for Partial {
    fn drop(&mut self) {
        let _ = fs::remove_file(&self.0);
    }
}

fn download(
    input: &mut impl Read,
    destination: &Path,
    size: u64,
    modified: i64,
    s: &Session,
) -> Result<()> {
    let mut id = [0; 8];
    getrandom::fill(&mut id).map_err(|_| anyhow::anyhow!("无法生成临时文件名"))?;
    let temp = destination.with_file_name(format!(".{:016x}.dbfpart", u64::from_ne_bytes(id)));
    let file = File::create_new(&temp)?;
    let partial = Partial(temp);
    {
        let mut file = file;
        copy_exact(input, &mut file, size, s)?;
        if modified > 0 {
            if let Some(time) = UNIX_EPOCH.checked_add(Duration::from_millis(modified as u64)) {
                let _ = file.set_modified(time);
            }
        }
        file.sync_all()?;
    }
    // MoveFileW fails if another process has already created the destination.
    let wide = |p: &Path| {
        p.as_os_str()
            .encode_wide()
            .chain(Some(0))
            .collect::<Vec<_>>()
    };
    if unsafe { MoveFileW(wide(&partial.0).as_ptr(), wide(destination).as_ptr()) } == 0 {
        return Err(io::Error::last_os_error()).context("无法保存，未覆盖现有文件");
    }
    Ok(())
}

fn request(input: &mut BufReader<TcpStream>, command: Request, s: &Session) -> Result<Event> {
    let (op, path) = match &command {
        Request::List(path) => (1, path),
        Request::Get(path, _) | Request::Preview(path) => (2, path),
    };
    if let Request::Get(_, dest) = &command {
        if dest.try_exists()? {
            return Ok(Event::Failed("目标已存在，请另选文件名".into()));
        }
    }
    let mut frame = vec![op];
    write_string(&mut frame, path)?;
    input.get_mut().write_all(&frame)?;
    match field::<1>(input)?[0] {
        1 => return Ok(Event::Failed(string(input)?)),
        0 => (),
        _ => bail!("手机响应无效"),
    }
    if op == 1 {
        return Ok(Event::List(path.clone(), read_list(input)?));
    }
    let size = u64::from_be_bytes(field(input)?);
    let modified = i64::from_be_bytes(field(input)?);
    ensure!(size <= i64::MAX as u64, "手机文件长度无效");
    match command {
        Request::Get(_, dest) => {
            download(input, &dest, size, modified, s)?;
            Ok(Event::Saved(dest))
        }
        Request::Preview(name) => {
            ensure!(
                size <= MAX_PREVIEW,
                "文件超过 16 MiB 预览限制，请保存后打开"
            );
            let mut data = Vec::with_capacity(size as usize);
            copy_exact(input, &mut data, size, s)?;
            Ok(Event::Preview(name, data))
        }
        _ => unreachable!(),
    }
}

pub(crate) fn run(
    addr: SocketAddr,
    root: &Path,
    code: &str,
    s: &Session,
    rx: Receiver<Request>,
    tx: &Sender<Event>,
) -> Result<()> {
    ensure!(
        code.len() == 8 && code.bytes().all(|b| b.is_ascii_digit()),
        "请输入手机上的 8 位配对码"
    );
    let first = pair(addr, code, 1, s)?;
    let second = pair(addr, code, 2, s)?;
    s.status("配对成功，正在读取手机目录…");
    thread::scope(|pool| {
        let server = pool.spawn(|| {
            let result = serve(second, root, s);
            s.shutdown();
            result
        });
        let client = (|| -> Result<()> {
            let mut input = BufReader::with_capacity(65536, first);
            tx.send(request(&mut input, Request::List(String::new()), s)?)?;
            while !s.stopped() && !server.is_finished() {
                match rx.recv_timeout(Duration::from_millis(120)) {
                    Ok(req) => tx.send(request(&mut input, req, s)?)?,
                    Err(mpsc::RecvTimeoutError::Timeout) => continue,
                    Err(_) => break,
                }
            }
            Ok(())
        })();
        s.shutdown();
        let result = server.join().unwrap();
        client?;
        if !s.stopped() {
            result.context("手机已断开连接")?;
        }
        Ok(())
    })
}
