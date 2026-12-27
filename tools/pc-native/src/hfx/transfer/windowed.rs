//! HFX2/HFX3 (ops 26/27). Socket readers only parse and validate frames. One writer
//! owns the temporary file, all protocol replies and the cumulative checkpoint.
use super::*;
use std::{
    collections::VecDeque,
    fmt, io,
    os::windows::ffi::OsStrExt,
    sync::mpsc::{self, Receiver, RecvTimeoutError, SyncSender},
};
use windows_sys::Win32::Networking::WinSock::{select, FD_SET, TIMEVAL};

const WINDOW_HFX2: u64 = 128 * BLOCK as u64;
const WINDOW_HFX3: u64 = 192 * BLOCK as u64;
const RECENT_BLOCKS: usize = 32;
const SAMPLE_INTERVAL: Duration = Duration::from_secs(5);
// Only poll when no frame arrives. A dead control socket must release its
// archive slot without waiting for the next five-second throughput report.
const CONTROL_POLL_INTERVAL: Duration = Duration::from_millis(200);

fn available_mib(temp: &Path) -> Option<u64> {
    let dir: Vec<u16> = temp.parent()?.as_os_str().encode_wide().chain([0]).collect();
    let mut free = 0u64;
    // SAFETY: dir is NUL-terminated and free remains writable for the call.
    let ok = unsafe {
        windows_sys::Win32::Storage::FileSystem::GetDiskFreeSpaceExW(
            dir.as_ptr(), &mut free, std::ptr::null_mut(), std::ptr::null_mut(),
        )
    };
    (ok != 0).then_some(free / BLOCK as u64)
}

// Only controlled labels and OS codes go to the permanent diagnostic log.
// Peer error messages can contain filenames and must stay out of it.
fn report_error(session: &Session, stage: &str, error: &anyhow::Error) {
    let code = error.downcast_ref::<io::Error>()
        .or_else(|| error.downcast_ref::<LinkLost>().map(|e| &e.0))
        .and_then(io::Error::raw_os_error).unwrap_or(0);
    session.diagnostic(&format!("stream state=error stage={stage} os_error={code}"));
    if matches!(code, 39 | 112) {
        session.status("备份目标盘空间不足，本次归档未完成。请释放空间或更换目标盘。");
    }
}

// Only transport failures can be resumed. In particular a disk error and a
// socket error can have identical io::ErrorKind values on Windows.
#[derive(Debug)]
struct LinkLost(io::Error);

impl fmt::Display for LinkLost {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "传输连接中断：{}", self.0)
    }
}

impl std::error::Error for LinkLost {}

fn event(ct: &mut TcpStream, tag: u8, offset: u64) -> Result<()> {
    let mut packet = [tag; 9];
    packet[1..].copy_from_slice(&offset.to_be_bytes());
    ct.write_all(&packet).map_err(LinkLost)?;
    Ok(())
}

// When all data lanes are idle a closed control connection would otherwise
// go unnoticed until the next ACK or the full data socket timeout.
fn check_control(ct: &TcpStream) -> Result<()> {
    let mut read = FD_SET {
        fd_count: 1,
        ..Default::default()
    };
    read.fd_array[0] = ct.as_raw_socket() as _;
    let zero = TIMEVAL::default();
    // SAFETY: read holds one live socket, the empty sets are optional, and
    // the zero timeout makes this a nonblocking readiness query.
    let n = unsafe {
        select(
            0,
            &mut read,
            std::ptr::null_mut(),
            std::ptr::null_mut(),
            &zero,
        )
    };
    if n < 0 {
        return Err(LinkLost(io::Error::last_os_error()).into());
    }
    if n > 0 {
        if ct.peek(&mut [0]).map_err(LinkLost)? == 0 {
            return Err(LinkLost(io::ErrorKind::UnexpectedEof.into()).into());
        }
        bail!("手机提前发送了提交决定");
    }
    Ok(())
}

