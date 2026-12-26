use super::*;
use crc32fast::Hasher;
use std::{
    collections::BTreeMap,
    fs::{File, OpenOptions},
    io::{BufReader, Seek, SeekFrom},
    net::Shutdown,
    os::windows::{
        fs::OpenOptionsExt,
        io::{AsRawHandle, AsRawSocket, FromRawHandle, OwnedHandle},
    },
    sync::{
        atomic::{AtomicU64, Ordering},
        Mutex,
    },
    thread,
};
use windows_sys::Win32::Storage::FileSystem::{
    GetFileInformationByHandle, ReadFile, WriteFile, BY_HANDLE_FILE_INFORMATION,
    FILE_FLAG_NO_BUFFERING, FILE_FLAG_OPEN_REPARSE_POINT, FILE_FLAG_OVERLAPPED,
};
use windows_sys::Win32::{
    Foundation::ERROR_IO_PENDING,
    System::{
        Threading::CreateEventW,
        IO::{CancelIoEx, GetOverlappedResult, OVERLAPPED, OVERLAPPED_0, OVERLAPPED_0_0},
    },
};

static TEMP_ID: AtomicU64 = AtomicU64::new(0);
const PAGE: usize = 4096;

// One completion event per receiver. At most one outstanding operation per
// channel, no shared file cursor and no unbounded queue of payloads.
struct PositionedIo(OwnedHandle);

