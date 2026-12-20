use std::error::Error;
use std::fs;
use std::path::Path;
use std::sync::{Arc, Mutex};
use std::time::{SystemTime, UNIX_EPOCH};

use rustic::RusticProgressCallback;

fn identity_paths(paths: &[String]) -> Vec<rustic::SourceMapping> {
    paths
        .iter()
        .map(|path| rustic::SourceMapping {
            source_path: path.clone(),
            snapshot_path: path.clone(),
        })
        .collect()
}

#[cfg(unix)]
#[test]
fn restores_mapped_directory_roots_with_original_permissions() -> Result<(), Box<dyn Error>> {
    use std::os::unix::fs::{MetadataExt, PermissionsExt};

    let root = temp_path("mapped-directories")?;
    let parent = root.join("parent");
    let empty = parent.join("empty");
    let private = parent.join("private");
    fs::create_dir_all(&empty)?;
    fs::create_dir_all(&private)?;
    fs::write(private.join("payload"), "private data")?;
    fs::set_permissions(&empty, fs::Permissions::from_mode(0o750))?;
    fs::set_permissions(&private, fs::Permissions::from_mode(0o700))?;
    let repo = root.join("repo");
    let repo = repo.to_str().unwrap();
    rustic::init_repository(repo, "password")?;
    let mappings = [(&parent, "data"), (&empty, "empty"), (&private, "settings")].map(
        |(source, destination)| rustic::SourceMapping {
            source_path: source.to_str().unwrap().into(),
            snapshot_path: destination.into(),
        },
    );
    let snapshot = rustic::create_snapshot(repo, "password", &mappings, &[])?;
    let restore = root.join("restore");
    rustic::restore_snapshot(repo, "password", &snapshot, restore.to_str().unwrap())?;
    for (source, destination) in [(&empty, "empty"), (&private, "settings")] {
        let original = fs::metadata(source)?;
        let restored = fs::metadata(restore.join(destination))?;
        assert!(restored.is_dir());
        assert_eq!(restored.mode() & 0o7777, original.mode() & 0o7777);
        assert_eq!(restored.uid(), original.uid());
        assert_eq!(restored.gid(), original.gid());
    }
    assert_eq!(
        fs::read_to_string(restore.join("settings/payload"))?,
        "private data"
    );
    assert!(!restore.join("data/empty").exists());
    assert!(!restore.join("data/private").exists());
    rustic::check_repository(repo, "password")?;
    fs::remove_dir_all(root)?;
    Ok(())
}

fn mapped_paths(paths: &[String], source: &str, destination: &str) -> Vec<rustic::SourceMapping> {
    let mut mappings = identity_paths(paths);
    mappings.push(rustic::SourceMapping {
        source_path: source.into(),
        snapshot_path: destination.into(),
    });
    mappings
}

fn temp_path(name: &str) -> Result<std::path::PathBuf, Box<dyn Error>> {
    Ok(std::env::temp_dir().join(format!(
        "rustic-{name}-{}",
        SystemTime::now().duration_since(UNIX_EPOCH)?.as_nanos()
    )))
}