pub(crate) struct PausedStream {
    id: String,
    root: PathBuf,
    dest: String,
    stage: Staged,
    // Updated only AFTER write_all succeeds and BEFORE sending an ACK.
    // Never includes a short tail or sector padding.
    prefix: u64,
    resumes: u64,
    duplicates: u64,
}

impl PausedStream {
    fn open(
        session: &Session,
        root: &Path,
        dest: String,
        mtime: u64,
        id: String,
        from: u64,
    ) -> Result<Self> {
        ensure!(
            id.len() == 36
                && id.bytes().enumerate().all(|(i, b)| {
                    if matches!(i, 8 | 13 | 18 | 23) {
                        b == b'-'
                    } else {
                        b.is_ascii_hexdigit()
                    }
                }),
            "无效的连续流 UUID"
        );
        let mut paused = session.slot().resume.lock().unwrap();
        ensure!(!session.stopped(), "连接已停止");
        if from == u64::MAX {
            let old = paused.take();
            drop(paused);
            drop(old);
            return Ok(Self {
                id,
                root: root.to_owned(),
                stage: Staged::create(root, &dest, mtime, None, true, true)?,
                dest,
                prefix: 0,
                resumes: 0,
                duplicates: 0,
            });
        }
        let saved = paused.as_ref().context("当前会话无可恢复的连续流")?;
        ensure!(
            saved.root == root
                && saved.id == id
                && saved.dest == dest
                && saved.stage.mtime == mtime,
            "续传会话或归档信息不一致"
        );
        ensure!(
            from.is_multiple_of(BLOCK as u64) && from <= saved.prefix,
            "无效的续传位置"
        );
        let mut saved = paused.take().unwrap();
        drop(paused);
        ensure!(saved.stage.len()? >= saved.prefix, "续传文件被截断");
        let file = saved.stage.file.as_mut().unwrap();
        file.set_len(saved.prefix)?;
        file.seek(SeekFrom::Start(saved.prefix))?;
        saved.stage.position = saved.prefix;
        saved.resumes += 1;
        Ok(saved)
    }

    fn pause(self, session: &Session) {
        let mut paused = session.slot().resume.lock().unwrap();
        if !session.stopped() {
            *paused = Some(self);
        }
    }
}

struct Frame {
    lane: usize,
    offset: u64,
    len: usize,
    raw: Vec<u8>,
}

impl Frame {
    fn bytes(&mut self) -> &mut [u8] {
        &mut aligned(&mut self.raw, BLOCK)[..self.len]
    }
}

#[test]
fn mid_block_disconnect_returns_scratch_to_the_replacement() -> Result<()> {
    let listener = std::net::TcpListener::bind(("127.0.0.1", 0))?;
    let mut sender = TcpStream::connect(listener.local_addr()?)?;
    let (old, _) = listener.accept()?;
    let mut scratch = vec![0; BLOCK + PAGE];
    let pool = Mutex::new(Vec::new());
    let (tx, rx) = mpsc::sync_channel(2);
    sender.write_all(&2u16.to_be_bytes())?;
    sender.write_all(&0u64.to_be_bytes())?;
    sender.write_all(&(BLOCK as u32).to_be_bytes())?;
    sender.write_all(&0u32.to_be_bytes())?;
    sender.write_all(&[55; 37])?;
    sender.shutdown(Shutdown::Write)?;
    assert!(read_lane(&old, 0, &mut scratch, &pool, &tx).unwrap_err().is::<LinkLost>());
    assert_eq!(scratch.len(), BLOCK + PAGE);
    assert!(rx.try_recv().is_err());
    let mut sender = TcpStream::connect(listener.local_addr()?)?;
    let (new, _) = listener.accept()?;
    let bytes = [127; 97];
    sender.write_all(&2u16.to_be_bytes())?;
    sender.write_all(&0u64.to_be_bytes())?;
    sender.write_all(&(bytes.len() as u32).to_be_bytes())?;
    sender.write_all(&crc32fast::hash(&bytes).to_be_bytes())?;
    sender.write_all(&bytes)?;
    sender.write_all(&3u16.to_be_bytes())?;
    read_lane(&new, 0, &mut scratch, &pool, &tx)?;
    let Incoming::Frame(mut frame) = rx.try_recv()? else { panic!("expected a frame") };
    assert_eq!(frame.bytes(), bytes);
    Ok(())
}

