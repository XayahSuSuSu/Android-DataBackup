//! PAR1 (op 28) and FLEX1 (op 29). Only the original control socket may create archive workers.
//! Dial the already approved peers, never an address supplied by this request.
use super::*;
use std::sync::mpsc::{sync_channel, SyncSender};

pub(super) struct Workers<'a> {
    session: &'a Session,
    handles: [Option<thread::JoinHandle<()>>; 4],
    width: Option<usize>,
    replacements: [Vec<SyncSender<TcpStream>>; 4],
}

impl<'a> Workers<'a> {
    pub(super) fn new(session: &'a Session) -> Self {
        Self {
            session,
            handles: Default::default(),
            width: None,
            replacements: Default::default(),
        }
    }

    fn close(&mut self, index: usize) {
        self.replacements[index].clear();
        Session::close_slot(&self.session.0.transfers[index + 1]);
        if let Some(worker) = self.handles[index].take() {
            let _ = worker.join();
        }
    }

    // Only the original metadata connection can replace a worker lane. Never
    // accept an address or port from the repair request. Each queue has room
    // for one replacement and belongs to exactly one lifetime of the worker.
    pub(super) fn repair(&mut self, ct: &mut TcpStream, lanes: &Channels) -> Result<()> {
        let [index, lane] = ct.field::<2>()?.map(usize::from);
        let token = ct.field::<16>()?;
        let result = (|| -> Result<()> {
            let tx = self.replacements.get(index).and_then(|v| v.get(lane))
                .context("通道不支持在线补建")?;
            let addr = lanes.sockets.get(lane).context("通道已关闭")?.peer_addr()?;
            let mut socket = TcpStream::connect_timeout(&addr, Duration::from_secs(2))?;
            socket.set_nodelay(true)?;
            socket.set_write_timeout(Some(Duration::from_secs(2)))?;
            socket.write_all(&token)?;
            socket.set_read_timeout(Some(DATA_TIMEOUT))?;
            socket.set_write_timeout(Some(DATA_TIMEOUT))?;
            let _ = SockRef::from(&socket).set_recv_buffer_size(8 * BLOCK);
            let mut tracked = self.session.0.transfers[index + 1].sockets.lock().unwrap();
            let previous = tracked.get_mut(lane + 1).context("任务已结束")?;
            let clone = socket.try_clone()?;
            tx.try_send(socket).map_err(|_| anyhow::anyhow!("通道已经关闭或正在补建"))?;
            let _ = previous.shutdown(std::net::Shutdown::Both);
            *previous = clone;
            Ok(())
        })();
        match result {
            Ok(()) => ct.write_all(&[1])?,
            Err(_) => ct.write_all(&[0])?,
        }
        Ok(())
    }

    pub(super) fn open(
        &mut self,
        ct: &mut TcpStream,
        lanes: &Channels,
        root: &Path,
        flexible: bool,
    ) -> Result<()> {
        let [index, width] = ct.field::<2>()?.map(usize::from);
        let token = ct.field::<16>()?;
        ensure!(
            ((2..=4).contains(&width) || (flexible && width == 1))
                && index < width
                && width <= lanes.sockets.len()
                && *self.width.get_or_insert(width) == width,
            "无效的并发任务分组"
        );
        self.close(index);
        let worker = Session(self.session.0.clone(), index + 1);
        let peer = ct.peer_addr()?;
        let connect = |addr, tag| -> Result<TcpStream> {
            ensure!(!worker.stopped(), "连接已取消");
            let mut socket = TcpStream::connect_timeout(&addr, Duration::from_secs(3))?;
            worker.track(&socket)?;
            socket.set_nodelay(true)?;
            socket.set_write_timeout(Some(Duration::from_secs(15)))?;
            socket.write_all(&token)?;
            socket.write_all(&[tag])?;
            Ok(socket)
        };
        let opened = (|| -> Result<_> {
            let control = connect(peer, 0)?;
            let mut sockets = Vec::new();
            // FLEX1 parks spare sockets for the same USB peer. The sender
            // shares a single active-lane budget across all running archives.
            let (start, end, step) = if flexible {
                let limit = lanes.sockets.len().div_ceil(width).max(8);
                (0, lanes.sockets.len().min(limit), 1)
            } else {
                (index, lanes.sockets.len(), width)
            };
            for lane in (start..end).step_by(step) {
                let stream = connect(lanes.sockets[lane].peer_addr()?, (lane + 1) as u8)?;
                stream.set_read_timeout(Some(DATA_TIMEOUT))?;
                stream.set_write_timeout(Some(DATA_TIMEOUT))?;
                let _ = SockRef::from(&stream).set_recv_buffer_size(8 * BLOCK);
                sockets.push(stream);
            }
            let adb = worker.0.adb.load(Ordering::Relaxed);
            worker
                .slot()
                .routes
                .register(&sockets, adb.then_some(peer))?;
            let mut channels = Channels::new(sockets);
            channels.archive_count = width;
            if flexible {
                for _ in &channels.sockets {
                    let (tx, rx) = sync_channel(1);
                    self.replacements[index].push(tx);
                    channels.replacements.push(rx);
                }
            }
            Ok((control, channels))
        })();
        let (mut control, mut channels) = match opened {
            Ok(pair) => pair,
            Err(e) => {
                self.close(index);
                return failure(ct, &e, false);
            }
        };
        let root = root.to_owned();
        self.handles[index] = Some(
            thread::Builder::new()
                .name(format!("archive-{index}"))
                .spawn(move || {
                    let result = (|| -> Result<()> {
                        while !worker.stopped() {
                            match control.short()? {
                                27 => channels.windowed(&mut control, &root, &worker, true)?,
                                6 => {
                                    control.write_all(&[1])?;
                                    break;
                                }
                                _ => bail!("无效的并发归档命令"),
                            }
                        }
                        Ok(())
                    })();
                    if result.is_err() && !worker.stopped() {
                        worker.diagnostic("stream state=disconnected");
                    }
                    // Also close the tracked clones, so a failed worker wakes the phone.
                    Session::close_slot(worker.slot());
                })?,
        );
        self.session
            .status(format!("并发备份 · 任务 {} / {width} 已连接", index + 1));
        self.session.diagnostic(&format!(
            "stream state=ready slot={} width={width}",
            index + 1
        ));
        ct.write_all(&[1])?;
        Ok(())
    }
}

impl Drop for Workers<'_> {
    fn drop(&mut self) {
        for index in 0..self.handles.len() {
            self.close(index);
        }
    }
}
