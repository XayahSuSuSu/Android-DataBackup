use super::*;
use std::{env, net::TcpListener, thread, time::Instant};

#[test]
fn adb_defaults_to_discovery_and_only_mode_preserves_the_selected_serial() -> Result<()> {
    use crate::AdbMode::{Auto, Burst, Only};
    assert_eq!(crate::adb_mode("adb")?, (Auto, None));
    assert_eq!(crate::adb_mode("adb:ABC123")?, (Auto, Some("ABC123")));
    assert_eq!(crate::adb_mode("adb-only")?, (Only, None));
    assert_eq!(crate::adb_mode("adb-burst:phone")?, (Burst, Some("phone")));
    assert!(crate::adb_mode("adb-burst:").is_err());
    assert!(crate::burst_status(|_| Ok("shell_v2,delayed_ack\n".into())).contains("已支持"));
    assert!(crate::burst_status(|_| Ok("no_delayed_ack".into())).contains("普通 ADB"));
    assert_eq!(
        crate::adb_mode("adb-only:192.0.2.8:5555")?,
        (Only, Some("192.0.2.8:5555"))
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
fn adb_then_ncm_rediscovers_delayed_address_on_the_same_session() -> Result<()> {
    let session = Session::default();
    let peer: SocketAddr = "127.0.0.1:34567".parse()?;
    let direct: SocketAddr = "192.0.2.8:5740".parse()?;
    let adb = vec![("USB_ADB_1".to_string(), peer.ip())];
    let only_adb = || -> Result<String> { panic!("pure ADB should not wait for discovery") };
    assert!(discover_lans(&session, &adb, 5740, only_adb)?.is_empty());
    let mut offers = vec![("ncm0".into(), direct.ip()), ("ncm0_2".into(), direct.ip())];
    offers.extend(adb.clone());
    let mut attempts = 0;
    let found = discover_lans(&session, &offers, 5740, || {
        attempts += 1;
        match attempts {
            1 => bail!("USB re-enumerating"),
            2 => Ok("3: ncm0 inet 192.0.2.9/24 scope global ncm0".into()),
            _ => Ok("3: ncm0 inet 192.0.2.8/24 scope global ncm0".into()),
        }
    })?;
    assert_eq!(attempts, 3);
    assert_eq!(found, vec![("ncm0".to_string(), direct)]);
    let approved = vec![(Some(found[0].0.clone()), found[0].1)];
    let plan = plan_endpoints(&offers, peer, true, &approved, true);
    assert_eq!(&plan[..2], &[Some(direct), Some(direct)]);
    assert!(discover_lans(&session, &adb, 5740, only_adb)?.is_empty());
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

    // An ADB control socket by itself must not override disabled ADB fallback.
    let ncm_only = vec![("ncm0".into(), tether.ip()), ("ncm0_2".into(), tether.ip())];
    assert_eq!(endpoints(&ncm_only, usb, true, None, true), [None, None]);
    assert_eq!(
        endpoints(&ncm_only, usb, true, None, false),
        [Some(usb), Some(usb)]
    );
}

#[test]
fn no_implicit_adb_fallback_for_unmatched_direct_channels() -> Result<()> {
    let listener = TcpListener::bind(("127.0.0.1", 0))?;
    let addr = listener.local_addr()?;
    let worker = thread::spawn(move || -> Result<()> {
        let session = Session::default();
        session.0.adb.store(true, Ordering::Relaxed);
        let mut control = TcpStream::connect(addr)?;
        match handshake(&mut control, &session) {
            Err(e) => ensure!(e.to_string().contains("ADB"), "{e}"),
            Ok(_) => bail!("unexpected implicit ADB payload connection"),
        }
        Ok(())
    });
    let mut ct = listener.accept()?.0;
    ct.set_read_timeout(Some(Duration::from_secs(4)))?;
    assert_eq!(&ct.field::<4>()?, b"HFXC");
    assert_eq!(ct.int()?, 401);
    let mut hello = vec![1, 0, 0, 0, 2];
    for name in ["ncm0#HFX-SKIP1", "ncm0_2"] {
        utf(&mut hello, name)?;
        hello.extend([4, 192, 0, 2, 7, 0]);
    }
    ct.write_all(&hello)?;
    assert!(!ct.flag()?);
    assert_eq!(ct.utf()?, SKIP_MARKER);
    ct.write_all(&[1])?;
    assert!(!ct.flag()?);
    assert_eq!(ct.utf()?, "ncm0_2");
    worker.join().unwrap()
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
    assert_eq!(ct.int()?, if can_skip { HFX2 } else { 0 });
    assert_eq!(ct.utf()?, if can_skip { ROOT_CAPABILITIES } else { "/" });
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
    let session = Session::default();
    let adb_only = env::var_os("HFX_TEST_ADB").is_some();
    session.0.adb.store(adb_only, Ordering::Relaxed);
    run(ct, &root, &session)?;
    if adb_only {
        let [adb, direct] = session.0.routes.samples();
        assert!(adb.bytes > 0, "test did not transfer ADB data");
        assert_eq!(direct.bytes, 0, "ADB worker changed route after repair");
    }
    Ok(())
}

/// Opt-in peer for a synthetic phone stream. Never reuse a user backup root,
/// enable ADB discovery, or change routing to reach either endpoint.
#[test]
#[ignore = "requires an explicitly configured phone sending zero-filled payload.bin"]
fn device_peer() -> Result<()> {
    fn endpoint(key: &str) -> Result<SocketAddr> {
        let addr = env::var(key)?.parse::<std::net::SocketAddrV4>()?;
        ensure!(addr.ip().is_private() && addr.port() != 0, "invalid {key}");
        Ok(SocketAddr::V4(addr))
    }

    let usb = endpoint("HFX_DEVICE_USB")?;
    let session = Session::default();
    if env::var_os("HFX_DEVICE_WIFI").is_some() {
        let wifi = endpoint("HFX_DEVICE_WIFI")?;
        ensure!(
            wifi.ip() != usb.ip(),
            "USB and Wi-Fi must use different IPs"
        );
        session.0.secondary.set(wifi).unwrap();
    }
    let mib = env::var("HFX_DEVICE_MIB")?.parse::<u64>()?;
    let expected = mib.checked_mul(BLOCK as u64).context("invalid size")?;
    ensure!(expected != 0, "HFX_DEVICE_MIB must be positive");
    let root = Scratch::create()?;
    let deadline = Instant::now() + Duration::from_secs(8);
    let ct = loop {
        let remaining = deadline.saturating_duration_since(Instant::now());
        ensure!(!remaining.is_zero(), "device connection timed out");
        match TcpStream::connect_timeout(&usb, remaining.min(Duration::from_millis(800))) {
            Ok(ct) => break ct,
            Err(_) if Instant::now() < deadline => thread::sleep(Duration::from_millis(50)),
            Err(err) => return Err(err.into()),
        }
    };
    let result = run(ct, &root.0, &session);
    for entry in session.0.log.lock().unwrap().iter() {
        println!("{entry}");
    }
    result?;
    let mut archive = fs::File::open(root.0.join("payload.bin"))?;
    ensure!(
        archive.metadata()?.len() == expected,
        "incorrect payload length"
    );
    let mut buf = vec![0; BLOCK];
    let zeros = vec![0; BLOCK];
    for index in 0..mib {
        archive.read_exact(&mut buf)?;
        ensure!(buf == zeros, "nonzero payload in MiB {index}");
    }
    println!("verified payload.bin: {mib} MiB of zeros");
    Ok(())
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
    phone_with_capability(root, session, false)
}

fn phone_with_capability(
    root: &Path,
    session: Session,
    hfx2: bool,
) -> Result<(TcpStream, Vec<TcpStream>, thread::JoinHandle<Result<()>>)> {
    let listener = TcpListener::bind(("127.0.0.1", 0))?;
    phone_on(&listener, root, session, hfx2)
}

fn phone_on(
    listener: &TcpListener,
    root: &Path,
    session: Session,
    hfx2: bool,
) -> Result<(TcpStream, Vec<TcpStream>, thread::JoinHandle<Result<()>>)> {
    let addr = listener.local_addr()?;
    let root = root.to_path_buf();
    let worker = thread::spawn(move || run(TcpStream::connect(addr)?, &root, &session));
    let mut ct = listener.accept()?.0;
    ct.set_read_timeout(Some(Duration::from_secs(10)))?;
    ct.set_nodelay(true)?;
    assert_eq!(&ct.field::<4>()?, b"HFXC");
    assert_eq!(ct.int()?, 401);
    let mut hello = vec![1, 0, 0, 0, 2];
    for name in [if hfx2 { "USB_1#HFX-SKIP1" } else { "USB_1" }, "USB_2"] {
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
    assert_eq!(ct.int()?, if hfx2 { HFX2 } else { 0 });
    assert_eq!(ct.utf()?, if hfx2 { ROOT_CAPABILITIES } else { "/" });
    Ok((ct, data, worker))
}

fn open_window(ct: &mut TcpStream, id: &str, from: u64) -> Result<Option<u64>> {
    open_window_op(ct, 26, id, from)
}

fn open_window_op(ct: &mut TcpStream, op: u16, id: &str, from: u64) -> Result<Option<u64>> {
    let mut header = op.to_be_bytes().to_vec();
    utf(&mut header, "/payload.bin")?;
    header.extend(42u64.to_be_bytes());
    header.push(1);
    utf(&mut header, id)?;
    header.extend(from.to_be_bytes());
    ct.write_all(&header)?;
    if !ct.flag()? {
        assert!(!ct.utf()?.is_empty());
        return Ok(None);
    }
    Ok(Some(ct.long()?))
}

#[test]
fn flex_repair_wakes_old_reader_and_aborts_a_blocked_replacement() -> Result<()> {
    exercise_repair(RepairFault::StalledOldLane)
}

#[test]
fn flex_abort_wakes_replacement_after_peer_closed_old_lane() -> Result<()> {
    exercise_repair(RepairFault::ClosedOldLane)
}

#[test]
fn flex_control_disconnect_preserves_prefix_without_waiting_for_sample() -> Result<()> {
    exercise_repair(RepairFault::ControlDisconnect)
}

enum RepairFault {
    StalledOldLane,
    ClosedOldLane,
    ControlDisconnect,
}

fn exercise_repair(fault: RepairFault) -> Result<()> {
    let root = Scratch::create()?;
    let listener = TcpListener::bind(("127.0.0.1", 0))?;
    let session = Session::default();
    let (mut meta, _base, worker) = phone_on(&listener, &root.0, session.clone(), true)?;
    let mut open = vec![0, 29, 0, 1];
    open.extend([42; 16]);
    meta.write_all(&open)?;
    assert!(meta.flag()?);
    let accept = |tag: u8| -> Result<TcpStream> {
        let mut wire = listener.accept()?.0;
        wire.set_read_timeout(Some(Duration::from_secs(2)))?;
        assert_eq!(wire.field::<16>()?, [42; 16]);
        assert_eq!(wire.field::<1>()?, [tag]);
        Ok(wire)
    };
    let mut control = accept(0)?;
    let mut old = accept(1)?;
    let mut sibling = accept(2)?;
    let id = "86954621-b199-4755-81c4-550a99e38248";
    assert_eq!(open_window_op(&mut control, 27, id, u64::MAX)?, Some(0));

    // Hold a read pending on the old socket. The peer may never send a FIN.
    old.write_all(&[0])?;
    if matches!(fault, RepairFault::ClosedOldLane) {
        old.shutdown(std::net::Shutdown::Write)?;
    }
    thread::sleep(Duration::from_millis(80));
    let mut repair = vec![0, 30, 0, 0];
    repair.extend([73; 16]);
    meta.write_all(&repair)?;
    assert!(meta.flag()?);
    let mut replacement = listener.accept()?.0;
    assert_eq!(replacement.field::<16>()?, [73; 16]);
    let payload = vec![73; BLOCK];
    block(&mut replacement, 0, &payload, crc32fast::hash(&payload))?;
    assert_eq!(
        control
            .field::<1>()
            .context("old reader did not yield to repair")?,
        [2]
    );
    assert_eq!(control.long()?, BLOCK as u64);

    // A failed sibling or lost control must release the worker even with
    // a blocked read on the replacement. Keep both data peers open.
    replacement.write_all(&[0])?;
    thread::sleep(Duration::from_millis(80));
    if matches!(fault, RepairFault::ControlDisconnect) {
        control.shutdown(std::net::Shutdown::Write)?;
    } else {
        sibling.write_all(&99u16.to_be_bytes())?;
        assert!(!control.flag()?);
        assert!(!control.utf()?.is_empty());
    }
    let deadline = Instant::now() + Duration::from_secs(2);
    while !session.0.transfers[1].sockets.lock().unwrap().is_empty() {
        ensure!(
            Instant::now() < deadline,
            "blocked replacement prevented worker exit"
        );
        thread::sleep(Duration::from_millis(10));
    }
    meta.set_read_timeout(Some(Duration::from_secs(2)))?;
    if matches!(fault, RepairFault::ControlDisconnect) {
        assert!(session.has_resume());
        meta.write_all(&open)?;
        assert!(meta.flag()?);
        let mut control = accept(0)?;
        let mut data = [accept(1)?, accept(2)?];
        assert_eq!(open_window_op(&mut control, 27, id, 0)?, Some(BLOCK as u64));
        for socket in &mut data {
            socket.write_all(&3u16.to_be_bytes())?;
        }
        assert!(control.flag()?);
        assert_eq!(control.long()?, BLOCK as u64);
        control.write_all(&[1])?;
        control.write_all(&(BLOCK as u64).to_be_bytes())?;
        assert!(control.flag()?);
        assert_eq!(fs::read(root.0.join("payload.bin"))?, payload);
    } else {
        assert!(!root.0.join("payload.bin").exists());
    }
    meta.write_all(&6u16.to_be_bytes())?;
    assert!(meta
        .flag()
        .context("replacement read blocked archive shutdown")?);
    worker.join().unwrap()?;
    assert!(!session.has_resume());
    Ok(())
}

#[test]
fn acknowledged_stream_resumes_at_disk_prefix_and_ignores_late_duplicates() -> Result<()> {
    let root = Scratch::create()?;
    let session = Session::default();
    let id = "86954621-b199-4755-81c4-550a99e38248";
    let dst = root.0.join("payload.bin");
    fs::write(&dst, b"previous")?;
    let first = vec![7; BLOCK];
    let crc = crc32fast::hash(&first);
    let (mut ct, mut data, worker) = phone_with_capability(&root.0, session.clone(), true)?;
    assert_eq!(open_window(&mut ct, id, u64::MAX)?, Some(0));
    block(&mut data[0], 0, &first, crc)?;
    // Neither the next frame nor EOF may be needed to receive this ACK.
    assert_eq!(ct.field::<1>()?, [2]);
    assert_eq!(ct.long()?, BLOCK as u64);
    data[1].shutdown(std::net::Shutdown::Write)?;
    assert!(ct.field::<1>().is_err());
    assert!(worker.join().unwrap().is_err());
    session.shutdown();
    assert_eq!(fs::read(&dst)?, b"previous");
    let (mut ct, mut data, worker) = phone_with_capability(&root.0, session.clone(), true)?;
    let wrong_id = "86954621-b199-4755-81c4-550a99e38249";
    assert_eq!(open_window(&mut ct, wrong_id, 0)?, None);
    assert_eq!(open_window(&mut ct, id, 2 * BLOCK as u64)?, None);
    // Sender did not retain the last ACK. The receiver can still advance it.
    assert_eq!(open_window(&mut ct, id, 0)?, Some(BLOCK as u64));
    block(&mut data[1], 0, &first, crc)?;
    let tail = b"last 9 bytes";
    for wire in &mut data {
        block(wire, BLOCK as u64, tail, crc32fast::hash(tail))?;
        wire.write_all(&3u16.to_be_bytes())?;
    }
    let size = (BLOCK + tail.len()) as u64;
    assert_eq!(ct.field::<1>()?, [1]);
    assert_eq!(ct.long()?, size);
    assert_eq!(fs::read(&dst)?, b"previous");
    ct.write_all(&[1])?;
    ct.write_all(&size.to_be_bytes())?;
    assert!(ct.flag()?);
    let archive = fs::read(&dst)?;
    assert!(archive[..BLOCK] == first);
    assert_eq!(&archive[BLOCK..], tail);
    assert_eq!(session.0.bytes.load(Ordering::Relaxed), size);
    assert!(!session.has_resume());
    ct.write_all(&6u16.to_be_bytes())?;
    assert!(ct.flag()?);
    worker.join().unwrap()
}

#[test]
fn acknowledged_stream_rejects_conflicting_retries_and_crc_errors() -> Result<()> {
    let root = Scratch::create()?;
    let dst = root.0.join("payload.bin");
    fs::write(&dst, b"previous")?;
    for bad_crc in [false, true] {
        let session = Session::default();
        let (mut ct, mut data, worker) = phone_with_capability(&root.0, session.clone(), true)?;
        let id = "86954621-b199-4755-81c4-550a99e38248";
        assert_eq!(open_window(&mut ct, id, u64::MAX)?, Some(0));
        if !bad_crc {
            block(&mut data[0], 0, b"aaa", crc32fast::hash(b"aaa"))?;
        }
        let crc = if bad_crc { 0 } else { crc32fast::hash(b"bbb") };
        block(&mut data[0], 0, b"bbb", crc)?;
        assert_eq!(ct.field::<1>()?, [0]);
        assert!(ct.utf()?.contains(if bad_crc { "CRC32" } else { "冲突" }));
        assert!(worker.join().unwrap().is_err());
        assert!(!session.has_resume());
        assert_eq!(fs::read(&dst)?, b"previous");
        assert_eq!(fs::read_dir(&root.0)?.count(), 1);
    }
    Ok(())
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

#[test]
fn multi_interface_discovery_maps_all_verified_direct_streams() {
    assert_eq!(base_iface_name("wlan0"), "wlan0");
    assert_eq!(base_iface_name("wlan0_4"), "wlan0");
    assert_eq!(base_iface_name("rndis0_2"), "rndis0");
    assert_eq!(base_iface_name("USB_ADB"), "USB_ADB");
    assert_eq!(base_iface_name("USB_ADB_3"), "USB_ADB_3");
    assert!(!is_usb_tether("USB_ADB"));
    assert!(!is_usb_tether("USB_ADB_3"));
    assert!(is_usb_tether("usb0"));
    assert!(is_usb_tether("ncm0_8"));

    let active = "1: lo    inet 127.0.0.1/8 scope host lo\n\
        9: rndis0    inet 192.0.2.7/24 scope global rndis0\n\
        18: wlan0@if2   inet 192.0.2.8/24 brd 192.0.2.255 scope global wlan0\n";
    let usb: SocketAddr = "127.0.0.1:49786".parse().unwrap();
    let rndis: SocketAddr = "192.0.2.7:5740".parse().unwrap();
    let wifi: SocketAddr = "192.0.2.8:5740".parse().unwrap();
    let offered = vec![
        ("rndis0".into(), rndis.ip()),
        ("rndis0_2".into(), rndis.ip()),
        ("USB_ADB_1".into(), usb.ip()),
        ("USB_ADB_2".into(), usb.ip()),
        ("wlan0".into(), wifi.ip()),
        ("wlan0_2".into(), wifi.ip()),
    ];
    let lans = verified_lans(active, &offered, 5740);
    assert_eq!(lans, vec![("wlan0".into(), wifi), ("rndis0".into(), rndis)]);
    let secondaries: Vec<_> = lans.into_iter().map(|(n, a)| (Some(n), a)).collect();
    assert_eq!(
        plan_endpoints(&offered, usb, true, &secondaries, true),
        vec![
            Some(rndis),
            Some(rndis),
            Some(usb),
            Some(usb),
            Some(wifi),
            Some(wifi)
        ]
    );
}

#[test]
fn interrupted_frame_wakes_other_channels_and_preserves_existing_archive() -> Result<()> {
    let root = Scratch::create()?;
    let archive = root.0.join("存档 🌈.tar");
    fs::write(&archive, b"previous")?;
    let (mut ct, mut data, worker) = phone(&root.0)?;
    begin(&mut ct)?;
    // Channel 0 is blocked in recv waiting for another header when channel 1
    // disconnects in the middle of a full-sized block.
    let mut partial = 2u16.to_be_bytes().to_vec();
    partial.extend(0u64.to_be_bytes());
    partial.extend((BLOCK as u32).to_be_bytes());
    partial.extend(0u32.to_be_bytes());
    partial.extend([42; 1024]);
    data[1].write_all(&partial)?;
    data[1].shutdown(std::net::Shutdown::Write)?;
    assert!(!ct.flag()?);
    assert!(!ct.utf()?.is_empty());
    assert!(worker.join().unwrap().is_err());
    assert_eq!(fs::read(&archive)?, b"previous");
    assert_eq!(fs::read_dir(&root.0)?.count(), 1);
    Ok(())
}

#[test]
fn continuous_reorders_short_frames_across_full_blocks_and_pack_abort() -> Result<()> {
    let root = Scratch::create()?;
    let archive = root.0.join("存档 🌈.tar");
    fs::write(&archive, b"previous")?;
    let (mut ct, mut data, worker) = phone(&root.0)?;
    let mut pieces = vec![31; 65];
    pieces.extend([BLOCK, 91, BLOCK, BLOCK, BLOCK, BLOCK, 4095]);
    let expected: Vec<u8> = (0..pieces.iter().sum::<usize>())
        .map(|i| (i * 37 + i / 4096 * 13) as u8)
        .collect();
    for pack_ok in [false, true] {
        begin(&mut ct)?;
        let mut pos = pieces[0];
        for &len in &pieces[1..] {
            let bytes = &expected[pos..pos + len];
            block(&mut data[0], pos as u64, bytes, crc32fast::hash(bytes))?;
            pos += len;
        }
        let first = &expected[..pieces[0]];
        block(&mut data[1], 0, first, crc32fast::hash(first))?;
        if pack_ok {
            assert!(commit(&mut ct, &mut data, expected.len() as u64)?);
            assert!(fs::read(&archive)? == expected);
        } else {
            for stream in &mut data {
                stream.write_all(&3u16.to_be_bytes())?;
            }
            assert!(ct.flag()?);
            let mut ack = vec![0];
            ack.extend((expected.len() as u64).to_be_bytes());
            utf(&mut ack, "pack failed")?;
            ct.write_all(&ack)?;
            assert!(ct.flag()?);
            assert_eq!(fs::read(&archive)?, b"previous");
        }
    }
    ct.write_all(&6u16.to_be_bytes())?;
    assert!(ct.flag()?);
    worker.join().unwrap()?;
    assert_eq!(fs::read_dir(&root.0)?.count(), 1);
    Ok(())
}

#[test]
fn usb_tether_connection_skips_redundant_adb_channels() -> Result<()> {
    let root = Scratch::create()?;
    let listener = TcpListener::bind(("127.0.0.1", 0))?;
    let tether = TcpListener::bind(("127.0.0.1", 0))?;
    let addr = listener.local_addr()?;
    let tether_addr = tether.local_addr()?;
    let folder = root.0.clone();
    let session = Session::default();
    session.0.adb.store(true, Ordering::Relaxed);
    let _ = session.0.secondary.set(tether_addr);
    let s = session.clone();
    let worker = thread::spawn(move || run(TcpStream::connect(addr)?, &folder, &s));
    let mut ct = listener.accept()?.0;
    ct.set_read_timeout(Some(Duration::from_secs(4)))?;
    ct.set_nodelay(true)?;
    assert_eq!(&ct.field::<4>()?, b"HFXC");
    assert_eq!(ct.int()?, 401);
    let mut hello = vec![1, 0, 0, 0, 3];
    utf(&mut hello, &format!("rndis0{SKIP_MARKER}"))?;
    hello.extend([4, 127, 0, 0, 1, 0]);
    utf(&mut hello, "USB_ADB_1")?;
    hello.extend([4, 127, 0, 0, 1, 0]);
    utf(&mut hello, "USB_ADB_2")?;
    hello.extend([4, 127, 0, 0, 1, 0]);
    ct.write_all(&hello)?;

    assert!(ct.flag()?);
    assert_eq!(ct.utf()?, "rndis0");
    let mut data = vec![tether.accept()?.0];
    ct.write_all(&[1])?;

    for _ in 0..2 {
        assert!(!ct.flag()?);
        assert_eq!(ct.utf()?, SKIP_MARKER);
        ct.write_all(&[1])?;
    }
    ct.write_all(&128u32.to_be_bytes())?;
    assert!(ct.flag()?);
    ct.write_all(&[1])?;
    assert_eq!(ct.int()?, HFX2);
    assert_eq!(ct.utf()?, ROOT_CAPABILITIES);
    begin(&mut ct)?;
    block(&mut data[0], 0, b"tether", crc32fast::hash(b"tether"))?;
    assert!(commit(&mut ct, &mut data, 6)?);
    assert_eq!(fs::read(root.0.join("存档 🌈.tar"))?, b"tether");
    ct.write_all(&6u16.to_be_bytes())?;
    assert!(ct.flag()?);
    worker.join().unwrap()
}

#[test]
fn continuous_reorder_handles_lagging_slow_channel_with_exact_output() -> Result<()> {
    let root = Scratch::create()?;
    let (mut ct, mut data, worker) = phone(&root.0)?;
    let total_blocks = 12usize;
    let mut expected = Vec::with_capacity(total_blocks * BLOCK);
    for idx in 0..total_blocks {
        let mut blk = vec![(idx as u8).wrapping_mul(37).wrapping_add(11); BLOCK];
        blk[0] = idx as u8;
        blk[BLOCK - 1] = (idx as u8) ^ 0x5A;
        expected.extend_from_slice(&blk);
    }

    begin(&mut ct)?;
    // Channel 0 sends blocks 1..11 ahead of block 0; channel 1 sends block 0 last.
    for idx in 1..total_blocks {
        let start = idx * BLOCK;
        let slice = &expected[start..start + BLOCK];
        block(&mut data[0], start as u64, slice, crc32fast::hash(slice))?;
    }
    thread::sleep(Duration::from_millis(30));
    let first = &expected[0..BLOCK];
    block(&mut data[1], 0, first, crc32fast::hash(first))?;

    assert!(commit(&mut ct, &mut data, expected.len() as u64)?);
    let actual = fs::read(root.0.join("存档 🌈.tar"))?;
    assert_eq!(actual.len(), expected.len());
    assert!(actual == expected, "reordered stream content mismatch");
    ct.write_all(&6u16.to_be_bytes())?;
    assert!(ct.flag()?);
    worker.join().unwrap()
}

#[test]
fn usb_tether_connect_retries_until_interface_ready_and_respects_stop() -> Result<()> {
    let probe = TcpListener::bind(("127.0.0.1", 0))?;
    let addr = probe.local_addr()?;
    drop(probe);

    let session = Session::default();
    let bind_thread = thread::spawn(move || -> Result<TcpStream> {
        thread::sleep(Duration::from_millis(300));
        let listener = TcpListener::bind(addr)?;
        let (stream, _) = listener.accept()?;
        Ok(stream)
    });
    let client = connect_usb_tether(addr, &session, Duration::from_secs(3))?;
    let _server = bind_thread.join().unwrap()?;
    drop(client);

    let stopped = Session::default();
    stopped.stop();
    let ready = TcpListener::bind(("127.0.0.1", 0))?;
    assert_eq!(
        connect_usb_tether(ready.local_addr()?, &stopped, Duration::from_secs(5))
            .unwrap_err()
            .kind(),
        std::io::ErrorKind::Interrupted
    );
    let dead_probe = TcpListener::bind(("127.0.0.1", 0))?;
    let dead_addr = dead_probe.local_addr()?;
    drop(dead_probe);
    let started = Instant::now();
    assert!(connect_usb_tether(dead_addr, &stopped, Duration::from_secs(5)).is_err());
    assert!(started.elapsed() < Duration::from_secs(2));
    Ok(())
}
