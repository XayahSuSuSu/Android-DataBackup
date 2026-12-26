use super::*;
use std::{env, net::TcpListener, thread, time::Instant};

/// Launched by source/core/hfx's RustReceiverInteropTest in the host JVM.
#[test]
#[ignore = "requires the Kotlin HFXServerEngine test peer"]
fn jvm_peer() -> Result<()> {
    let root = env::var_os("HFX_TEST_ROOT").context("HFX_TEST_ROOT")?;
    let root = crate::paths::prepare(Path::new(&root))?;
    let port = env::var("HFX_TEST_PORT")?.parse::<u16>()?;
    let until = Instant::now() + Duration::from_secs(15);
    let ct = loop {
        match TcpStream::connect(("127.0.0.1", port)) {
            Ok(ct) => break ct,
            Err(_) if Instant::now() < until => thread::sleep(Duration::from_millis(50)),
            Err(err) => return Err(err.into()),
        }
    };
    run(ct, &root, &Session::default())
}

struct Scratch(PathBuf);

impl Scratch {
    fn create() -> Result<Self> {
        let mut random = [0u8; 12];
        getrandom::fill(&mut random).unwrap();
        let dir = env::temp_dir().join(format!("hfx-test-{random:x?}"));
        fs::create_dir(&dir)?;
        Ok(Self(dir.canonicalize()?))
    }
}

impl Drop for Scratch {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

fn phone(root: &Path) -> Result<(TcpStream, Vec<TcpStream>, thread::JoinHandle<Result<()>>)> {
    let listener = TcpListener::bind(("127.0.0.1", 0))?;
    let addr = listener.local_addr()?;
    let root = root.to_path_buf();
    let worker = thread::spawn(move || run(TcpStream::connect(addr)?, &root, &Session::default()));
    let mut ct = listener.accept()?.0;
    ct.set_read_timeout(Some(Duration::from_secs(10)))?;
    ct.set_nodelay(true)?;
    assert_eq!(&ct.field::<4>()?, b"HFXC");
    assert_eq!(ct.int()?, 401);
    let mut hello = vec![1, 0, 0, 0, 2];
    for name in ["USB_1", "USB_2"] {
        utf(&mut hello, name)?;
        hello.extend([4, 127, 0, 0, 1, 0]);
    }
    ct.write_all(&hello)?;
    let mut data = Vec::new();
    for name in ["USB_1", "USB_2"] {
        assert!(ct.flag()?);
        assert_eq!(ct.utf()?, name);
        data.push(listener.accept()?.0);
        ct.write_all(&[1])?;
    }
    ct.write_all(&1024u32.to_be_bytes())?;
    assert!(ct.flag()?);
    ct.write_all(&[1])?;
    assert_eq!(ct.int()?, 0);
    assert_eq!(ct.utf()?, "/");
    Ok((ct, data, worker))
}

fn begin(ct: &mut TcpStream) -> Result<()> {
    let mut frame = 25u16.to_be_bytes().to_vec();
    utf(&mut frame, "/存档 🌈.tar")?;
    frame.extend(0u64.to_be_bytes());
    frame.push(1);
    ct.write_all(&frame)?;
    assert!(ct.flag()?);
    Ok(())
}

fn block(data: &mut TcpStream, offset: u64, bytes: &[u8], crc: u32) -> Result<()> {
    let mut frame = 2u16.to_be_bytes().to_vec();
    frame.extend(offset.to_be_bytes());
    frame.extend((bytes.len() as u32).to_be_bytes());
    frame.extend(crc.to_be_bytes());
    data.write_all(&frame)?;
    data.write_all(bytes)?;
    Ok(())
}

fn commit(ct: &mut TcpStream, data: &mut [TcpStream], size: u64) -> Result<bool> {
    for socket in data {
        socket.write_all(&3u16.to_be_bytes())?;
    }
    assert!(ct.flag()?);
    let mut ack = vec![1];
    ack.extend(size.to_be_bytes());
    ct.write_all(&ack)?;
    let success = ct.flag()?;
    if !success {
        assert!(!ct.utf()?.is_empty());
    }
    Ok(success)
}

#[test]
fn v401_rejects_holes_crc_errors_and_root_deletion() -> Result<()> {
    let root = Scratch::create()?;
    let archive = root.0.join("存档 🌈.tar");
    fs::write(&archive, b"previous")?;
    let (mut ct, mut data, worker) = phone(&root.0)?;
    for invalid in ["/", "/../", "/foo/..", "C:/windows"] {
        ct.write_all(&2u16.to_be_bytes())?;
        utf(&mut ct, invalid)?;
        assert!(!ct.flag()?);
    }
    begin(&mut ct)?;
    block(&mut data[1], 2, b"cd", crc32fast::hash(b"cd"))?;
    assert!(!commit(&mut ct, &mut data, 4)?);
    assert_eq!(fs::read(&archive)?, b"previous");

    begin(&mut ct)?;
    block(&mut data[1], 2, b"cd", crc32fast::hash(b"cd"))?;
    block(&mut data[0], 0, b"ab", crc32fast::hash(b"ab"))?;
    assert!(commit(&mut ct, &mut data, 4)?);
    assert_eq!(fs::read(&archive)?, b"abcd");

    begin(&mut ct)?;
    block(&mut data[0], 0, b"bad", 0)?;
    assert!(!ct.flag()?);
    assert!(ct.utf()?.contains("CRC32"));
    assert!(worker.join().unwrap().is_err());
    assert_eq!(fs::read(&archive)?, b"abcd");
    assert_eq!(fs::read_dir(&root.0)?.count(), 1);
    Ok(())
}

#[test]
#[ignore = "writes a temporary 128 MiB archive to measure loopback throughput"]
fn loopback_benchmark() -> Result<()> {
    let root = Scratch::create()?;
    let (mut ct, mut data, worker) = phone(&root.0)?;
    let payload = vec![0x55; BLOCK];
    let crc = crc32fast::hash(&payload);
    let start = Instant::now();
    begin(&mut ct)?;
    thread::scope(|scope| {
        for (id, socket) in data.iter_mut().enumerate() {
            let payload = &payload;
            scope.spawn(move || {
                for index in (id..128).step_by(2) {
                    block(socket, (index * BLOCK) as u64, payload, crc).unwrap();
                }
            });
        }
    });
    assert!(commit(&mut ct, &mut data, 128 * BLOCK as u64)?);
    let elapsed = start.elapsed().as_secs_f64();
    println!(
        "128 MiB / {elapsed:.3}s = {:.1} MiB/s (two loopback sockets, CRC32, sync_all, rename)",
        128.0 / elapsed
    );
    ct.write_all(&6u16.to_be_bytes())?;
    assert!(ct.flag()?);
    worker.join().unwrap()
}
