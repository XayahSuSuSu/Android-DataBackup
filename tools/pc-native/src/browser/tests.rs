use super::*;
use std::env;

#[test]
fn incompatible_peer_gets_no_role_or_file_data() -> Result<()> {
    for version in [b"DBF1", b"HFXC"] {
        let listener = std::net::TcpListener::bind(("127.0.0.1", 0))?;
        let address = listener.local_addr()?;
        let server = thread::spawn(move || -> io::Result<usize> {
            let (mut peer, _) = listener.accept()?;
            peer.set_read_timeout(Some(Duration::from_secs(3)))?;
            peer.write_all(version)?;
            peer.read(&mut [0])
        });
        let s = Session::default();
        let err = open_role(greeting(address, &s)?, 1).unwrap_err();
        assert!(err.to_string().contains(if version == b"DBF1" {
            "版本过旧"
        } else {
            "端口"
        }));
        s.shutdown();
        assert_eq!(server.join().unwrap()?, 0);
    }
    Ok(())
}

#[test]
fn rejects_invalid_requests_and_lengths() {
    let root = env::temp_dir().canonicalize().unwrap();
    for path in [
        "/",
        "../",
        "foo//bar",
        "a:b",
        "\\windows",
        "a.hfxtmp",
        "a.dbfpart",
    ] {
        assert!(reply(1, path, &root).is_err());
    }
    assert!(read_list(&mut &u32::MAX.to_be_bytes()[..]).is_err());
    assert!(string(&mut &65537u32.to_be_bytes()[..]).is_err());
    assert!(string(&mut &[0, 0, 0, 1, 255][..]).is_err());
}

#[test]
fn partial_and_duplicate_downloads_never_replace_user_files() -> Result<()> {
    let root = env::temp_dir().join(format!("DataBackup-dbf-{}", std::process::id()));
    fs::create_dir(&root)?;
    let path = root.join("测试.txt");
    let s = Session::default();
    assert!(download(&mut &b"ab"[..], &path, 4, 0, &s).is_err());
    assert_eq!(root.read_dir()?.count(), 0);
    fs::write(&path, "old")?;
    assert!(download(&mut &b"new"[..], &path, 3, 0, &s).is_err());
    assert_eq!(fs::read(&path)?, b"old");
    assert_eq!(root.read_dir()?.count(), 1);
    fs::remove_file(path)?;
    fs::remove_dir(root)?;
    Ok(())
}

#[test]
#[ignore = "requires the Android project's RustBrowserInteropTest peer"]
fn interop() -> Result<()> {
    let root = PathBuf::from(env::var_os("DBF_ROOT").context("DBF_ROOT")?).canonicalize()?;
    let port = env::var("DBF_PORT")?.parse::<u16>()?;
    let worker = crate::Worker::start(crate::Settings {
        address: "127.0.0.1".into(),
        port,
        root: root.clone(),
        browsing: true,
    });
    let next = || worker.events.recv_timeout(Duration::from_secs(25));
    assert!(matches!(next()?, Event::RootReady(p) if p == root));
    assert!(
        matches!(next()?,Event::List(_,list) if list.iter().any(|e| e.name=="手机 📁" && e.directory))
    );
    worker.commands.send(Request::List("手机 📁".into()))?;
    assert!(matches!(next()?,Event::List(_,list) if list.len()==2));
    for name in ["空.txt", "文件.bin"] {
        let dest = root.join(name);
        worker
            .commands
            .send(Request::Get(format!("手机 📁/{name}"), dest.clone()))?;
        assert!(matches!(next()?,Event::Saved(p) if p==dest));
        let bytes = fs::read(&dest)?;
        if name == "空.txt" {
            assert!(bytes.is_empty());
        } else {
            assert_eq!(bytes.len(), 8 * 1024 * 1024 + 123);
            assert!(bytes
                .iter()
                .enumerate()
                .all(|(i, b)| *b == (i * 7 + 3) as u8));
        }
    }
    fs::write(root.join("pc.done"), [])?;
    assert!(matches!(next()?, Event::Ended(_)));
    Ok(())
}
