use super::*;
use std::{env, net::TcpListener, thread, time::Instant};

#[test]
fn adb_defaults_to_discovery_and_only_mode_preserves_the_selected_serial() -> Result<()> {
    assert_eq!(crate::adb_mode("adb")?, (true, None));
    assert_eq!(crate::adb_mode("adb:ABC123")?, (true, Some("ABC123")));
    assert_eq!(crate::adb_mode("adb-only")?, (false, None));
    assert_eq!(
        crate::adb_mode("adb-only:192.0.2.8:5555")?,
        (false, Some("192.0.2.8:5555"))
    );
    assert!(crate::adb_mode("adb:").is_err());
    assert!(crate::adb_mode("adb-only+192.0.2.8").is_err());
    Ok(())
}

#[test]
#[ignore = "optional read-only check against an explicitly selected ADB phone"]
fn connected_phone_wifi_address() -> Result<()> {
    let serial = std::env::var("HFX_TEST_SERIAL")?;
    let expected: Ipv4Addr = std::env::var("HFX_TEST_WIFI")?.parse()?;
    ensure!(!serial.trim().is_empty(), "ADB device serial is required");
    let session = Session::default();
    assert_eq!(device_wifi(&serial, &session), Some(expected));
    Ok(())
}

#[test]
fn automatic_secondary_requires_matching_device_address_and_interface() {
    let wifi: SocketAddr = "192.0.2.8:5740".parse().unwrap();
    let usb: SocketAddr = "127.0.0.1:12345".parse().unwrap();
    let wired: SocketAddr = "192.0.2.7:5740".parse().unwrap();
    let active = "1: lo    inet 127.0.0.1/8 scope host lo\r\n\
        9: rndis0    inet 192.0.2.7/24 scope global rndis0\n\
        18: wlan0@if2   inet 192.0.2.8/24 brd 192.0.2.255 scope global wlan0\\       valid_lft forever preferred_lft forever\n";
    let offered = vec![
        ("USB_ADB".into(), usb.ip()),
        ("rndis0".into(), wired.ip()),
        ("wlan0".into(), wifi.ip()),
    ];
    assert_eq!(wifi_address(active).map(IpAddr::V4), Some(wifi.ip()));
    assert_eq!(
        wifi_address("9: rndis0 inet 192.0.2.7/24 scope global rndis0"),
        None
    );
    assert_eq!(
        wifi_address("1: wlan0 inet 127.0.0.1/8 scope host wlan0"),
        None
    );
    assert_eq!(verified_lan(active, &offered, 5740), Some(("wlan0", wifi)));
    let multiline = "11: wlan1: <BROADCAST,MULTICAST> mtu 1500 state DOWN\n    inet 192.0.2.4/24\n\
        12: wlan0@if2: <BROADCAST,MULTICAST,UP,LOWER_UP> mtu 1500 state UP\n\
        link/ether 00:00:00:00:00:00\n    inet 192.0.2.8/24 scope global wlan0\n";
    assert_eq!(wifi_address(multiline).map(IpAddr::V4), Some(wifi.ip()));
    assert_eq!(
        verified_lan(multiline, &offered, 5740),
        Some(("wlan0", wifi))
    );
    assert_eq!(
        verified_lan(active, &offered[..2], 5740),
        Some(("rndis0", wired))
    );
    assert_eq!(verified_lan(active, &offered[..1], 5740), None);
    for bad in [
        "1: wlan1 inet 192.0.2.8/24",
        "1: wlan0 inet 192.0.2.9/24",
        "1: wlan0 inet 192.0.2.8/24 tentative",
        "1: wlan0 inet 192.0.2.8/24 deprecated",
        "1: wlan0 inet 192.0.2.8/24 DOWN",
        "unexpected shell response",
        "",
    ] {
        assert_eq!(verified_lan(bad, &offered, 5740), None, "{bad}");
    }
    let confirmed = verified_lan(active, &offered, 5740).unwrap().1;
    assert_eq!(
        endpoints(&offered, usb, true, Some(confirmed), true),
        vec![Some(usb), None, Some(wifi)]
    );
}