#[test]
fn restores_only_selected_snapshot_path() -> Result<(), Box<dyn Error>> {
    let root = temp_path("selected-path")?;
    let source = root.join("source");
    fs::create_dir_all(source.join("app/empty"))?;
    fs::write(source.join("app/settings"), "app data")?;
    fs::write(source.join("base.apk"), "apk bytes")?;
    fs::write(source.join("unselected"), "other app")?;
    let repository = root.join("repo");
    let repo = repository.to_str().unwrap();
    rustic::init_repository(repo, "password")?;
    let snapshot = rustic::create_snapshot(
        repo,
        "password",
        &[rustic::SourceMapping {
            source_path: source.to_str().unwrap().into(),
            snapshot_path: "data".into(),
        }],
        &[],
    )?;

    let restore = root.join("restored-app");
    rustic::restore_snapshot(
        repo,
        "password",
        &format!("{snapshot}:data/app"),
        restore.to_str().unwrap(),
    )?;
    assert_eq!(fs::read_to_string(restore.join("settings"))?, "app data");
    assert!(restore.join("empty").is_dir());
    assert_eq!(fs::read_dir(&restore)?.count(), 2);
    assert!(!restore.join("app").exists());
    assert!(!restore.join("unselected").exists());

    // Directory preflight rejects files, while generic restoration accepts them with options.
    assert!(
        rustic::read_snapshot_directory_uid(repo, "password", &format!("{snapshot}:data/base.apk"))
            .is_err()
    );
    let numeric_file = root.join("numeric.apk");
    rustic::restore_snapshot_with_options(
        repo,
        "password",
        &format!("{snapshot}:data/base.apk"),
        numeric_file.to_str().unwrap(),
        &rustic_core::RestoreOptions::default()
            .numeric_id(true)
            .verify_existing(true),
    )?;
    assert_eq!(fs::read_to_string(numeric_file)?, "apk bytes");
    assert_eq!(fs::read_to_string(restore.join("settings"))?, "app data");
    fs::write(restore.join("settings"), "bad data")?;
    #[cfg(unix)]
    let inode = {
        use std::os::unix::fs::MetadataExt;
        assert_eq!(
            rustic::read_snapshot_directory_uid(repo, "password", &format!("{snapshot}:data/app"))?,
            fs::metadata(source.join("app"))?.uid() as i32,
        );
        fs::metadata(&restore)?.ino()
    };
    rustic::restore_snapshot_with_options(
        repo,
        "password",
        &format!("{snapshot}:data/app"),
        restore.to_str().unwrap(),
        &rustic_core::RestoreOptions::default()
            .numeric_id(true)
            .verify_existing(true),
    )?;
    assert_eq!(fs::read_to_string(restore.join("settings"))?, "app data");
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        assert_eq!(fs::metadata(&restore)?.ino(), inode);
    }

    let apk = root.join("staging/renamed.apk");
    rustic::restore_snapshot(
        repo,
        "password",
        &format!("{snapshot}:data/base.apk"),
        apk.to_str().unwrap(),
    )?;
    assert_eq!(fs::read_to_string(&apk)?, "apk bytes");
    assert_eq!(fs::read_dir(apk.parent().unwrap())?.count(), 1);

    let missing = root.join("missing");
    for (password, path) in [("password", "data/missing"), ("wrong", "data/app")] {
        assert!(
            rustic::restore_snapshot(
                repo,
                password,
                &format!("{snapshot}:{path}"),
                missing.to_str().unwrap()
            )
            .is_err()
        );
        assert!(!missing.exists());
    }
    fs::remove_dir_all(root)?;
    Ok(())
}

#[test]
fn detects_and_validates_repository() -> Result<(), Box<dyn Error>> {
    let root = temp_path("detect-repository")?;
    let repository = root.join("repo");
    let repository_path = repository.to_str().unwrap();
    let password = "password";

    assert!(!rustic::repository_exists(repository_path)?);
    fs::create_dir_all(&repository)?;
    fs::write(repository.join("unrelated"), b"data")?;
    assert!(!rustic::repository_exists(repository_path)?);

    fs::remove_dir_all(&repository)?;
    rustic::init_repository(repository_path, password)?;
    assert!(rustic::repository_exists(repository_path)?);
    rustic::validate_repository(repository_path, password)?;
    assert!(rustic::validate_repository(repository_path, "incorrect").is_err());

    fs::remove_dir_all(root)?;
    Ok(())
}

#[test]
fn create_restore_and_check_snapshot_lifecycle() -> Result<(), Box<dyn Error>> {
    run_snapshot_lifecycle(
        "snapshot-lifecycle",
        "note.txt",
        b"Hello from rustic",
        |repository, password, source_paths, tags| {
            rustic::create_snapshot(
                repository.to_str().unwrap(),
                password,
                &mapped_paths(&[], &source_paths[0], "/source"),
                tags,
            )
        },
    )
}