enum Incoming {
    Frame(Frame),
    Eof,
    LaneLost(usize, anyhow::Error),
    Fatal(anyhow::Error),
}

fn read_lane(
    mut wire: &TcpStream,
    lane: usize,
    scratch: &mut Vec<u8>,
    pool: &Mutex<Vec<Vec<u8>>>,
    tx: &SyncSender<Incoming>,
) -> Result<()> {
    // A throttled secondary can stay unused for an entire archive. Check
    // peer liveness instead of turning three minutes of healthy idle time
    // into a full reconnect. Keep the old timeout if keepalive is unavailable.
    let keepalive = socket2::TcpKeepalive::new()
        .with_time(Duration::from_secs(45))
        .with_interval(Duration::from_secs(5));
    if SockRef::from(wire).set_tcp_keepalive(&keepalive).is_ok() {
        wire.set_read_timeout(None).map_err(LinkLost)?;
    }
    loop {
        let mut kind = [0; 2];
        wire.read_exact(&mut kind).map_err(LinkLost)?;
        match u16::from_be_bytes(kind) {
            2 => (),
            3 => {
                wire.set_read_timeout(Some(DATA_TIMEOUT))
                    .map_err(LinkLost)?;
                return Ok(());
            }
            kind => bail!("手机中止连续流，帧类型 {kind}"),
        }
        let mut header = [0; 16];
        wire.read_exact(&mut header).map_err(LinkLost)?;
        let offset = u64::from_be_bytes(header[..8].try_into().unwrap());
        let len = u32::from_be_bytes(header[8..12].try_into().unwrap()) as usize;
        let crc = u32::from_be_bytes(header[12..].try_into().unwrap());
        ensure!(
            (1..=BLOCK).contains(&len)
                && offset.is_multiple_of(BLOCK as u64)
                && offset <= i64::MAX as u64 - BLOCK as u64,
            "连续流块长度或偏移错误"
        );
        let mut frame = Frame {
            lane,
            offset,
            len,
            raw: std::mem::take(scratch),
        };
        if let Err(error) = wire.read_exact(frame.bytes()) {
            // Return the allocation even when TCP ended halfway through a
            // block. The replacement must overwrite it from byte zero.
            *scratch = frame.raw;
            return Err(LinkLost(error).into());
        }
        ensure!(
            crc32fast::hash(frame.bytes()) == crc,
            "连续流 CRC32 校验失败，偏移 {offset}"
        );
        if tx.send(Incoming::Frame(frame)).is_err() {
            return Ok(());
        }
        let next = pool.lock().unwrap().pop();
        *scratch = next.unwrap_or_else(|| vec![0; BLOCK + PAGE]);
    }
}

struct Metrics {
    partition: &'static str,
    channels: usize,
    received: u64,
    peak: u64,
    max_write: Duration,
    interval_max_write: Duration,
    write_ns: u64,
    wait_ns: u64,
    ack_ns: u64,
    readback_cnt: u64,
    readback_ns: u64,
    lane_drops: u64,
    commit_ms: Option<f64>,
    free_mib: Option<u64>,
    warned_low_space: bool,
    failure_stage: &'static str,
    last: Instant,
    last_bytes: u64,
}

impl Metrics {
    fn reset_interval(&mut self) {
        self.interval_max_write = Duration::ZERO;
        self.write_ns = 0;
        self.wait_ns = 0;
        self.ack_ns = 0;
        self.readback_ns = 0;
        self.last = Instant::now();
        self.last_bytes = self.received;
    }