#[test]
fn route_plan_uses_only_explicit_endpoints_and_preserves_usb_parallelism() {
    let usb: SocketAddr = "127.0.0.1:49786".parse().unwrap();
    let lan: SocketAddr = "192.0.2.8:5740".parse().unwrap();
    let mut offered: Vec<_> = (0..7).map(|i| (format!("USB_ADB_{i}"), usb.ip())).collect();
    offered.push(("wlan0".into(), lan.ip()));
    offered.push(("other".into(), "192.0.2.9".parse().unwrap()));
    let mut desired = vec![Some(usb); 7];
    desired.extend([None, None]);
    assert_eq!(endpoints(&offered, usb, true, None, true), desired);
    desired[7] = Some(lan);
    assert_eq!(endpoints(&offered, usb, true, Some(lan), true), desired);
    assert_eq!(
        endpoints(&offered, usb, true, None, false),
        vec![Some(usb); 9]
    );
    let mut direct = vec![None; 9];
    direct[7] = Some(lan);
    assert_eq!(endpoints(&offered, lan, false, None, true), direct);
    // A manually provided RNDIS address may not be listed by the phone.
    let tether = "192.0.2.20:5740".parse().unwrap();
    let fallback = endpoints(&offered, tether, false, None, true);
    assert_eq!(fallback.into_iter().flatten().collect::<Vec<_>>(), [tether]);
}

#[test]
fn optional_skip_marker_retains_transfer_and_records_the_real_transport() -> Result<()> {
    exercise_usb_handshake(true)
}

#[test]
fn legacy_v401_keeps_all_advertised_channels_on_the_approved_peer() -> Result<()> {
    exercise_usb_handshake(false)
}

fn exercise_usb_handshake(can_skip: bool) -> Result<()> {
    let root = Scratch::create()?;
    let listener = TcpListener::bind(("127.0.0.1", 0))?;
    let addr = listener.local_addr()?;
    let folder = root.0.clone();
    let session = Session::default();
    session.0.adb.store(true, Ordering::Relaxed);
    let s = session.clone();
    let worker = thread::spawn(move || run(TcpStream::connect(addr)?, &folder, &s));
    let mut ct = listener.accept()?.0;
    ct.set_read_timeout(Some(Duration::from_secs(4)))?;
    ct.set_nodelay(true)?;
    assert_eq!(&ct.field::<4>()?, b"HFXC");
    assert_eq!(ct.int()?, 401);
    let mut hello = vec![1, 0, 0, 0, 2];
    utf(
        &mut hello,
        if can_skip { "wlan0#HFX-SKIP1" } else { "wlan0" },
    )?;
    hello.extend([4, 192, 0, 2, 8, 0]);
    utf(&mut hello, "USB_ADB")?;
    hello.extend([4, 127, 0, 0, 1, 0]);
    ct.write_all(&hello)?;
    let mut data = Vec::new();
    if can_skip {
        assert!(!ct.flag()?);
        assert_eq!(ct.utf()?, SKIP_MARKER);
    } else {
        assert!(ct.flag()?);
        assert_eq!(ct.utf()?, "wlan0");
        data.push(listener.accept()?.0);
    }
    ct.write_all(&[1])?;
    assert!(ct.flag()?);
    assert_eq!(ct.utf()?, "USB_ADB");
    data.push(listener.accept()?.0);
    ct.write_all(&[1, 0, 0, 0, 128])?;
    assert!(ct.flag()?);
    ct.write_all(&[1])?;
    assert_eq!(ct.int()?, 0);
    assert_eq!(ct.utf()?, "/");
    begin(&mut ct)?;
    block(&mut data[0], 0, b"payload", crc32fast::hash(b"payload"))?;
    assert!(commit(&mut ct, &mut data, 7)?);
    let [adb, direct] = session.0.routes.samples();
    assert_eq!((adb.channels, adb.bytes), (data.len(), 7));
    assert_eq!((direct.channels, direct.bytes), (0, 0));
    ct.write_all(&6u16.to_be_bytes())?;
    assert!(ct.flag()?);
    worker.join().unwrap()?;
    session.shutdown();
    let [adb, _] = session.0.routes.samples();
    assert_eq!((adb.channels, adb.bytes), (0, 7));
    Ok(())
}

