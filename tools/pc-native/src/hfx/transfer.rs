use super::*;
use crc32fast::Hasher;
use std::{
    collections::BTreeMap,
    fs::{File, OpenOptions},
    io::{BufReader, Seek, SeekFrom},
    net::Shutdown,
    os::windows::{
        fs::OpenOptionsExt,
        io::{AsRawHandle, AsRawSocket},
    },
    sync::{
        atomic::{AtomicU64, Ordering},
        Condvar, Mutex,
    },
    thread,
};
use windows_sys::Win32::Storage::FileSystem::{
    GetFileInformationByHandle, BY_HANDLE_FILE_INFORMATION, FILE_FLAG_NO_BUFFERING,
    FILE_FLAG_OPEN_REPARSE_POINT,
};
use windows_sys::Win32::System::IO::CancelIoEx;

mod windowed;
pub(crate) use windowed::PausedStream;

static TEMP_ID: AtomicU64 = AtomicU64::new(0);
const PAGE: usize = 4096;
const WRITE_BATCH: usize = 4 * BLOCK;
const REORDER_SOFT_LIMIT: usize = 192 * BLOCK;
const REORDER_HARD_LIMIT: usize = 384 * BLOCK;
const MAX_POOLED_BUFFERS: usize = 96;
const MAX_READY_BUFFERS: usize = 8;

// Sector alignment avoids bouncing every 1 MiB receive buffer through the
// filesystem cache, which would then have to be drained again at commit.
fn aligned(buffer: &mut [u8], size: usize) -> &mut [u8] {
    let skip = buffer.as_ptr().align_offset(PAGE);
    &mut buffer[skip..skip + size]
}

// The phone normally fills a whole block. Keep these page-aligned so an
// in-order block can go directly from recv to an unbuffered file write.
// Short frames must not each pin a full MiB in the reorder queue.
struct StreamPayload {
    raw: Vec<u8>,
    len: usize,
}

impl StreamPayload {
    fn bytes(&mut self) -> &mut [u8] {
        if self.len == BLOCK {
            aligned(&mut self.raw, BLOCK)
        } else {
            &mut self.raw[..self.len]
        }
    }