    fn log(&mut self, session: &Session, stream: &PausedStream, state: &str) {
        if state == "sample" && self.last.elapsed() < SAMPLE_INTERVAL {
            return;
        }
        // Query the actual staging volume, including mount points and quotas.
        // Compressed size is unknown. Warn without rejecting a fitting archive.
        if matches!(state, "start" | "sample" | "failed") {
            self.free_mib = available_mib(&stream.stage.temp);
            if let Some(free) = self.free_mib {
                if !self.warned_low_space && free < 8192 && self.received >= 128 * BLOCK as u64 {
                    session.status(format!("备份目标盘仅剩 {free} MiB 可用，请注意剩余空间。"));
                    self.warned_low_space = true;
                }
            }
        }
        self.report(
            session,
            stream.stage.position,
            stream.duplicates,
            stream.resumes,
            state,
        );
    }

    fn report(
        &mut self,
        session: &Session,
        written: u64,
        duplicates: u64,
        resumes: u64,
        state: &str,
    ) {
        let elapsed = self.last.elapsed();
        let rate = (self.received - self.last_bytes) as f64
            / BLOCK as f64
            / elapsed.as_secs_f64().max(0.000001);
        let mut commit_part = self
            .commit_ms
            .map(|ms| format!(" commit_ms={ms:.2}"))
            .unwrap_or_default();
        if let Some(free) = self.free_mib {
            commit_part.push_str(&format!(" free_mib={free}"));
        }
        session.diagnostic(&format!(
            "stream state={state} partition={} channels={} written={} received={} rate_mib_s={rate:.1} max_write_ms={:.2} peak_write_ms={:.2} write_ms={:.2} wait_ms={:.2} ack_ms={:.2} readback_cnt={} readback_ms={:.2} lane_drops={} backlog_mib={:.2} peak_backlog_mib={:.2} duplicates={} resumes={}{commit_part}",
            self.partition,
            self.channels,
            written.min(self.received),
            self.received,
            self.interval_max_write.as_secs_f64() * 1000.0,
            self.max_write.as_secs_f64() * 1000.0,
            self.write_ns as f64 / 1_000_000.0,
            self.wait_ns as f64 / 1_000_000.0,
            self.ack_ns as f64 / 1_000_000.0,
            self.readback_cnt,
            self.readback_ns as f64 / 1_000_000.0,
            self.lane_drops,
            self.received.saturating_sub(written) as f64 / BLOCK as f64,
            self.peak as f64 / BLOCK as f64,
            duplicates,
            resumes,
        ));
        self.reset_interval();
    }
}

struct Window<'a> {
    pending: BTreeMap<u64, Frame>,
    recent: VecDeque<Frame>,
    tail: Option<u64>,
    tail_acked: bool,
    window_bytes: u64,
    archive_count: usize,
    hfx3: bool,
    dropped_lanes: &'a mut [bool],
    pool: &'a Mutex<Vec<Vec<u8>>>,
    batch: &'a mut [u8],
    sockets: &'a [TcpStream],
    session: &'a Session,
    metrics: &'a mut Metrics,
}