#[derive(Debug)]
struct RecordingProgress {
    events: Arc<Mutex<Vec<(u64, u64, f32)>>>,
}

impl RusticProgressCallback for RecordingProgress {
    fn on_progress(&self, bytes_done: u64, speed: u64, progress: f32) {
        println!("progress: bytes_done={bytes_done}, speed={speed}, progress={progress}");
        self.events
            .lock()
            .unwrap()
            .push((bytes_done, speed, progress));
    }
}

#[test]
fn create_restore_and_check_snapshot_lifecycle_with_progress() -> Result<(), Box<dyn Error>> {
    let content = vec![b'x'; 1024 * 1024];
    let events = Arc::new(Mutex::new(Vec::new()));

    run_snapshot_lifecycle(
        "snapshot-lifecycle-progress",
        "payload.bin",
        &content,
        |repository, password, source_paths, tags| {
            rustic::create_snapshot_with_progress(
                repository.to_str().unwrap(),
                password,
                &mapped_paths(&[], &source_paths[0], "/source"),
                tags,
                RecordingProgress {
                    events: events.clone(),
                },
            )
        },
    )?;

    let events = events.lock().unwrap();
    assert!(!events.is_empty());
    assert!(
        events
            .iter()
            .all(|(bytes_done, _speed, progress)| *bytes_done > 0
                && *progress >= 0.0
                && *progress <= 1.0)
    );
    assert!(events.windows(2).all(|window| window[0].0 <= window[1].0));
    println!("progress events: {}", events.len());

    Ok(())
}

#[test]
fn create_and_restore_snapshot_with_multiple_direct_sources() -> Result<(), Box<dyn Error>> {
    let root = temp_path("multi-source-snapshot")?;
    let repository = root.join("repo");
    let app = root.join("app");
    let files = root.join("files");
    let staging = root.join("staging");
    let restore = root.join("restore");
    let password = "password";

    fs::create_dir_all(&app)?;
    fs::create_dir_all(&files)?;
    fs::create_dir_all(&staging)?;
    fs::write(app.join("app-data.txt"), b"app")?;
    fs::write(files.join("user-file.txt"), b"file")?;
    fs::write(staging.join("manifest.json"), b"manifest")?;

    rustic::init_repository(repository.to_str().unwrap(), password)?;
    let source_paths = [app, files, staging].map(|path| path.to_string_lossy().into_owned());
    let snapshot_id = rustic::create_snapshot(
        repository.to_str().unwrap(),
        password,
        &identity_paths(&source_paths),
        &["databackup".to_string()],
    )?;

    assert_eq!(snapshot_id.len(), 64);
    assert!(snapshot_id.bytes().all(|byte| byte.is_ascii_hexdigit()));
    rustic::restore_snapshot(
        repository.to_str().unwrap(),
        password,
        &snapshot_id,
        restore.to_str().unwrap(),
    )?;
    rustic::check_repository(repository.to_str().unwrap(), password)?;
    assert_eq!(fs::read(find_file(&restore, "app-data.txt")?)?, b"app");
    assert_eq!(fs::read(find_file(&restore, "user-file.txt")?)?, b"file");
    assert_eq!(
        fs::read(find_file(&restore, "manifest.json")?)?,
        b"manifest"
    );

    fs::remove_dir_all(root)?;
    Ok(())
}