enum Operation<'a> {
    Read(&'a mut [u8]),
    Write(&'a [u8]),
}

impl PositionedIo {
    fn new() -> Result<Self> {
        // SAFETY: unnamed, initially non-signalled manual-reset event.
        let event = unsafe { CreateEventW(std::ptr::null(), 1, 0, std::ptr::null()) };
        if event.is_null() {
            return Err(std::io::Error::last_os_error().into());
        }
        // SAFETY: CreateEventW returned a new handle owned by this receiver.
        Ok(Self(unsafe { OwnedHandle::from_raw_handle(event) }))
    }

    fn run(&mut self, file: &File, offset: u64, op: Operation<'_>) -> Result<()> {
        let mut overlapped = OVERLAPPED {
            hEvent: self.0.as_raw_handle(),
            Anonymous: OVERLAPPED_0 {
                Anonymous: OVERLAPPED_0_0 {
                    Offset: offset as u32,
                    OffsetHigh: (offset >> 32) as u32,
                },
            },
            ..Default::default()
        };
        let handle = file.as_raw_handle();
        let mut done = 0;
        // SAFETY: each transfer borrows the buffer and event exclusively until
        // GetOverlappedResult completes. The file outlives all scoped threads.
        let (ok, len) = unsafe {
            match op {
                Operation::Read(b) => (
                    ReadFile(
                        handle,
                        b.as_mut_ptr(),
                        b.len() as u32,
                        std::ptr::null_mut(),
                        &mut overlapped,
                    ),
                    b.len(),
                ),
                Operation::Write(b) => (
                    WriteFile(
                        handle,
                        b.as_ptr(),
                        b.len() as u32,
                        std::ptr::null_mut(),
                        &mut overlapped,
                    ),
                    b.len(),
                ),
            }
        };
        if ok == 0 {
            let error = std::io::Error::last_os_error();
            if error.raw_os_error() != Some(ERROR_IO_PENDING as i32) {
                return Err(error.into());
            }
        }
        // SAFETY: hEvent remains open and is not used by any other operation.
        if unsafe { GetOverlappedResult(handle, &overlapped, &mut done, 1) } == 0 {
            return Err(std::io::Error::last_os_error().into());
        }
        ensure!(done as usize == len, "文件读写长度不符，偏移 {offset}");
        Ok(())
    }
}

// Sector alignment avoids bouncing every 1 MiB receive buffer through the
// filesystem cache, which would then have to be drained again at commit.
fn aligned(buffer: &mut [u8], size: usize) -> &mut [u8] {
    let skip = buffer.as_ptr().align_offset(PAGE);
    &mut buffer[skip..skip + size]
}

// Only explicit STREAM_BEGIN/RESUME transfers retain a fixed .hfxtmp on
// disconnect. One-shot uploads never open or truncate another partial file.
pub(super) struct Staged {
    file: Option<File>,
    temp: PathBuf,
    dest: PathBuf,
    mtime: u64,
    position: u64,
    keep: bool,
    direct: bool,
}

impl Staged {
    pub(super) fn open(root: &Path, dest: &str, mtime: u64, resume: Option<bool>) -> Result<Self> {
        Self::create(root, dest, mtime, resume, false)
    }

    fn create(
        root: &Path,
        dest: &str,
        mtime: u64,
        resume: Option<bool>,
        mut direct: bool,
    ) -> Result<Self> {
        let dest = dest.trim_end_matches('/');
        let final_path = target(root, dest)?;
        ensure!(!final_path.is_dir(), "目标是目录");
        fs::create_dir_all(final_path.parent().context("无效目录")?)?;
        let temp = if resume.is_some() {
            resolve(root, &format!("{dest}.hfxtmp"))?
        } else {
            let index = TEMP_ID.fetch_add(1, Ordering::Relaxed);
            final_path.with_file_name(format!(".hfx-{}-{index}.hfxtmp", std::process::id()))
        };
        let mut options = OpenOptions::new();
        options
            .write(true)
            .share_mode(0)
            .custom_flags(FILE_FLAG_OPEN_REPARSE_POINT);
        let file = if resume == Some(true) {
            let f = options.open(&temp).context("找不到可续传文件")?;
            // Never mutate another file via an existing NTFS hard link.
            let mut info = BY_HANDLE_FILE_INFORMATION::default();
            // SAFETY: the handle is owned by f and info is writable for this call.
            let ok = unsafe { GetFileInformationByHandle(f.as_raw_handle(), &mut info) };
            ensure!(ok != 0 && info.nNumberOfLinks == 1, "续传文件状态异常");
            f
        } else {
            if resume == Some(false) && temp.try_exists()? {
                fs::remove_file(&temp)?;
            }
            options.create_new(true);
            if direct {
                match options
                    .read(true)
                    .custom_flags(
                        FILE_FLAG_OPEN_REPARSE_POINT
                            | FILE_FLAG_NO_BUFFERING
                            | FILE_FLAG_OVERLAPPED,
                    )
                    .open(&temp)
                {
                    Ok(file) => file,
                    Err(_) => {
                        direct = false;
                        options
                            .read(false)
                            .custom_flags(FILE_FLAG_OPEN_REPARSE_POINT | FILE_FLAG_OVERLAPPED)
                            .open(&temp)?
                    }
                }
            } else {
                options.open(&temp)?
            }
        };
        Ok(Self {
            file: Some(file),
            temp,
            dest: final_path,
            mtime,
            position: 0,
            keep: resume.is_some(),
            direct,
        })
    }

    pub(super) fn len(&self) -> Result<u64> {
        Ok(self.file.as_ref().unwrap().metadata()?.len())
    }

    fn write_at(&mut self, offset: u64, bytes: &[u8]) -> Result<()> {
        let file = self.file.as_mut().unwrap();
        if self.position != offset {
            file.seek(SeekFrom::Start(offset))?;
        }
        file.write_all(bytes)?;
        self.position = offset + bytes.len() as u64;
        Ok(())
    }

    // The phone normally sends full blocks plus one short final frame.
    // A fragmented peer can also send a frame crossing a sector boundary.
    // Preserve any previously written part of each boundary sector.
    fn write_partial(&self, io: &mut PositionedIo, offset: u64, data: &[u8]) -> Result<()> {
        let start = offset / PAGE as u64 * PAGE as u64;
        let first = (offset - start) as usize;
        let last = first + data.len();
        let span = last.next_multiple_of(PAGE);
        let mut scratch = vec![0; span + PAGE];
        let buf = aligned(&mut scratch, span);
        let file = self.file.as_ref().unwrap();
        let len = file.metadata()?.len();
        for at in [0, span - PAGE] {
            if (at == 0 && first != 0 || at + PAGE == span && last != span)
                && start + (at as u64) < len
            {
                io.run(
                    file,
                    start + at as u64,
                    Operation::Read(&mut buf[at..at + PAGE]),
                )?;
            }
            if span == PAGE {
                break;
            }
        }
        buf[first..last].copy_from_slice(data);
        io.run(file, start, Operation::Write(buf))
    }

    pub(super) fn commit(mut self, size: u64) -> Result<()> {
        let written = if self.direct {
            size.next_multiple_of(PAGE as u64)
        } else {
            size
        };
        ensure!(self.len()? == written, "归档长度不匹配");
        let file = self.file.take().unwrap();
        if written != size {
            file.set_len(size)?;
        }
        if self.mtime != 0 {
            if let Some(t) = UNIX_EPOCH.checked_add(Duration::from_millis(self.mtime)) {
                let _ = file.set_modified(t);
            }
        }
        file.sync_all()?;
        drop(file);
        fs::rename(&self.temp, &self.dest).context("无法原子提交备份")?;
        self.keep = true;
        Ok(())
    }

    pub(super) fn abort(mut self) -> Result<()> {
        self.file.take();
        fs::remove_file(&self.temp)?;
        self.keep = true;
        Ok(())
    }
}

impl Drop for Staged {
    fn drop(&mut self) {
        if !self.keep {
            self.file.take();
            let _ = fs::remove_file(&self.temp);
        }
    }
}

// Track merged byte ranges, not just file length: a disconnected channel can
// leave a hole in a perfectly sized sparse file. For chunk mode combine CRCs
// in offset order so there is no second pass over the file on disk.
#[derive(Default)]
struct Ranges(BTreeMap<u64, (u64, Option<Hasher>)>);

impl Ranges {
    fn insert(&mut self, mut start: u64, len: usize, mut crc: Option<Hasher>) -> Result<()> {
        let mut end = start.checked_add(len as u64).context("偏移量溢出")?;
        ensure!(
            end <= i64::MAX as u64 && !self.0.contains_key(&start),
            "重复或无效的数据块"
        );
        if let Some((&prev, &(prev_end, _))) = self.0.range(..start).next_back() {
            ensure!(prev_end <= start, "数据块重叠");
            if prev_end == start {
                if let Some(mut prefix) = self.0.remove(&prev).unwrap().1 {
                    prefix.combine(crc.as_ref().context("缺少分片校验")?);
                    crc = Some(prefix);
                }
                start = prev;
            }
        }
        if let Some((&next, _)) = self.0.range(start..).next() {
            ensure!(next >= end, "数据块重叠");
            if next == end {
                let (next_end, suffix) = self.0.remove(&next).unwrap();
                end = next_end;
                if let Some(ref mut prefix) = crc {
                    prefix.combine(&suffix.context("缺少分片校验")?);
                }
            }
        }
        self.0.insert(start, (end, crc));
        Ok(())
    }

    fn finish(&self, expected: u64) -> Result<Option<u32>> {
        if self.0.is_empty() && expected == 0 {
            return Ok(None);
        }
        let (end, crc) = self.0.get(&0).context("缺少首块")?;
        ensure!(
            self.0.len() == 1 && *end == expected,
            "传输数据不连续或大小不符"
        );
        Ok(crc.clone().map(Hasher::finalize))
    }
}

pub(super) struct Channels {
    sockets: Vec<TcpStream>,
    buffers: Vec<Vec<u8>>,
}

struct Header {
    index: u32,
    path: String,
    mtime: u64,
    total: u64,
    offset: u64,
    directory: bool,
}

impl Channels {
    pub(super) fn new(sockets: Vec<TcpStream>) -> Self {
        let buffers = (0..sockets.len()).map(|_| vec![0; BLOCK + PAGE]).collect();
        Self { sockets, buffers }
    }

    fn parallel(
        &mut self,
        work: impl Fn(&TcpStream, &mut [u8]) -> Result<()> + Sync,
    ) -> Result<()> {
        if self.sockets.len() == 1 {
            return work(&self.sockets[0], aligned(&mut self.buffers[0], BLOCK));
        }
        let error = Mutex::new(None);
        let sockets = &self.sockets;
        thread::scope(|scope| {
            for (wire, buffer) in sockets.iter().zip(&mut self.buffers) {
                let (error, work) = (&error, &work);
                scope.spawn(move || {
                    if let Err(e) = work(wire, aligned(buffer, BLOCK)) {
                        let mut slot = error.lock().unwrap();
                        if slot.is_none() {
                            *slot = Some(e);
                            // A failed frame leaves the stream unsynchronized.
                            // Wake all workers before joining, even if a peer
                            // is waiting indefinitely for the control ACK.
                            for stream in sockets {
                                let _ = stream.shutdown(Shutdown::Both);
                                // Winsock shutdown alone may leave a pending
                                // synchronous recv() asleep on another thread.
                                // SAFETY: the borrowed socket outlives this call.
                                unsafe {
                                    CancelIoEx(stream.as_raw_socket() as _, std::ptr::null())
                                };
                            }
                        }
                    }
                });
            }
        });
        match error.into_inner().unwrap() {
            Some(e) => Err(e),
            None => Ok(()),
        }
    }

    fn file_blocks(
        &mut self,
        session: &Session,
        put: impl Fn(Header, &[u8]) -> Result<()> + Sync,
    ) -> Result<()> {
        self.parallel(|wire, buffer| {
            let mut input = BufReader::new(wire);
            loop {
                let kind = input.short()?;
                match kind {
                    0 | 1 => (),
                    3 => return Ok(()),
                    _ => bail!("手机中止文件传输，帧类型 {kind}"),
                }
                let mut head = Header {
                    index: input.int()?,
                    path: input.utf()?,
                    mtime: input.long()?,
                    total: 0,
                    offset: 0,
                    directory: kind == 1,
                };
                let mut len = 0;
                if !head.directory {
                    head.total = input.long()?;
                    head.offset = input.int()? as u64 * BLOCK as u64;
                    len = input.int()? as usize;
                    ensure!(
                        head.offset <= head.total
                            && (head.offset == 0 || head.offset < head.total)
                            && len as u64 == (head.total - head.offset).min(BLOCK as u64),
                        "文件块长度或偏移无效"
                    );
                    input.read_exact(&mut buffer[..len])?;
                }
                put(head, &buffer[..len])?;
                session.add_channel_bytes(wire, len as u64);
            }
        })
    }

    pub(super) fn receive_files(
        &mut self,
        ct: &mut TcpStream,
        root: &Path,
        session: &Session,
    ) -> Result<()> {
        struct Incoming {
            stage: Staged,
            head: Header,
            ranges: Ranges,
        }
        let batch = Mutex::new(HashMap::<u32, Incoming>::new());
        let result = self
            .file_blocks(session, |head, bytes| {
                if head.directory {
                    fs::create_dir_all(path(root, &head.path)?)?;
                    return Ok(());
                }
                let offset = head.offset;
                let mut files = batch.lock().unwrap();
                let n = files.len();
                let incoming = match files.entry(head.index) {
                    std::collections::hash_map::Entry::Vacant(entry) => {
                        ensure!(n < 1024, "批次文件数过多");
                        let stage = Staged::open(root, &head.path, head.mtime, None)?;
                        session.status(format!("接收 · {}", head.path));
                        entry.insert(Incoming {
                            stage,
                            head,
                            ranges: Ranges::default(),
                        })
                    }
                    std::collections::hash_map::Entry::Occupied(entry) => {
                        let prev = &entry.get().head;
                        ensure!(
                            prev.path == head.path && prev.total == head.total,
                            "文件块信息不一致"
                        );
                        entry.into_mut()
                    }
                };
                incoming.ranges.insert(offset, bytes.len(), None)?;
                incoming.stage.write_at(offset, bytes)
            })
            .and_then(|()| {
                let files = batch.into_inner().unwrap();
                for incoming in files.values() {
                    incoming.ranges.finish(incoming.head.total)?;
                }
                for incoming in files.into_values() {
                    incoming.stage.commit(incoming.head.total)?;
                }
                Ok(())
            });
        acknowledge(ct, result)?;
        session.status("文件已保存");
        Ok(())
    }

    pub(super) fn append(
        &mut self,
        ct: &mut TcpStream,
        stage: Option<&mut Staged>,
        id: &str,
        session: &Session,
    ) -> Result<()> {
        let offset = ct.long()?;
        let length = ct.long()?;
        let crc = ct.long()?;
        let result = (|| -> Result<()> {
            let stage = stage.context("分片会话不存在")?;
            let existing = stage.len()?;
            // A lost ACK may cause a complete chunk to be retransmitted.
            // Rewind only to the sender's last acknowledged boundary.
            ensure!(
                offset <= existing && existing - offset <= length && length <= 256 * BLOCK as u64,
                "分片起点或长度错误"
            );
            stage.file.as_ref().unwrap().set_len(offset)?;
            let writer = Mutex::new((&mut *stage, Ranges::default()));
            let outcome = self
                .file_blocks(session, |head, data| {
                    ensure!(
                        !head.directory && head.path == id && head.total == length,
                        "分片标识或长度错误"
                    );
                    let mut hasher = Hasher::new();
                    hasher.update(data);
                    let mut writer = writer.lock().unwrap();
                    writer.1.insert(head.offset, data.len(), Some(hasher))?;
                    writer.0.write_at(offset + head.offset, data)
                })
                .and_then(|()| {
                    let actual = writer
                        .into_inner()
                        .unwrap()
                        .1
                        .finish(length)?
                        .context("未收到分片")?;
                    ensure!(actual as u64 == crc, "分片 CRC32 校验失败");
                    Ok(())
                });
            if outcome.is_err() {
                stage.file.as_ref().unwrap().set_len(offset)?;
            }
            outcome
        })();
        acknowledge(ct, result)
    }

    pub(super) fn continuous(
        &mut self,
        ct: &mut TcpStream,
        root: &Path,
        session: &Session,
    ) -> Result<()> {
        let dest = ct.utf()?;
        let mtime = ct.long()?;
        let verify = ct.flag()?;
        let stage = match Staged::create(root, &dest, mtime, None, true) {
            Ok(stage) => stage,
            Err(e) => return failure(ct, &e, false),
        };
        session.status(format!("连续接收 · {dest}"));
        ct.write_all(&[1])?;
        let ranges = Mutex::new(Ranges::default());
        // Only short, unaligned frames can share physical sectors. Aligned
        // frames never overlap those sectors once their logical range is reserved.
        let boundaries = Mutex::new(());
        let received = self.parallel(|wire, data| {
            let mut io = PositionedIo::new()?;
            let mut input = BufReader::new(wire);
            loop {
                match input.short()? {
                    2 => (),
                    3 => return Ok(()),
                    kind => bail!("手机中止连续流，帧类型 {kind}"),
                }
                let offset = input.long()?;
                let len = input.int()? as usize;
                let expected = input.int()?;
                ensure!((1..=BLOCK).contains(&len), "连续流块长度错误");
                let bytes = &mut data[..len];
                input.read_exact(bytes)?;
                ensure!(
                    !verify || crc32fast::hash(bytes) == expected,
                    "连续流 CRC32 校验失败，偏移 {offset}"
                );
                ranges.lock().unwrap().insert(offset, len, None)?;
                if stage.direct
                    && (!offset.is_multiple_of(PAGE as u64) || !len.is_multiple_of(PAGE))
                {
                    let _guard = boundaries.lock().unwrap();
                    stage.write_partial(&mut io, offset, bytes)?;
                } else {
                    io.run(
                        stage.file.as_ref().unwrap(),
                        offset,
                        Operation::Write(bytes),
                    )?;
                }
                session.add_channel_bytes(wire, len as u64);
            }
        });
        if let Err(e) = received {
            failure(ct, &e, false)?;
            return Err(e);
        }
        let ranges = ranges.into_inner().unwrap();
        ct.write_all(&[1])?;
        let pack_ok = ct.flag()?;
        let size = ct.long()?;
        if !pack_ok {
            session.status(format!("手机打包失败 · {}", ct.utf()?));
            ct.write_all(&[1])?;
            return Ok(());
        }
        match ranges.finish(size).and_then(|_| stage.commit(size)) {
            Ok(()) => {
                session.status(format!("已保存 · {dest}"));
                ct.write_all(&[1])?;
            }
            Err(e) => {
                session.status(format!("提交失败 · {e:#}"));
                failure(ct, &e, false)?;
            }
        }
        Ok(())
    }
}

fn acknowledge(ct: &mut TcpStream, result: Result<()>) -> Result<()> {
    if let Err(e) = result {
        failure(ct, &e, false)?;
        return Err(e);
    }
    ct.write_all(&[1])?;
    if !ct.flag()? {
        bail!("手机读取失败 · {}", ct.utf()?);
    }
    Ok(())
}

struct Outgoing {
    source: PathBuf,
    dest: String,
    meta: Metadata,
    next: AtomicU64,
}

impl Channels {
    pub(super) fn send_files(
        &mut self,
        ct: &mut TcpStream,
        root: &Path,
        session: &Session,
    ) -> Result<()> {
        let count = ct.int()?;
        ensure!((1..=4096).contains(&count), "恢复请求文件数无效");
        let mut pending = Vec::new();
        for _ in 0..count {
            pending.push(target(root, &ct.utf()?)?);
        }
        let dest = ct.utf()?;
        ensure!(ct.int()? == 0, "只支持恢复到 Android 目录");
        let base = path(root, &ct.utf()?)?;
        pending.reverse();
        let mut jobs = Vec::new();
        while let Some(source) = pending.pop() {
            let relative = source
                .strip_prefix(&base)?
                .to_str()
                .context("文件名编码无效")?
                .replace('\\', "/");
            let meta = source.symlink_metadata()?;
            ensure!(!crate::paths::is_link(&meta), "拒绝链接");
            let dest = format!("{}/{relative}", dest.trim_end_matches('/'));
            if meta.is_dir() {
                for item in fs::read_dir(&source)? {
                    let entry = item?;
                    let Ok(child) = entry.file_name().into_string() else {
                        continue;
                    };
                    if !child.to_ascii_lowercase().ends_with(".hfxtmp")
                        && !crate::paths::is_link(&entry.metadata()?)
                    {
                        pending.push(entry.path());
                    }
                }
            }
            jobs.push(Outgoing {
                source,
                dest,
                meta,
                next: AtomicU64::new(0),
            });
        }
        session.status(format!("恢复到手机 · {count} 项"));
        self.parallel(|mut wire, buffer| {
            let mut frame = Vec::with_capacity(512);
            for (file_index, job) in jobs.iter().enumerate() {
                let is_dir = job.meta.is_dir();
                let size = job.meta.len();
                let blocks = if is_dir {
                    1
                } else {
                    size.div_ceil(BLOCK as u64).max(1)
                };
                let mut source = None;
                let mut cursor = 0;
                // Faster channels claim more work, without retaining blocks
                // for a slow reader or requiring a central producer thread.
                loop {
                    let block = job.next.fetch_add(1, Ordering::Relaxed);
                    if block >= blocks {
                        break;
                    }
                    frame.clear();
                    frame.extend(u16::from(is_dir).to_be_bytes());
                    frame.extend(i32::try_from(file_index)?.to_be_bytes());
                    utf(&mut frame, &job.dest)?;
                    frame.extend(modified(&job.meta).to_be_bytes());
                    if is_dir {
                        wire.write_all(&frame)?;
                        break;
                    }
                    let offset = block * BLOCK as u64;
                    let len = (size - offset).min(BLOCK as u64) as usize;
                    frame.extend(size.to_be_bytes());
                    frame.extend(i32::try_from(block)?.to_be_bytes());
                    frame.extend((len as u32).to_be_bytes());
                    let file = match &mut source {
                        Some(f) => f,
                        slot @ None => slot.insert(File::open(&job.source)?),
                    };
                    if cursor != offset {
                        file.seek(SeekFrom::Start(offset))?;
                    }
                    file.read_exact(&mut buffer[..len])?;
                    cursor = offset + len as u64;
                    wire.write_all(&frame)?;
                    wire.write_all(&buffer[..len])?;
                    session.add_channel_bytes(wire, len as u64);
                }
            }
            wire.write_all(&3u16.to_be_bytes())?;
            Ok(())
        })?;
        if !ct.flag()? {
            bail!("手机写入失败 · {}", ct.utf()?);
        }
        ct.write_all(&[1])?;
        session.status("恢复文件已发送");
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn joins_out_of_order_and_rejects_missing_or_overlapping_blocks() {
        let mut ranges = Ranges::default();
        for (start, bytes) in [(6, b"ghi"), (0, b"abc"), (3, b"def")] {
            let mut h = Hasher::new();
            h.update(bytes);
            ranges.insert(start, bytes.len(), Some(h)).unwrap();
        }
        assert_eq!(
            ranges.finish(9).unwrap(),
            Some(crc32fast::hash(b"abcdefghi"))
        );
        assert!(ranges.finish(8).is_err());
        assert!(ranges.insert(5, 4, None).is_err());
        assert!(ranges.insert(0, 9, None).is_err());
        let mut gap = Ranges::default();
        gap.insert(0, 3, None).unwrap();
        gap.insert(6, 3, None).unwrap();
        assert!(gap.finish(9).is_err());
    }
}