    fn charge(&self) -> usize {
        // Include the allocation, with a floor to bound the number of
        // map entries even for a peer sending tiny out-of-order frames.
        self.raw.capacity().max(PAGE)
    }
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
        Self::create(root, dest, mtime, resume, false, false)
    }

    fn create(
        root: &Path,
        dest: &str,
        mtime: u64,
        resume: Option<bool>,
        mut direct: bool,
        readback: bool,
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
            .read(readback)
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
                    .custom_flags(FILE_FLAG_OPEN_REPARSE_POINT | FILE_FLAG_NO_BUFFERING)
                    .open(&temp)
                {
                    Ok(file) => file,
                    Err(_) => {
                        direct = false;
                        options
                            .custom_flags(FILE_FLAG_OPEN_REPARSE_POINT)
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
    pub(super) sockets: Vec<TcpStream>,
    pub(super) replacements: Vec<std::sync::mpsc::Receiver<TcpStream>>,
    pub(super) archive_count: usize,
    buffers: Vec<Vec<u8>>,
    // Reuse a small working set between archives on the same connection.
    // The writer can temporarily borrow more buffers for heavily reordered data.
    recycle: Vec<Vec<u8>>,
    batch: Vec<u8>,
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
        Self {
            sockets,
            archive_count: 1,
            replacements: Vec::new(),
            buffers,
            recycle: Vec::new(),
            batch: Vec::new(),
        }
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
        let mut stage = match Staged::create(root, &dest, mtime, None, true, false) {
            Ok(stage) => stage,
            Err(e) => return failure(ct, &e, false),
        };
        session.status(format!("连续接收 · {dest}"));
        ct.write_all(&[1])?;

        struct ReorderState {
            pending: BTreeMap<u64, StreamPayload>,
            free_pool: Vec<Vec<u8>>,
            ranges: Ranges,
            next_offset: u64,
            buffered_bytes: usize,
            active_receivers: usize,
            waiting_receivers: usize,
            eof: bool,
            error: Option<anyhow::Error>,
        }

        let state = Mutex::new(ReorderState {
            pending: BTreeMap::new(),
            free_pool: std::mem::take(&mut self.recycle),
            ranges: Ranges::default(),
            next_offset: 0,
            buffered_bytes: 0,
            active_receivers: self.sockets.len(),
            waiting_receivers: 0,
            eof: false,
            error: None,
        });
        let cv_writer = Condvar::new();
        let cv_space = Condvar::new();
        let sockets = &self.sockets;
        let batch_raw = &mut self.batch;

        let wake_all_sockets = || {
            for stream in sockets {
                let _ = stream.shutdown(Shutdown::Both);
                // Winsock shutdown alone may leave a pending synchronous recv()
                // asleep on another thread.
                // SAFETY: the borrowed socket outlives this call.
                unsafe {
                    CancelIoEx(stream.as_raw_socket() as _, std::ptr::null());
                }
            }
        };

        thread::scope(|scope| {
            for (mut wire, scratch) in sockets.iter().zip(&mut self.buffers) {
                let (state, cv_writer, cv_space) = (&state, &cv_writer, &cv_space);
                let wake_all_sockets = &wake_all_sockets;
                scope.spawn(move || {
                    let res = (|| -> Result<()> {
                        let mut kind_buf = [0u8; 2];
                        let mut hdr = [0u8; 16];
                        loop {
                            wire.read_exact(&mut kind_buf)?;
                            match u16::from_be_bytes(kind_buf) {
                                2 => (),
                                3 => return Ok(()),
                                kind => bail!("手机中止连续流，帧类型 {kind}"),
                            }
                            wire.read_exact(&mut hdr)?;
                            let offset = u64::from_be_bytes(hdr[0..8].try_into().unwrap());
                            let len = u32::from_be_bytes(hdr[8..12].try_into().unwrap()) as usize;
                            let expected = u32::from_be_bytes(hdr[12..16].try_into().unwrap());
                            ensure!((1..=BLOCK).contains(&len), "连续流块长度错误");
                            let mut frame = StreamPayload {
                                raw: if len == BLOCK {
                                    std::mem::take(scratch)
                                } else {
                                    vec![0; len]
                                },
                                len,
                            };
                            let bytes = frame.bytes();
                            wire.read_exact(bytes)?;
                            ensure!(
                                !verify || crc32fast::hash(bytes) == expected,
                                "连续流 CRC32 校验失败，偏移 {offset}"
                            );

                            let mut guard = state.lock().unwrap();
                            if guard.error.is_some() {
                                return Ok(());
                            }
                            guard.ranges.insert(offset, len, None)?;
                            while guard.error.is_none()
                                && offset != guard.next_offset
                                && guard.buffered_bytes >= REORDER_SOFT_LIMIT
                                && guard.waiting_receivers + 1 < guard.active_receivers
                            {
                                guard.waiting_receivers += 1;
                                guard = cv_space.wait(guard).unwrap();
                                guard.waiting_receivers -= 1;
                            }
                            if guard.error.is_some() {
                                return Ok(());
                            }
                            ensure!(
                                offset == guard.next_offset
                                    || guard.buffered_bytes + frame.charge() <= REORDER_HARD_LIMIT,
                                "连续流乱序缓存超限"
                            );
                            if len == BLOCK {
                                *scratch = guard.free_pool.pop().unwrap_or_default();
                            }
                            guard.buffered_bytes += frame.charge();
                            guard.pending.insert(offset, frame);
                            if offset == guard.next_offset {
                                cv_writer.notify_one();
                            }
                            drop(guard);
                            if scratch.is_empty() {
                                *scratch = vec![0; BLOCK + PAGE];
                            }
                            session.add_channel_bytes(wire, len as u64);
                        }
                    })();

                    let mut guard = state.lock().unwrap();
                    guard.active_receivers -= 1;
                    let first_failure = res.is_err() && guard.error.is_none();
                    if first_failure {
                        guard.error = res.err();
                    }
                    guard.eof = guard.active_receivers == 0;
                    if first_failure || guard.eof {
                        cv_writer.notify_one();
                    }
                    cv_space.notify_all();
                    drop(guard);
                    if first_failure {
                        wake_all_sockets();
                    }
                });
            }

            let stage_ref = &mut stage;
            let (state, cv_writer, cv_space) = (&state, &cv_writer, &cv_space);
            let wake_all_sockets = &wake_all_sockets;
            scope.spawn(move || {
                let res = (|| -> Result<()> {
                    batch_raw.resize(WRITE_BATCH + BLOCK + PAGE, 0);
                    let batch = aligned(batch_raw, WRITE_BATCH + BLOCK);
                    let mut batch_len = 0usize;
                    let mut ready: Vec<StreamPayload> = Vec::with_capacity(MAX_READY_BUFFERS);

                    loop {
                        let (done, pending_empty) = {
                            let mut guard = state.lock().unwrap();
                            while guard.error.is_none()
                                && !guard.eof
                                && !guard.pending.contains_key(&guard.next_offset)
                            {
                                guard = cv_writer.wait(guard).unwrap();
                            }
                            if guard.error.is_some() {
                                return Ok(());
                            }
                            let mut ready_bytes = 0usize;
                            while batch_len + ready_bytes < WRITE_BATCH
                                && ready.len() < MAX_READY_BUFFERS
                            {
                                let next = guard.next_offset;
                                let Some(frame) = guard.pending.remove(&next) else {
                                    break;
                                };
                                guard.next_offset += frame.len as u64;
                                guard.buffered_bytes -= frame.charge();
                                ready_bytes += frame.len;
                                ready.push(frame);
                            }
                            if !ready.is_empty() && guard.waiting_receivers != 0 {
                                cv_space.notify_all();
                            }
                            let done = guard.eof && !guard.pending.contains_key(&guard.next_offset);
                            (done, guard.pending.is_empty())
                        };

                        let file = stage_ref.file.as_mut().unwrap();
                        if !ready.is_empty() {
                            if batch_len == 0 && ready.len() == 1 && ready[0].len == BLOCK {
                                file.write_all(ready[0].bytes())?;
                            } else {
                                for frame in &mut ready {
                                    let end = batch_len + frame.len;
                                    batch[batch_len..end].copy_from_slice(frame.bytes());
                                    batch_len = end;
                                }
                            }
                            if ready.iter().any(|frame| frame.len == BLOCK) {
                                let mut guard = state.lock().unwrap();
                                for frame in &mut ready {
                                    if guard.free_pool.len() == MAX_POOLED_BUFFERS {
                                        break;
                                    }
                                    if frame.len == BLOCK {
                                        guard.free_pool.push(std::mem::take(&mut frame.raw));
                                    }
                                }
                            }
                            // Release excess buffers outside the receiver lock.
                            ready.clear();
                        }

                        while batch_len >= WRITE_BATCH {
                            file.write_all(&batch[..WRITE_BATCH])?;
                            batch.copy_within(WRITE_BATCH..batch_len, 0);
                            batch_len -= WRITE_BATCH;
                        }
                        if !done && pending_empty && batch_len >= BLOCK {
                            let flush = batch_len / PAGE * PAGE;
                            if flush > 0 {
                                file.write_all(&batch[..flush])?;
                                batch.copy_within(flush..batch_len, 0);
                                batch_len -= flush;
                            }
                        }
                        if done {
                            if pending_empty && batch_len > 0 {
                                if stage_ref.direct {
                                    let padded = batch_len.next_multiple_of(PAGE);
                                    batch[batch_len..padded].fill(0);
                                    file.write_all(&batch[..padded])?;
                                } else {
                                    file.write_all(&batch[..batch_len])?;
                                }
                            }
                            return Ok(());
                        }
                    }
                })();

                if let Err(e) = res {
                    let mut guard = state.lock().unwrap();
                    if guard.error.is_some() {
                        return;
                    }
                    guard.error = Some(e);
                    cv_space.notify_all();
                    drop(guard);
                    wake_all_sockets();
                }
            });
        });

        let ReorderState {
            ranges,
            error,
            mut free_pool,
            ..
        } = state.into_inner().unwrap();
        if let Some(e) = error {
            failure(ct, &e, false)?;
            return Err(e);
        }
        free_pool.truncate((2 * sockets.len()).min(32));
        self.recycle = free_pool;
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
