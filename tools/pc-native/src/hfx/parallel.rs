//! PAR1 (op 28). Only the original control socket may create archive workers.
//! Dial the already approved peers, never an address supplied by this request.
use super::*;

pub(super) struct Workers<'a> {
    session: &'a Session,
    handles: [Option<thread::JoinHandle<()>>; 4],
    width: Option<usize>,
}

impl<'a> Workers<'a> {
    pub(super) fn new(session: &'a Session) -> Self {
        Self {
            session,
            handles: Default::default(),
            width: None,
        }
    }

    fn close(&mut self, index: usize) {
        Session::close_slot(&self.session.0.transfers[index + 1]);
        if let Some(worker) = self.handles[index].take() {
            let _ = worker.join();
        }
    }

    pub(super) fn open(&mut self, ct: &mut TcpStream, lanes: &Channels, root: &Path) -> Result<()> {
        let [index, width] = ct.field::<2>()?.map(usize::from);
        let token = ct.field::<16>()?;
        ensure!(
            (2..=4).contains(&width)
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
            for lane in (index..lanes.sockets.len()).step_by(width) {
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