#[test]
fn lists_all_snapshots_with_complete_metadata() -> Result<(), Box<dyn Error>> {
    let root = temp_path("list-config-snapshots")?;
    let repository = root.join("repo");
    let source = root.join("source");
    let password = "password";
    let first_tag = "databackup:config:first";
    let second_tag = "databackup:config:second";

    fs::create_dir_all(&source)?;
    fs::write(source.join("data.txt"), b"first")?;
    rustic::init_repository(repository.to_str().unwrap(), password)?;
    assert_eq!(
        rustic::list_snapshots(repository.to_str().unwrap(), password)?,
        "[]"
    );
    assert!(rustic::list_snapshots(repository.to_str().unwrap(), "incorrect-password").is_err());
    let source_paths = [source.to_string_lossy().into_owned()];
    let first_snapshot = rustic::create_snapshot(
        repository.to_str().unwrap(),
        password,
        &mapped_paths(&[], &source_paths[0], "/source"),
        &["databackup".to_string(), first_tag.to_string()],
    )?;

    fs::write(source.join("data.txt"), b"second")?;
    let second_snapshot = rustic::create_snapshot(
        repository.to_str().unwrap(),
        password,
        &mapped_paths(&[], &source_paths[0], "/source"),
        &["databackup".to_string(), second_tag.to_string()],
    )?;

    let listed_snapshots = rustic::list_snapshots(repository.to_str().unwrap(), password)?;
    let snapshots: serde_json::Value = serde_json::from_str(&listed_snapshots)?;
    let snapshots = snapshots.as_array().unwrap();
    assert_eq!(snapshots.len(), 2);
    let listed_ids = snapshots
        .iter()
        .map(|snapshot| snapshot["id"].as_str().unwrap())
        .collect::<Vec<_>>();
    assert!(listed_ids.contains(&first_snapshot.as_str()));
    assert!(listed_ids.contains(&second_snapshot.as_str()));
    assert!(snapshots[0]["created_at"].is_i64() || snapshots[0]["created_at"].is_u64());
    assert!(
        snapshots[0]["created_at"].as_i64().unwrap()
            >= snapshots[1]["created_at"].as_i64().unwrap()
    );
    assert!(snapshots[0]["time"].is_string());
    assert!(snapshots[0]["paths"].is_array());
    assert!(snapshots[0]["tags"].is_array());
    assert!(snapshots[0]["summary"].is_object());

    fs::remove_dir_all(root)?;
    Ok(())
}

fn run_snapshot_lifecycle(
    temp_name: &str,
    file_name: &str,
    content: &[u8],
    create_snapshot: impl FnOnce(&Path, &str, &[String], &[String]) -> Result<String, Box<dyn Error>>,
) -> Result<(), Box<dyn Error>> {
    let root = temp_path(temp_name)?;
    let repository = root.join("repo");
    let source = root.join("source");
    let restore = root.join("restore");
    let password = "password";
    let source_paths = [source.to_string_lossy().into_owned()];
    let tags = ["instrumented".to_string()];

    fs::create_dir_all(source.join("nested"))?;
    fs::write(source.join("nested").join(file_name), content)?;

    rustic::init_repository(repository.to_str().unwrap(), password)?;
    let snapshot_id = create_snapshot(&repository, password, &source_paths, &tags)?;

    assert_eq!(snapshot_id.len(), 64);
    assert!(snapshot_id.bytes().all(|byte| byte.is_ascii_hexdigit()));

    rustic::restore_snapshot(
        repository.to_str().unwrap(),
        password,
        &snapshot_id,
        restore.to_str().unwrap(),
    )?;
    rustic::check_repository(repository.to_str().unwrap(), password)?;

    let restored = find_file(&restore, file_name)?;
    assert_eq!(fs::read(restored)?, content);

    fs::remove_dir_all(root)?;
    Ok(())
}

fn find_file(root: &Path, name: &str) -> Result<std::path::PathBuf, Box<dyn Error>> {
    for entry in fs::read_dir(root)? {
        let path = entry?.path();
        if path.is_dir() {
            if let Ok(found) = find_file(&path, name) {
                return Ok(found);
            }
        } else if path.file_name().is_some_and(|file_name| file_name == name) {
            return Ok(path);
        }
    }

    Err(format!("missing restored file {name}").into())
}