impl Window<'_> {
    fn recycle(&self, frame: Frame) {
        let mut pool = self.pool.lock().unwrap();
        if pool.len() < MAX_POOLED_BUFFERS / self.archive_count {
            pool.push(frame.raw);
        }
    }

    fn accept(&mut self, stream: &mut PausedStream, mut frame: Frame) -> Result<()> {
        let offset = frame.offset;
        if offset < stream.prefix {
            ensure!(frame.len == BLOCK, "已写入的整块被重派为短块");
            // Compare actual bytes even if both independently validated CRCs
            // match. A very late original may be older than the sender window.
            if let Some(previous) = self.recent.iter_mut().find(|f| f.offset == offset) {
                ensure!(
                    previous.bytes() == frame.bytes(),
                    "重派块内容冲突，偏移 {offset}"
                );
            } else {
                let rb_start = Instant::now();
                let file = stream.stage.file.as_mut().unwrap();
                file.seek(SeekFrom::Start(offset))
                    .and_then(|_| file.read_exact(&mut self.batch[..BLOCK]))
                    .and_then(|_| file.seek(SeekFrom::Start(stream.prefix)))
                    .inspect_err(|_| self.metrics.failure_stage = "readback")?;
                self.metrics.readback_cnt += 1;
                self.metrics.readback_ns += rb_start.elapsed().as_nanos() as u64;
                ensure!(
                    self.batch[..BLOCK] == *frame.bytes(),
                    "迟到块内容冲突，偏移 {offset}"
                );
            }
        } else if let Some(previous) = self.pending.get_mut(&offset) {
            ensure!(
                previous.bytes() == frame.bytes(),
                "排队的重派块内容冲突，偏移 {offset}"
            );
        } else {
            ensure!(offset - stream.prefix < self.window_bytes, "超出连续流确认窗口");
            ensure!(
                self.tail.is_none_or(|tail| offset < tail),
                "短块后又收到数据"
            );
            if frame.len < BLOCK {
                ensure!(
                    self.pending.range(offset..).next().is_none(),
                    "短块不是末块"
                );
                self.tail = Some(offset);
            }
            self.metrics.received += frame.len as u64;
            self.metrics.peak = self.metrics.peak.max(self.metrics.received - stream.prefix);
            self.pending.insert(offset, frame);
            return Ok(());
        }
        stream.duplicates += 1;
        self.recycle(frame);
        Ok(())
    }

    fn flush_prefix(&mut self, stream: &mut PausedStream, ct: &mut TcpStream) -> Result<()> {
        // No coalescing timer: even a single available full block gets an ACK.
        // This also breaks the sender's "wait for the last ACK before EOF" cycle.
        while self
            .pending
            .get(&stream.prefix)
            .is_some_and(|f| f.len == BLOCK)
        {
            let start = stream.prefix;
            let mut bytes = BLOCK;
            while bytes < WRITE_BATCH
                && self
                    .pending
                    .get(&(start + bytes as u64))
                    .is_some_and(|f| f.len == BLOCK)
            {
                bytes += BLOCK;
            }
            let data = if bytes == BLOCK {
                self.pending.get_mut(&start).unwrap().bytes()
            } else {
                for pos in (0..bytes).step_by(BLOCK) {
                    let frame = self.pending.get_mut(&(start + pos as u64)).unwrap();
                    self.batch[pos..pos + BLOCK].copy_from_slice(frame.bytes());
                }
                &mut self.batch[..bytes]
            };
            let before = Instant::now();
            stream.stage.write_at(start, data)
                .inspect_err(|_| self.metrics.failure_stage = "write")?;
            let spent = before.elapsed();
            self.metrics.write_ns += spent.as_nanos() as u64;
            self.metrics.interval_max_write = self.metrics.interval_max_write.max(spent);
            self.metrics.max_write = self.metrics.max_write.max(spent);
            stream.prefix += bytes as u64;
            for pos in (0..bytes).step_by(BLOCK) {
                let frame = self.pending.remove(&(start + pos as u64)).unwrap();
                self.session
                    .add_channel_bytes(&self.sockets[frame.lane], BLOCK as u64);
                if self.recent.len() == RECENT_BLOCKS / self.archive_count {
                    let old = self.recent.pop_front().unwrap();
                    self.recycle(old);
                }
                self.recent.push_back(frame);
            }
            let ack_before = Instant::now();
            event(ct, 2, stream.prefix)?;
            self.metrics.ack_ns += ack_before.elapsed().as_nanos() as u64;
        }
        // In HFX3, acknowledge receipt and CRC verification of a short tail
        // block so surviving lanes do not emit EOF before the tail is safe.
        if self.hfx3 && !self.tail_acked {
            if let Some(tail_off) = self.tail {
                if tail_off == stream.prefix {
                    if let Some(tail_frame) = self.pending.get(&tail_off) {
                        let ack_before = Instant::now();
                        event(ct, 2, stream.prefix + tail_frame.len as u64)?;
                        self.metrics.ack_ns += ack_before.elapsed().as_nanos() as u64;
                        self.tail_acked = true;
                    }
                }
            }
        }
        Ok(())
    }

    fn receive(
        &mut self,
        stream: &mut PausedStream,
        ct: &mut TcpStream,
        rx: Receiver<Incoming>,
    ) -> Result<u64> {
        let mut active = self.sockets.len();
        let mut eof_lanes = 0usize;
        while active > 0 {
            let wait_start = Instant::now();
            let first = match rx.recv_timeout(CONTROL_POLL_INTERVAL) {
                Ok(item) => {
                    self.metrics.wait_ns += wait_start.elapsed().as_nanos() as u64;
                    item
                }
                Err(RecvTimeoutError::Timeout) => {
                    self.metrics.wait_ns += wait_start.elapsed().as_nanos() as u64;
                    self.metrics.log(self.session, stream, "sample");
                    check_control(ct)?;
                    continue;
                }
                Err(RecvTimeoutError::Disconnected) => bail!("连续流接收线程异常结束"),
            };
            for item in std::iter::once(first).chain(rx.try_iter().take(7)) {
                match item {
                    Incoming::Frame(frame) => self.accept(stream, frame)?,
                    Incoming::Eof => {
                        active -= 1;
                        eof_lanes += 1;
                    }
                    Incoming::LaneLost(lane, err) => {
                        active -= 1;
                        self.metrics.lane_drops += 1;
                        if self.hfx3 && (active > 0 || eof_lanes > 0) {
                            self.dropped_lanes[lane] = true;
                            let _ = self.sockets[lane].shutdown(Shutdown::Both);
                            continue;
                        }
                        return Err(err);
                    }
                    Incoming::Fatal(err) => {
                        self.metrics.failure_stage = "frame";
                        return Err(err);
                    }
                }
            }
            self.flush_prefix(stream, ct)?;
            self.metrics.log(self.session, stream, "sample");
        }
        if eof_lanes == 0 {
            return Err(LinkLost(io::ErrorKind::UnexpectedEof.into()).into());
        }
        let mut size = stream.prefix;
        let mut tail_lane = None;
        if let Some(tail) = self.tail {
            ensure!(tail == size && self.pending.len() == 1, "末块前存在空洞");
            let mut frame = self.pending.remove(&tail).unwrap();
            let len = frame.len;
            let padded = if stream.stage.direct {
                len.next_multiple_of(PAGE)
            } else {
                len
            };
            let bytes = aligned(&mut frame.raw, BLOCK);
            bytes[len..padded].fill(0);
            let before = Instant::now();
            stream.stage.write_at(tail, &bytes[..padded])
                .inspect_err(|_| self.metrics.failure_stage = "tail_write")?;
            let spent = before.elapsed();
            self.metrics.write_ns += spent.as_nanos() as u64;
            self.metrics.interval_max_write = self.metrics.interval_max_write.max(spent);
            self.metrics.max_write = self.metrics.max_write.max(spent);
            size += len as u64;
            tail_lane = Some(frame.lane);
            self.recycle(frame);
        }
        ensure!(
            self.pending.is_empty() && size == self.metrics.received,
            "连续流存在空洞"
        );
        while let Some(frame) = self.recent.pop_front() {
            self.recycle(frame);
        }
        let ack_before = Instant::now();
        event(ct, 1, size)?;
        self.metrics.ack_ns += ack_before.elapsed().as_nanos() as u64;
        if let Some(lane) = tail_lane {
            self.session
                .add_channel_bytes(&self.sockets[lane], size - stream.prefix);
        }
        Ok(size)
    }
}