#[test]
fn mixed_counters_split_payload_by_connected_socket() -> Result<()> {
    let s = Session::default();
    s.0.adb.store(true, Ordering::Relaxed);
    let usb = TcpListener::bind(("127.0.0.1", 0))?;
    let lan = TcpListener::bind(("127.0.0.1", 0))?;
    let wires = [
        TcpStream::connect(lan.local_addr()?)?,
        TcpStream::connect(usb.local_addr()?)?,
    ];
    s.0.routes.register(&wires, Some(usb.local_addr()?))?;
    s.add_channel_bytes(&wires[0], 3);
    s.add_channel_bytes(&wires[1], 5);
    let [adb, direct] = s.0.routes.samples();
    assert_eq!((adb.channels, adb.bytes), (1, 5));
    assert_eq!((direct.channels, direct.bytes), (1, 3));
    assert_eq!(s.0.bytes.load(Ordering::Relaxed), 8);
    Ok(())
}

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
    phone_with_session(root, Session::default())
}

fn phone_with_session(
    root: &Path,
    session: Session,
) -> Result<(TcpStream, Vec<TcpStream>, thread::JoinHandle<Result<()>>)> {
    let listener = TcpListener::bind(("127.0.0.1", 0))?;
    let addr = listener.local_addr()?;
    let root = root.to_path_buf();
    let worker = thread::spawn(move || run(TcpStream::connect(addr)?, &root, &session));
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
fn two_channels_preserve_unaligned_neighbors_and_truncate_padding() -> Result<()> {
    let root = Scratch::create()?;
    let archive = root.0.join("存档 🌈.tar");
    let session = Session::default();
    let (mut ct, mut data, worker) = phone_with_session(&root.0, session.clone())?;
    let page = 4096;
    let cuts = [
        0,
        81,
        page + 731,
        page + 997,
        4 * page + 207,
        5 * page,
        7 * page,
        8 * page + 17,
        8 * page + 18,
        10 * page + 311,
        12 * page + 739,
    ];
    let size = cuts[cuts.len() - 1];
    // Each page has a distinct pattern so shifting, zeroing or duplicating
    // a boundary sector cannot accidentally yield a matching byte sequence.
    let mut payload: Vec<u8> = (0..size)
        .map(|i| (i * 37 + i / page * 13 + 1) as u8)
        .collect();
    let mut completed = 0;
    for ordered in [true, false] {
        begin(&mut ct)?;
        // Start with the unaligned tail. Block 3 crosses four pages and must
        // retain earlier bytes in both boundary pages. Block 2 then fills
        // the hole between two previously written parts of the same page.
        for index in [9, 8, 7, 6, 5, 4, 0, 1, 3, 2] {
            let start = cuts[index];
            let part = &payload[start..cuts[index + 1]];
            block(
                &mut data[index % 2],
                start as u64,
                part,
                crc32fast::hash(part),
            )?;
            completed += part.len() as u64;
            if ordered {
                // Socket send order alone does not constrain disk completion
                // across different channels. The second round races freely.
                let deadline = Instant::now() + Duration::from_secs(3);
                while session.0.bytes.load(Ordering::Relaxed) < completed {
                    ensure!(Instant::now() < deadline, "stalled writing frame {index}");
                    thread::sleep(Duration::from_millis(1));
                }
            }
        }
        assert!(commit(&mut ct, &mut data, size as u64)?);
        assert_eq!(fs::metadata(&archive)?.len(), size as u64);
        let actual = fs::read(&archive)?;
        for (i, (got, want)) in actual.chunks(page).zip(payload.chunks(page)).enumerate() {
            assert!(got == want, "corrupted sector {i}, ordered={ordered}");
        }
        assert_eq!(session.0.bytes.load(Ordering::Relaxed), completed);
        payload.iter_mut().for_each(|byte| *byte ^= 0xa5);
    }
    ct.write_all(&6u16.to_be_bytes())?;
    assert!(ct.flag()?);
    worker.join().unwrap()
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