#[test]
fn reads_metadata_from_snapshot_without_restoring_live_files() -> Result<(), Box<dyn Error>> {
    let root = temp_path("read-snapshot-metadata")?;
    let repository = root.join("repo");
    let source = root.join("source");
    fs::create_dir_all(&source)?;
    let metadata = source.join("manifest.json");
    fs::write(&metadata, r#"{"schemaVersion":1}"#)?;
    rustic::init_repository(repository.to_str().unwrap(), "password")?;
    let snapshot = rustic::create_snapshot(
        repository.to_str().unwrap(),
        "password",
        &identity_paths(&[source.to_string_lossy().into_owned()]),
        &[],
    )?;
    fs::write(&metadata, "changed on device")?;
    let paths = vec![metadata.to_string_lossy().into_owned()];
    let files: serde_json::Value = serde_json::from_str(&rustic::read_snapshot_text_files(
        repository.to_str().unwrap(),
        "password",
        &snapshot,
        &paths,
    )?)?;
    assert_eq!(files[&paths[0]], r#"{"schemaVersion":1}"#);
    assert_eq!(fs::read_to_string(&metadata)?, "changed on device");
    let latest_files: serde_json::Value = serde_json::from_str(&rustic::read_snapshot_text_files(
        repository.to_str().unwrap(),
        "password",
        "latest",
        &paths,
    )?)?;
    assert_eq!(latest_files, files);
    assert!(
        rustic::read_snapshot_text_files(
            repository.to_str().unwrap(),
            "password",
            &snapshot,
            &[source.join("missing.json").to_string_lossy().into_owned()],
        )
        .is_err()
    );
    fs::remove_dir_all(root)?;
    Ok(())
}

#[test]
fn deletes_only_selected_snapshot_and_preserves_shared_data() -> Result<(), Box<dyn Error>> {
    let root = temp_path("delete-selected-snapshot")?;
    let repository = root.join("repo");
    let source = root.join("source");
    let restore = root.join("restore");
    let password = "password";
    fs::create_dir_all(&source)?;
    fs::write(source.join("shared.txt"), b"shared data")?;
    let repository_path = repository.to_str().unwrap();
    rustic::init_repository(repository_path, password)?;
    let paths = [source.to_string_lossy().into_owned()];
    rustic::create_snapshot(
        repository_path,
        password,
        &identity_paths(&paths),
        &["first".into()],
    )?;
    rustic::create_snapshot(
        repository_path,
        password,
        &identity_paths(&paths),
        &["second".into()],
    )?;
    let snapshots: serde_json::Value =
        serde_json::from_str(&rustic::list_snapshots(repository_path, password)?)?;
    let selected = snapshots[0]["id"].as_str().unwrap();
    let remaining = snapshots[1]["id"].as_str().unwrap();
    for invalid in ["", &"z".repeat(64), &"0".repeat(64)] {
        assert!(rustic::delete_snapshot(repository_path, password, invalid).is_err());
    }
    assert!(rustic::delete_snapshot(repository_path, "wrong-password", selected).is_err());
    let unchanged: serde_json::Value =
        serde_json::from_str(&rustic::list_snapshots(repository_path, password)?)?;
    assert_eq!(unchanged.as_array().unwrap().len(), 2);
    let after_delete: serde_json::Value = serde_json::from_str(&rustic::delete_snapshot(
        repository_path,
        password,
        selected,
    )?)?;
    assert_eq!(after_delete.as_array().unwrap().len(), 1);
    assert_eq!(after_delete[0], snapshots[1]);
    assert!(rustic::delete_snapshot(repository_path, password, selected).is_err());
    let listed: serde_json::Value =
        serde_json::from_str(&rustic::list_snapshots(repository_path, password)?)?;
    assert_eq!(listed, after_delete);
    assert_eq!(listed.as_array().unwrap().len(), 1);
    assert_eq!(listed[0]["id"].as_str().unwrap(), remaining);
    rustic::restore_snapshot(
        repository_path,
        password,
        remaining,
        restore.to_str().unwrap(),
    )?;
    let restored_file = restore
        .join(source.strip_prefix(Path::new("/"))?)
        .join("shared.txt");
    assert_eq!(fs::read(restored_file)?, b"shared data");
    rustic::check_repository(repository_path, password)?;
    assert_eq!(
        rustic::delete_snapshot(repository_path, password, remaining)?,
        "[]"
    );
    assert_eq!(rustic::list_snapshots(repository_path, password)?, "[]");
    fs::remove_dir_all(root)?;
    Ok(())
}

#[test]
fn metadata_uses_fixed_paths_across_runs_and_is_excluded_from_app_data()
-> Result<(), Box<dyn Error>> {
    let root = temp_path("fixed-metadata")?;
    let repository = root.join("repo");
    let app = root.join("app-data");
    let files = root.join("user-files");
    fs::create_dir_all(&app)?;
    fs::create_dir_all(&files)?;
    fs::write(app.join("payload.txt"), "app payload")?;
    fs::write(files.join("manifest.json"), "unrelated user file")?;
    let repo = repository.to_str().unwrap();
    rustic::init_repository(repo, "password")?;
    let sources = [
        app.to_string_lossy().into_owned(),
        files.to_string_lossy().into_owned(),
    ];
    let mut snapshots = Vec::new();
    for run in ["123", "456"] {
        let staging = app.join("cache/rustic/config").join(run);
        fs::create_dir_all(staging.join("contacts"))?;
        fs::write(staging.join("manifest.json"), run)?;
        fs::write(
            staging.join("contacts/contacts.json"),
            format!("contacts-{run}"),
        )?;
        let id = rustic::create_snapshot(
            repo,
            "password",
            &mapped_paths(&sources, staging.to_str().unwrap(), ".databackup"),
            &[],
        )?;
        fs::remove_dir_all(&staging)?;
        snapshots.push((id, run));
    }
    for (snapshot, run) in snapshots {
        let paths = vec![
            ".databackup/manifest.json".into(),
            ".databackup/contacts/contacts.json".into(),
        ];
        let contents: serde_json::Value = serde_json::from_str(&rustic::read_snapshot_text_files(
            repo, "password", &snapshot, &paths,
        )?)?;
        assert_eq!(contents[&paths[0]], run);
        assert_eq!(contents[&paths[1]], format!("contacts-{run}"));
        let restore = root.join(format!("restore-{run}"));
        rustic::restore_snapshot(repo, "password", &snapshot, restore.to_str().unwrap())?;
        assert_eq!(
            fs::read_to_string(restore.join(".databackup/manifest.json"))?,
            run
        );
        assert_eq!(
            fs::read_to_string(restore.join(app.strip_prefix("/")?).join("payload.txt"))?,
            "app payload"
        );
        assert_eq!(
            fs::read_to_string(restore.join(files.strip_prefix("/")?).join("manifest.json"))?,
            "unrelated user file"
        );
        assert!(
            !restore
                .join(app.strip_prefix("/")?)
                .join(format!("cache/rustic/config/{run}"))
                .exists()
        );
    }
    rustic::check_repository(repo, "password")?;
    fs::remove_dir_all(root)?;
    Ok(())
}

#[test]
fn metadata_only_snapshot_supports_progress_and_validates_mapping() -> Result<(), Box<dyn Error>> {
    let root = temp_path("metadata-only")?;
    let repository = root.join("repo");
    let staging = root.join("staging");
    fs::create_dir_all(&staging)?;
    fs::write(staging.join("manifest.json"), "metadata")?;
    let repo = repository.to_str().unwrap();
    rustic::init_repository(repo, "password")?;
    let events = Arc::new(Mutex::new(Vec::new()));
    let snapshot = rustic::create_snapshot_with_progress(
        repo,
        "password",
        &mapped_paths(&[], staging.to_str().unwrap(), ".databackup"),
        &[],
        RecordingProgress {
            events: events.clone(),
        },
    )?;
    let contents: serde_json::Value = serde_json::from_str(&rustic::read_snapshot_text_files(
        repo,
        "password",
        &snapshot,
        &[".databackup/manifest.json".into()],
    )?)?;
    assert_eq!(contents[".databackup/manifest.json"], "metadata");
    assert!(!events.lock().unwrap().is_empty());
    for destination in ["", "../metadata", "a/../../metadata"] {
        assert!(
            rustic::create_snapshot(
                repo,
                "password",
                &mapped_paths(&[], staging.to_str().unwrap(), destination),
                &[],
            )
            .is_err()
        );
    }
    rustic::check_repository(repo, "password")?;
    fs::remove_dir_all(root)?;
    Ok(())
}

#[derive(Debug, Default)]
struct RecordingLifecycle {
    events: Mutex<Vec<String>>,
    fail_on: Option<String>,
}

impl RecordingLifecycle {
    fn new() -> Arc<Self> {
        Arc::new(Self::default())
    }

    fn failing_on(path: String) -> Arc<Self> {
        Arc::new(Self {
            events: Mutex::new(Vec::new()),
            fail_on: Some(path),
        })
    }

    fn events(&self) -> Vec<String> {
        self.events.lock().unwrap().clone()
    }
}

impl rustic::SourceLifecycleCallback for RecordingLifecycle {
    fn on_enter(&self, source_path: &str) -> Result<bool, String> {
        self.events
            .lock()
            .unwrap()
            .push(format!("enter:{source_path}"));
        if self.fail_on.as_deref() == Some(source_path) {
            return Err(format!("enter failed for {source_path}"));
        }
        Ok(true)
    }

    fn on_read_error(&self, source_path: &str) -> Result<(), String> {
        Err(format!("unexpected read error for {source_path}"))
    }

    fn on_leave(&self, source_path: &str) -> std::result::Result<(), String> {
        self.events
            .lock()
            .unwrap()
            .push(format!("leave:{source_path}"));
        Ok(())
    }

    fn validate_before_commit(&self) -> Result<(), String> {
        self.events.lock().unwrap().push("validate".into());
        Ok(())
    }
}

#[test]
fn snapshot_with_lifecycle_guards_each_root_and_restores_all_data() -> Result<(), Box<dyn Error>> {
    let root = temp_path("lifecycle-snapshot")?;
    let repository = root.join("repo");
    let first = root.join("app_one");
    let unguarded = root.join("shared");
    let second = root.join("app_two");
    let restore = root.join("restore");
    fs::create_dir_all(&first)?;
    fs::create_dir_all(&unguarded)?;
    fs::create_dir_all(&second)?;
    fs::write(first.join("db.wal"), vec![b'a'; 128 * 1024])?;
    fs::write(unguarded.join("note.txt"), "shared")?;
    fs::write(second.join("prefs.xml"), "prefs")?;

    let repo = repository.to_str().unwrap();
    rustic::init_repository(repo, "password")?;
    let first_str = first.to_string_lossy().into_owned();
    let second_str = second.to_string_lossy().into_owned();
    let mappings = [
        rustic::SourceMapping {
            source_path: first_str.clone(),
            snapshot_path: "1-app-one".into(),
        },
        rustic::SourceMapping {
            source_path: unguarded.to_string_lossy().into_owned(),
            snapshot_path: "2-shared".into(),
        },
        rustic::SourceMapping {
            source_path: second_str.clone(),
            snapshot_path: "3-app-two".into(),
        },
    ];
    let lifecycle = RecordingLifecycle::new();
    let progress_events = Arc::new(Mutex::new(Vec::new()));
    let snapshot = rustic::create_snapshot_with_progress_and_lifecycle(
        repo,
        "password",
        &mappings,
        &["phase4".into()],
        RecordingProgress {
            events: progress_events.clone(),
        },
        &[first_str.clone(), second_str.clone()],
        lifecycle.clone(),
    )?;

    let events = lifecycle.events();
    assert_eq!(events.len(), 5);
    assert_eq!(events.last().map(String::as_str), Some("validate"));
    assert!(events.contains(&format!("enter:{first_str}")));
    assert!(events.contains(&format!("leave:{first_str}")));
    assert!(events.contains(&format!("enter:{second_str}")));
    assert!(events.contains(&format!("leave:{second_str}")));
    let enter_first = events
        .iter()
        .position(|e| e == &format!("enter:{first_str}"))
        .unwrap();
    let leave_first = events
        .iter()
        .position(|e| e == &format!("leave:{first_str}"))
        .unwrap();
    let enter_second = events
        .iter()
        .position(|e| e == &format!("enter:{second_str}"))
        .unwrap();
    let leave_second = events
        .iter()
        .position(|e| e == &format!("leave:{second_str}"))
        .unwrap();
    assert!(enter_first < leave_first);
    assert!(enter_second < leave_second);
    assert!(enter_first < enter_second);
    assert!(!progress_events.lock().unwrap().is_empty());

    rustic::restore_snapshot(repo, "password", &snapshot, restore.to_str().unwrap())?;
    assert_eq!(
        fs::read(restore.join("1-app-one/db.wal"))?,
        vec![b'a'; 128 * 1024]
    );
    assert_eq!(
        fs::read_to_string(restore.join("2-shared/note.txt"))?,
        "shared"
    );
    assert_eq!(
        fs::read_to_string(restore.join("3-app-two/prefs.xml"))?,
        "prefs"
    );
    rustic::check_repository(repo, "password")?;
    fs::remove_dir_all(root)?;
    Ok(())
}

#[test]
fn snapshot_lifecycle_enter_error_prevents_publication_and_cleans_up() -> Result<(), Box<dyn Error>>
{
    let root = temp_path("lifecycle-error")?;
    let repository = root.join("repo");
    let first = root.join("app_one");
    let second = root.join("app_two");
    fs::create_dir_all(&first)?;
    fs::create_dir_all(&second)?;
    fs::write(first.join("db"), "one")?;
    fs::write(second.join("db"), "two")?;

    let repo = repository.to_str().unwrap();
    rustic::init_repository(repo, "password")?;
    let first_str = first.to_string_lossy().into_owned();
    let second_str = second.to_string_lossy().into_owned();
    let mappings = [
        rustic::SourceMapping {
            source_path: first_str.clone(),
            snapshot_path: "1-app-one".into(),
        },
        rustic::SourceMapping {
            source_path: second_str.clone(),
            snapshot_path: "2-app-two".into(),
        },
    ];
    let lifecycle = RecordingLifecycle::failing_on(second_str.clone());
    let err = rustic::create_snapshot_with_lifecycle(
        repo,
        "password",
        &mappings,
        &[],
        &[first_str.clone(), second_str.clone()],
        lifecycle.clone(),
    )
    .expect_err("expected on_enter error to abort snapshot creation");
    assert!(err.to_string().contains(&second_str));

    let events = lifecycle.events();
    assert_eq!(
        events
            .iter()
            .filter(|e| *e == &format!("enter:{first_str}"))
            .count(),
        1
    );
    assert_eq!(
        events
            .iter()
            .filter(|e| *e == &format!("leave:{first_str}"))
            .count(),
        1
    );
    assert_eq!(
        events
            .iter()
            .filter(|e| *e == &format!("enter:{second_str}"))
            .count(),
        1
    );
    assert_eq!(
        events
            .iter()
            .filter(|e| *e == &format!("leave:{second_str}"))
            .count(),
        0
    );

    let snapshots: serde_json::Value =
        serde_json::from_str(&rustic::list_snapshots(repo, "password")?)?;
    assert_eq!(snapshots.as_array().unwrap().len(), 0);
    fs::remove_dir_all(root)?;
    Ok(())
}