impl Channels {
    pub(in crate::hfx) fn windowed(
        &mut self,
        ct: &mut TcpStream,
        root: &Path,
        session: &Session,
        hfx3: bool,
    ) -> Result<()> {
        let dest = ct.utf()?;
        let mtime = ct.long()?;
        let verify = ct.flag()?;
        let id = ct.utf()?;
        let from = ct.long()?;
        let opened = (|| {
            ensure!(verify, "确认流必须启用 CRC32");
            PausedStream::open(session, root, dest, mtime, id, from)
        })();
        let mut stream = match opened {
            Ok(stream) => stream,
            Err(e) => {
                report_error(session, "open", &e);
                return failure(ct, &e, false);
            }
        };
        session.status(format!(
            "连续接收 · {} · 起点 {}",
            stream.dest, stream.prefix
        ));
        let sockets = &self.sockets;
        let archive_count = self.archive_count;
        let window_bytes = if hfx3 { WINDOW_HFX3 / archive_count as u64 } else { WINDOW_HFX2 };
        let mut dropped_lanes = vec![false; sockets.len()];
        let mut metrics = Metrics {
            partition: crate::diagnostics::partition(&stream.dest),
            channels: sockets.len(),
            received: stream.prefix,
            peak: 0,
            max_write: Duration::ZERO,
            interval_max_write: Duration::ZERO,
            write_ns: 0,
            wait_ns: 0,
            ack_ns: 0,
            readback_cnt: 0,
            readback_ns: 0,
            lane_drops: 0,
            commit_ms: None,
            free_mib: None,
            warned_low_space: false,
            failure_stage: "validation",
            last: Instant::now(),
            last_bytes: stream.prefix,
        };
        metrics.log(session, &stream, "start");
        if let Some(free) = metrics.free_mib {
            if free < 8192 {
                session.status(format!("当前备份目标盘可用空间不足 8 GiB（剩余 {free} MiB）。"));
                metrics.warned_low_space = true;
            }
        }
        if let Err(e) = event(ct, 1, stream.prefix) {
            report_error(session, "transport", &e);
            stream.pause(session);
            return Err(e);
        }
        let pool = Mutex::new(std::mem::take(&mut self.recycle));
        self.batch.resize(WRITE_BATCH + PAGE, 0);
        let mut fresh: Vec<Option<TcpStream>> = (0..sockets.len()).map(|_| None).collect();
        let stopping = std::sync::atomic::AtomicBool::new(false);
        let repairable = !self.replacements.is_empty();
        let result = thread::scope(|scope| {
            let (tx, rx) = mpsc::sync_channel(MAX_READY_BUFFERS / archive_count);
            let mut repairs = self.replacements.iter_mut();
            for (lane, ((wire, scratch), replacement)) in sockets.iter().zip(&mut self.buffers).zip(&mut fresh).enumerate() {
                let tx = tx.clone();
                let pool = &pool;
                let repair = repairs.next();
                let stopping = &stopping;
                scope.spawn(move || {
                    let msg = loop {
                        let current = replacement.as_ref().unwrap_or(wire);
                        let err = match read_lane(current, lane, scratch, pool, &tx) {
                            Ok(()) => break Incoming::Eof,
                            Err(e) if e.is::<LinkLost>() => e,
                            Err(e) => break Incoming::Fatal(e),
                        };
                        let Some(ref queue) = repair else { break Incoming::LaneLost(lane, err) };
                        // Only this reader waits. Other readers and the cumulative
                        // checkpoint keep running. Never reuse a partial frame.
                        let until = Instant::now() + Duration::from_secs(5);
                        loop {
                            if stopping.load(Ordering::Acquire) || session.stopped() { return; }
                            match queue.recv_timeout(Duration::from_millis(100)) {
                                Ok(new) => {
                                    *replacement = Some(new);
                                    session.diagnostic(&format!("stream state=lane_rebuilt lane={lane}"));
                                    break;
                                }
                                Err(RecvTimeoutError::Timeout) if Instant::now() < until => continue,
                                _ => { let _ = tx.send(Incoming::LaneLost(lane, err)); return; }
                            }
                        }
                    };
                    let _ = tx.send(msg);
                });
            }
            drop(tx);
            let mut window = Window {
                pending: BTreeMap::new(),
                recent: VecDeque::with_capacity(RECENT_BLOCKS / archive_count),
                tail: None,
                tail_acked: false,
                window_bytes,
                archive_count,
                hfx3,
                dropped_lanes: &mut dropped_lanes,
                pool: &pool,
                batch: aligned(&mut self.batch, WRITE_BATCH),
                sockets,
                session,
                metrics: &mut metrics,
            };
            // Moving rx into receive drops it on every error path, releasing
            // senders which are blocked on a full channel before scope joins.
            let result = window.receive(&mut stream, ct, rx);
            if let Err(e) = &result {
                stopping.store(true, Ordering::Release);
                if repairable {
                    // Also wake a reader already blocked on a replacement.
                    for wire in session.slot().sockets.lock().unwrap().iter().skip(1) {
                        Session::cancel_socket(wire);
                    }
                }
                if e.is::<LinkLost>() {
                    report_error(session, "transport", e);
                    let _ = ct.shutdown(Shutdown::Both);
                } else {
                    report_error(session, window.metrics.failure_stage, e);
                    let _ = failure(ct, e, false);
                }
                for socket in sockets {
                    Session::cancel_socket(socket);
                }
            }
            result
        });
        let size = match result {
            Ok(size) => size,
            Err(e) => {
                if e.is::<LinkLost>() && !session.stopped() {
                    metrics.log(session, &stream, "paused");
                    stream.pause(session);
                } else {
                    metrics.log(session, &stream, "failed");
                }
                return Err(e);
            }
        };
        self.recycle = pool.into_inner().unwrap();
        self.recycle.truncate((2 * sockets.len()).min(32));
        for (wire, new) in self.sockets.iter_mut().zip(fresh) {
            if let Some(new) = new { *wire = new; }
        }
        if repairable {
            let via_adb = session.0.adb.load(Ordering::Relaxed);
            let adb_peer = if via_adb { Some(ct.peer_addr()?) } else { None };
            session.slot().routes.register(&self.sockets, adb_peer)?;
        }
        // Permanently prune any lanes isolated during this archive so later
        // config uploads and archives never reuse a closed socket.
        if dropped_lanes.iter().any(|&d| d) {
            let mut keep_idx = 0usize;
            self.sockets.retain(|_| {
                let keep = !dropped_lanes[keep_idx];
                keep_idx += 1;
                keep
            });
            let mut buf_idx = 0usize;
            self.buffers.retain(|_| {
                let keep = !dropped_lanes[buf_idx];
                buf_idx += 1;
                keep
            });
        }
        // Until the decision byte arrives no commit can have occurred. This
        // includes a final event lost between the OS send queue and Android.
        ct.set_read_timeout(Some(Duration::from_secs(180)))?;
        let pack_ok = match ct.field::<1>() {
            Ok([0]) => false,
            Ok([1]) => true,
            Ok(_) => bail!("无效的归档提交决定"),
            Err(err) => {
                report_error(session, "transport", &err);
                metrics.log(session, &stream, "paused");
                stream.pause(session);
                return Err(err);
            }
        };
        let reported = ct.long().inspect_err(|e| report_error(session, "transport", e))?;
        if !pack_ok {
            session.status(format!("手机打包失败 · {}", ct.utf()?));
            ct.set_read_timeout(None)?;
            metrics.log(session, &stream, "aborted");
            drop(stream);
            ct.write_all(&[1])?;
            return Ok(());
        }
        ct.set_read_timeout(None)?;
        if size != reported || session.stopped() {
            metrics.log(session, &stream, "failed");
            return failure(ct, &anyhow::anyhow!("归档长度不符或连接已停止"), false);
        }
        let before = Instant::now();
        let committed = stream.stage.commit(size);
        let commit_spent = before.elapsed();
        metrics.commit_ms = Some(commit_spent.as_secs_f64() * 1000.0);
        metrics.max_write = metrics.max_write.max(commit_spent);
        metrics.report(
            session,
            size,
            stream.duplicates,
            stream.resumes,
            if committed.is_ok() {
                "complete"
            } else {
                "failed"
            },
        );
        match committed {
            Ok(()) => {
                session.status(format!("已保存 · {}", stream.dest));
                ct.write_all(&[1])?;
                Ok(())
            }
            Err(e) => {
                report_error(session, "commit", &e);
                failure(ct, &e, false)
            }
        }
    }
}
