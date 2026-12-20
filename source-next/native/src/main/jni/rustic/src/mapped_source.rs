use std::cmp::Reverse;
use std::collections::{BTreeMap, BinaryHeap, HashMap, HashSet};
use std::io::{self, ErrorKind, Read};
use std::path::{Component, Path, PathBuf};
use std::sync::{Arc, Mutex};

use rustic_core::repofile::Node;
use rustic_core::{
    LocalSource, LocalSourceSaveOptions, ReadSource, ReadSourceEntry, ReadSourceOpen, RusticResult,
};

use crate::Result;

/// Receives lifecycle notifications strictly around a guarded source root's read window.
///
/// Implementations must be safe to call across worker threads because `on_leave` runs when
/// the last open reader for a root is dropped.
pub trait SourceLifecycleCallback: Send + Sync + 'static + std::fmt::Debug {
    /// Called immediately before a guarded source root's metadata or contents are read.
    /// False skips this source and vetoes the attempt. An error aborts iteration immediately.
    fn on_enter(&self, source_path: &str) -> std::result::Result<bool, String>;

    /// Report the original mapping root, never an individual private file name.
    fn on_read_error(&self, source_path: &str) -> std::result::Result<(), String>;

    /// Called once after both directory traversal and all open readers for the root finish.
    fn on_leave(&self, source_path: &str) -> std::result::Result<(), String>;

    /// Final veto after all readers finish, before publishing the snapshot.
    fn validate_before_commit(&self) -> std::result::Result<(), String>;
}

/// A physical source and its destination relative to the snapshot root (a leading slash is allowed).
#[derive(Clone, Debug)]
pub struct SourceMapping {
    pub source_path: String,
    pub snapshot_path: String,
}

#[derive(Debug)]
struct RootLease {
    abort_error: SharedSourceErrors,
    source_path: String,
    lifecycle: Arc<dyn SourceLifecycleCallback>,
}

impl Drop for RootLease {
    fn drop(&mut self) {
        if let Err(message) = self.lifecycle.on_leave(&self.source_path) {
            record_abort_error(&self.abort_error, message);
        }
    }
}

#[derive(Debug, Default)]
struct SourceErrors {
    fatal: Option<String>,
    failed_roots: HashSet<String>,
}

type SharedSourceErrors = Arc<Mutex<SourceErrors>>;

// Only explicitly tracked application roots are recoverable. Repository, metadata
// and standalone file failures must never be reclassified as application failures.
fn record_read_error(errors: &SharedSourceErrors, lease: Option<&RootLease>, message: &str) {
    if let Some(lease) = lease {
        errors
            .lock()
            .unwrap()
            .failed_roots
            .insert(lease.source_path.clone());
    } else {
        record_abort_error(errors, message.to_owned());
    }
}

pub(crate) struct GuardedOpen {
    inner: <LocalSource as ReadSource>::Open,
    abort_error: SharedSourceErrors,
    size: u64,
    lease: Option<Arc<RootLease>>,
}

pub(crate) struct GuardedReader {
    inner: <<LocalSource as ReadSource>::Open as ReadSourceOpen>::Reader,
    abort_error: SharedSourceErrors,
    remaining: u64,
    // Keep the root lease alive until the file reader is dropped.
    lease: Option<Arc<RootLease>>,
}

impl Read for GuardedReader {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        match self.inner.read(buf) {
            Ok(0) if !buf.is_empty() && self.remaining > 0 => {
                record_read_error(
                    &self.abort_error,
                    self.lease.as_deref(),
                    "Unexpected end of Rustic source file",
                );
                Err(io::Error::from(ErrorKind::UnexpectedEof))
            }
            Ok(count) => {
                self.remaining = self.remaining.checked_sub(count as u64).ok_or_else(|| {
                    record_read_error(
                        &self.abort_error,
                        self.lease.as_deref(),
                        "Rustic source file grew beyond its recorded size",
                    );
                    io::Error::from(ErrorKind::InvalidData)
                })?;
                Ok(count)
            }
            Err(error) => {
                if error.kind() != ErrorKind::Interrupted {
                    record_read_error(
                        &self.abort_error,
                        self.lease.as_deref(),
                        "Cannot read Rustic source file",
                    );
                }
                Err(error)
            }
        }
    }
}

impl ReadSourceOpen for GuardedOpen {
    type Reader = GuardedReader;

    fn open(self) -> RusticResult<Self::Reader> {
        let inner = self.inner.open().inspect_err(|_| {
            record_read_error(
                &self.abort_error,
                self.lease.as_deref(),
                "Cannot open Rustic source file",
            );
        })?;
        Ok(GuardedReader {
            inner,
            abort_error: self.abort_error,
            remaining: self.size,
            lease: self.lease,
        })
    }
}

struct MappedRoot {
    source: PathBuf,
    original_source: String,
    destination: PathBuf,
    identity: RootIdentity,
    excluded: Arc<HashSet<PathBuf>>,
    is_guarded: bool,
}

#[derive(PartialEq, Eq)]
struct RootIdentity {
    file_type: std::fs::FileType,
    #[cfg(unix)]
    device: u64,
    #[cfg(unix)]
    inode: u64,
}

impl RootIdentity {
    fn read(path: &Path) -> io::Result<Self> {
        #[cfg(unix)]
        use std::os::unix::fs::MetadataExt;
        let metadata = path.symlink_metadata()?;
        Ok(Self {
            file_type: metadata.file_type(),
            #[cfg(unix)]
            device: metadata.dev(),
            #[cfg(unix)]
            inode: metadata.ino(),
        })
    }
}

type Entry = RusticResult<ReadSourceEntry<GuardedOpen>>;
type Entries = Box<dyn Iterator<Item = Entry> + Send>;

#[derive(PartialEq, Eq, PartialOrd, Ord)]
enum RootRank {
    Open,
    Unopened,
}

struct OpenRoot {
    stream: Entries,
    pending: Entry,
}

type RootState = Option<Box<OpenRoot>>;

fn entry_path(entry: &Entry) -> PathBuf {
    entry
        .as_ref()
        .map(|entry| entry.path.clone())
        .unwrap_or_default()
}

struct CandidateMapping {
    source: PathBuf,
    destination: PathBuf,
    original_source: String,
    is_guarded: bool,
}

/// Applies source-specific mappings without copying content or changing where files are opened.
pub(crate) struct MappedSource {
    roots: Arc<Vec<MappedRoot>>,
    lifecycle: Option<Arc<dyn SourceLifecycleCallback>>,
    abort_error: SharedSourceErrors,
}

impl MappedSource {
    #[cfg(test)]
    pub fn new(mappings: &[SourceMapping]) -> Result<Self> {
        Self::new_with_lifecycle(mappings, &[], None)
    }

    pub fn new_with_lifecycle(
        mappings: &[SourceMapping],
        guarded_paths: &[String],
        lifecycle: Option<Arc<dyn SourceLifecycleCallback>>,
    ) -> Result<Self> {
        if mappings.is_empty() {
            return Err("At least one source mapping is required".into());
        }
        if !guarded_paths.is_empty() && lifecycle.is_none() {
            return Err("Guarded sources require a lifecycle callback".into());
        }
        let guarded_set: HashSet<&str> = guarded_paths.iter().map(String::as_str).collect();
        let mut paths = BTreeMap::<PathBuf, CandidateMapping>::new();
        let mut errors = SourceErrors::default();
        for mapping in mappings {
            let source = match Path::new(&mapping.source_path).canonicalize() {
                Ok(path) => path,
                Err(_) if guarded_set.contains(mapping.source_path.as_str()) => {
                    errors.failed_roots.insert(mapping.source_path.clone());
                    continue;
                }
                Err(error) => return Err(error.into()),
            };
            let path = Path::new(&mapping.snapshot_path);
            if mapping.snapshot_path.is_empty()
                || path.components().any(|part| {
                    matches!(
                        part,
                        Component::ParentDir | Component::CurDir | Component::Prefix(_)
                    )
                })
            {
                return Err(
                    "Snapshot paths must not be empty or contain traversal components".into(),
                );
            }
            let destination = path
                .components()
                .fold(PathBuf::from("/"), |mut path, component| {
                    if let Component::Normal(name) = component {
                        path.push(name);
                    }
                    path
                });
            if destination == Path::new("/") && !source.is_dir() {
                return Err("A file cannot be mapped to the snapshot root".into());
            }
            let is_guarded = guarded_set.contains(mapping.source_path.as_str());
            if let Some(existing) = paths.get_mut(&source) {
                if existing.destination != destination {
                    return Err("A physical source has conflicting snapshot mappings".into());
                }
                if is_guarded {
                    if existing.is_guarded && existing.original_source != mapping.source_path {
                        return Err(
                            "Distinct guarded source paths resolve to the same physical source"
                                .into(),
                        );
                    }
                    existing.is_guarded = true;
                    existing.original_source = mapping.source_path.clone();
                }
                continue;
            }
            paths.insert(
                source.clone(),
                CandidateMapping {
                    source,
                    destination,
                    original_source: mapping.source_path.clone(),
                    is_guarded,
                },
            );
        }
        // Path ordering puts each subtree immediately after its parent.
        let mut retained: Vec<CandidateMapping> = Vec::new();
        let mut exclusions: Vec<HashSet<PathBuf>> = Vec::new();
        let mut ancestors: Vec<usize> = Vec::new();
        for item in paths.into_values() {
            while ancestors
                .last()
                .is_some_and(|&i| !item.source.starts_with(&retained[i].source))
            {
                ancestors.pop();
            }
            let parent = ancestors.last().map(|&i| &retained[i]);
            if !item.is_guarded
                && parent.is_some_and(|root| {
                    root.destination
                        .join(item.source.strip_prefix(&root.source).unwrap())
                        == item.destination
                })
            {
                continue;
            }
            // The walker prunes at the first excluded root, including all its descendants.
            if let Some(&i) = ancestors.last() {
                exclusions[i].insert(item.source.clone());
            }
            ancestors.push(retained.len());
            exclusions.push(HashSet::new());
            retained.push(item);
        }
        let retained_guarded: HashSet<&str> = retained
            .iter()
            .filter(|root| root.is_guarded)
            .map(|root| root.original_source.as_str())
            .collect();
        for guarded in &guarded_set {
            if !retained_guarded.contains(guarded) && !errors.failed_roots.contains(*guarded) {
                return Err(
                    format!("Guarded source path is not in source mappings: {guarded}").into(),
                );
            }
        }
        let mut destinations = HashMap::new();
        for (index, root) in retained.iter().enumerate() {
            if destinations
                .insert(root.destination.as_path(), index)
                .is_some()
            {
                return Err("Source mappings overlap at a snapshot destination".into());
            }
        }
        for nested in &retained {
            for ancestor in nested.destination.ancestors().skip(1) {
                let Some(&index) = destinations.get(ancestor) else {
                    continue;
                };
                let root = &retained[index];
                if !root.source.symlink_metadata()?.is_dir() {
                    return Err("Source mappings overlap at a snapshot destination".into());
                }
                let relative = nested.destination.strip_prefix(ancestor)?;
                let target = root.source.join(relative);
                let mut physical = root.source.clone();
                for component in relative.components() {
                    physical.push(component);
                    // An excluded subtree contributes no nodes to this destination.
                    if exclusions[index].contains(&physical) {
                        break;
                    }
                    match physical.symlink_metadata() {
                        Ok(metadata) if !metadata.is_dir() || physical == target => {
                            return Err("Source mappings overlap at a snapshot destination".into());
                        }
                        Ok(_) => {}
                        Err(error) if error.kind() == ErrorKind::NotFound => break,
                        Err(error) => return Err(error.into()),
                    }
                }
            }
        }
        let mut roots = Vec::new();
        for (item, excluded) in retained.into_iter().zip(exclusions) {
            let identity = match RootIdentity::read(&item.source) {
                Ok(identity) => identity,
                Err(_) if item.is_guarded => {
                    errors.failed_roots.insert(item.original_source);
                    continue;
                }
                Err(error) => return Err(error.into()),
            };
            roots.push(MappedRoot {
                source: item.source,
                original_source: item.original_source,
                destination: item.destination,
                identity,
                excluded: Arc::new(excluded),
                is_guarded: item.is_guarded,
            });
        }
        Ok(Self {
            roots: Arc::new(roots),
            lifecycle,
            abort_error: Arc::new(Mutex::new(errors)),
        })
    }

    pub fn snapshot_paths(&self) -> Vec<PathBuf> {
        let mut paths: Vec<_> = self
            .roots
            .iter()
            .map(|root| root.destination.clone())
            .collect();
        paths.sort();
        paths
    }

    pub fn validate_before_commit(&self) -> RusticResult<()> {
        let errors = self.abort_error.lock().unwrap();
        if errors.fatal.is_some() {
            return Err(rustic_core::RusticError::new(
                rustic_core::ErrorKind::InputOutput,
                "Rustic source failed",
            ));
        }
        let failed_roots = errors.failed_roots.clone();
        drop(errors);
        if let Some(callback) = &self.lifecycle {
            let validation = failed_roots
                .iter()
                .try_for_each(|path| callback.on_read_error(path))
                .and_then(|()| callback.validate_before_commit());
            if let Err(message) = validation {
                record_abort_error(&self.abort_error, message);
                return Err(rustic_core::RusticError::new(
                    rustic_core::ErrorKind::InputOutput,
                    "Rustic source verification aborted",
                ));
            }
        }
        // A callback cannot accidentally authorize a snapshot with missing files.
        if !failed_roots.is_empty() {
            return Err(rustic_core::RusticError::new(
                rustic_core::ErrorKind::InputOutput,
                "Incomplete application sources",
            ));
        }
        Ok(())
    }

    pub fn take_abort_error(&self) -> Option<String> {
        self.abort_error.lock().unwrap().fatal.take()
    }
}

fn record_abort_error(abort_error: &SharedSourceErrors, message: String) {
    let mut errors = abort_error.lock().unwrap();
    if errors.fatal.is_none() {
        errors.fatal = Some(message);
    }
}

fn walk_error(error: ignore::Error) -> Box<rustic_core::RusticError> {
    rustic_core::RusticError::with_source(
        rustic_core::ErrorKind::InputOutput,
        "Cannot enumerate Rustic source",
        error,
    )
}

impl MappedRoot {
    // Use the same exclusions for progress and archiving, before descending into a child.
    fn walk(&self, sorted: bool) -> ignore::Walk {
        let mut builder = ignore::WalkBuilder::new(&self.source);
        builder.standard_filters(false).follow_links(false);
        if sorted {
            builder.sort_by_file_path(Path::cmp);
        }
        if !self.excluded.is_empty() {
            let excluded = self.excluded.clone();
            builder.filter_entry(move |entry| !excluded.contains(entry.path()));
        }
        builder.build()
    }

    fn validate_identity(&self) -> io::Result<()> {
        // The guard fingerprints the original path, while the walker uses its resolved path.
        if Path::new(&self.original_source).canonicalize()? != self.source
            || RootIdentity::read(&self.source)? != self.identity
        {
            return Err(io::Error::other("Rustic source changed before traversal"));
        }
        Ok(())
    }

    fn open_stream(
        &self,
        lease: Option<Arc<RootLease>>,
        abort_error: SharedSourceErrors,
    ) -> Entries {
        let source = self.source.clone();
        let destination = self.destination.clone();
        let skip_root = destination == Path::new("/");
        let options = LocalSourceSaveOptions::default();
        Box::new(
            self.walk(true)
                .filter(move |item| {
                    !skip_root || !item.as_ref().is_ok_and(|entry| entry.depth() == 0)
                })
                .map(move |item| {
                    let entry = item.map_err(walk_error).and_then(|entry| {
                        options.map_entry(entry).map_err(|error| {
                            rustic_core::RusticError::with_source(
                                rustic_core::ErrorKind::InputOutput,
                                "Cannot map Rustic source entry",
                                error,
                            )
                        })
                    });
                    // rustic_core logs and drops failed entries. Remember them independently of the iterator result.
                    if entry.is_err() {
                        record_read_error(
                            &abort_error,
                            lease.as_deref(),
                            "Cannot enumerate Rustic source",
                        );
                    }
                    entry.map(|entry| {
                        let relative = entry
                            .path
                            .strip_prefix(&source)
                            .expect("entry remains under source root");
                        let path = if relative.as_os_str().is_empty() {
                            destination.clone()
                        } else {
                            destination.join(relative)
                        };
                        let mut node = entry.node;
                        if path == destination
                            && let Some(name) = destination.file_name()
                        {
                            // Use Rustic's filename encoding, including renamed individual files.
                            node.name =
                                Node::new_node(name, node.node_type.clone(), node.meta.clone())
                                    .name;
                        }
                        let open = entry
                            .open
                            .filter(|_| node.is_file())
                            .map(|inner| GuardedOpen {
                                inner,
                                size: node.meta.size,
                                abort_error: abort_error.clone(),
                                lease: lease.clone(),
                            });
                        ReadSourceEntry { path, node, open }
                    })
                }),
        )
    }
}

impl ReadSource for MappedSource {
    type Open = GuardedOpen;
    type Iter = Entries;

    fn size(&self) -> RusticResult<Option<u64>> {
        // Archiver::archive runs size() concurrently with entries() on a scoped thread.
        // No lifecycle callbacks, sorting, xattrs or ownership lookups for progress.
        let mut total = 0u64;
        for root in self.roots.iter() {
            // Individual APK and metadata mappings need no directory walker.
            if root.identity.file_type.is_file() {
                let metadata = root.source.symlink_metadata().map_err(|error| {
                    rustic_core::RusticError::with_source(
                        rustic_core::ErrorKind::InputOutput,
                        "Cannot determine Rustic source size",
                        error,
                    )
                })?;
                if metadata.is_file() {
                    total += metadata.len();
                }
                continue;
            }
            for entry in root.walk(false) {
                let entry = entry.map_err(walk_error)?;
                if entry.file_type().is_some_and(|kind| kind.is_file()) {
                    total += entry.metadata().map_err(walk_error)?.len();
                }
            }
        }
        Ok(Some(total))
    }

    fn entries(&self) -> Self::Iter {
        let roots = self.roots.clone();
        let lifecycle = self.lifecycle.clone();
        let abort_error = self.abort_error.clone();
        let mut states: Vec<RootState> = (0..roots.len()).map(|_| None).collect();
        // Open entries precede unopened roots at the same path.
        let mut heap = BinaryHeap::new();
        for (index, root) in roots.iter().enumerate() {
            heap.push(Reverse((
                root.destination.clone(),
                RootRank::Unopened,
                index,
            )));
        }

        // Merge sorted source walks lazily so guarded roots are entered only when reached in snapshot order.
        Box::new(std::iter::from_fn(move || {
            loop {
                if abort_error.lock().unwrap().fatal.is_some() {
                    states.clear();
                    return None;
                }
                let Reverse((_, rank, index)) = heap.pop()?;
                if rank == RootRank::Unopened {
                    let root = &roots[index];
                    let lease = if root.is_guarded {
                        let callback = lifecycle
                            .as_ref()
                            .expect("guarded root validated to have lifecycle callback")
                            .clone();
                        match callback.on_enter(&root.original_source) {
                            Ok(true) => {}
                            Ok(false) => {
                                abort_error
                                    .lock()
                                    .unwrap()
                                    .failed_roots
                                    .insert(root.original_source.clone());
                                continue;
                            }
                            Err(message) => {
                                record_abort_error(&abort_error, message);
                                continue;
                            }
                        }
                        Some(Arc::new(RootLease {
                            abort_error: abort_error.clone(),
                            source_path: root.original_source.clone(),
                            lifecycle: callback,
                        }))
                    } else {
                        None
                    };
                    if lease.is_some() && root.validate_identity().is_err() {
                        record_read_error(
                            &abort_error,
                            lease.as_deref(),
                            "Rustic source identity changed",
                        );
                        continue;
                    }
                    let mut stream = root.open_stream(lease, abort_error.clone());
                    if let Some(pending) = stream.next() {
                        heap.push(Reverse((entry_path(&pending), RootRank::Open, index)));
                        states[index] = Some(Box::new(OpenRoot { stream, pending }));
                    }
                    continue;
                }

                let Some(mut open) = states[index].take() else {
                    // Rustic treats early EOF as success, so veto publication on inconsistent state.
                    record_abort_error(&abort_error, "Missing open Rustic source".into());
                    continue;
                };
                if let Some(next) = open.stream.next() {
                    heap.push(Reverse((entry_path(&next), RootRank::Open, index)));
                    let entry = std::mem::replace(&mut open.pending, next);
                    states[index] = Some(open);
                    return Some(entry);
                }
                // The stream releases its lease. Outstanding file readers retain their clones.
                return Some(open.pending);
            }
        }))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use rustic_core::ReadSourceOpen;
    use std::collections::BTreeMap;
    use std::io::Read;
    use std::sync::atomic::{AtomicU64, Ordering};
    use std::time::{SystemTime, UNIX_EPOCH};

    static WORKSPACE_COUNTER: AtomicU64 = AtomicU64::new(0);

    #[derive(Debug, Default)]
    struct RecordingLifecycle {
        events: Mutex<Vec<String>>,
        fail_on: Option<String>,
    }

    impl RecordingLifecycle {
        fn new() -> Arc<Self> {
            Arc::new(Self::default())
        }

        fn failing_on(path: impl Into<String>) -> Arc<Self> {
            Arc::new(Self {
                events: Mutex::new(Vec::new()),
                fail_on: Some(path.into()),
            })
        }

        fn events(&self) -> Vec<String> {
            self.events.lock().unwrap().clone()
        }
    }

    impl SourceLifecycleCallback for RecordingLifecycle {
        fn on_enter(&self, source_path: &str) -> std::result::Result<bool, String> {
            self.events
                .lock()
                .unwrap()
                .push(format!("enter:{source_path}"));
            if self.fail_on.as_deref() == Some(source_path) {
                return Err(format!("rejected:{source_path}"));
            }
            Ok(true)
        }

        fn on_read_error(&self, source_path: &str) -> std::result::Result<(), String> {
            self.events
                .lock()
                .unwrap()
                .push(format!("error:{source_path}"));
            Ok(())
        }

        fn on_leave(&self, source_path: &str) -> std::result::Result<(), String> {
            self.events
                .lock()
                .unwrap()
                .push(format!("leave:{source_path}"));
            Ok(())
        }

        fn validate_before_commit(&self) -> std::result::Result<(), String> {
            Ok(())
        }
    }

    struct Workspace(PathBuf);
    impl Workspace {
        fn new() -> Self {
            let id = WORKSPACE_COUNTER.fetch_add(1, Ordering::Relaxed);
            let path = std::env::temp_dir().join(format!(
                "mapped-source-{}-{id}",
                SystemTime::now()
                    .duration_since(UNIX_EPOCH)
                    .unwrap()
                    .as_nanos()
            ));
            std::fs::create_dir_all(&path).unwrap();
            Self(path)
        }
        fn write(&self, path: &str, content: &str) -> PathBuf {
            let file = self.0.join(path);
            std::fs::create_dir_all(file.parent().unwrap()).unwrap();
            std::fs::write(&file, content).unwrap();
            file
        }
        fn mapping(&self, source: &str, target: &str) -> SourceMapping {
            SourceMapping {
                source_path: self.0.join(source).to_string_lossy().into_owned(),
                snapshot_path: target.into(),
            }
        }
    }
    impl Drop for Workspace {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.0);
        }
    }

    fn contents(source: &MappedSource) -> BTreeMap<String, String> {
        let entries = source.entries().collect::<RusticResult<Vec<_>>>().unwrap();
        assert!(entries.windows(2).all(|pair| pair[0].path <= pair[1].path));
        entries
            .into_iter()
            .filter(|entry| entry.node.is_file())
            .map(|entry| {
                assert_eq!(
                    entry.node.name().into_owned(),
                    entry.path.file_name().unwrap().to_os_string()
                );
                let mut content = String::new();
                entry
                    .open
                    .unwrap()
                    .open()
                    .unwrap()
                    .read_to_string(&mut content)
                    .unwrap();
                (entry.path.to_string_lossy().into_owned(), content)
            })
            .collect()
    }

    #[test]
    fn maps_multiple_directories_and_renamed_files_in_snapshot_order() {
        let workspace = Workspace::new();
        workspace.write("first/nested/a", "a");
        workspace.write("second/b", "b");
        workspace.write("single", "single");
        let source = MappedSource::new(&[
            workspace.mapping("first", "z/data"),
            workspace.mapping("second", "/a/config"),
            workspace.mapping("single", "middle/renamed\"文件.txt"),
        ])
        .unwrap();
        assert_eq!(
            contents(&source),
            BTreeMap::from([
                ("/a/config/b".into(), "b".into()),
                ("/middle/renamed\"文件.txt".into(), "single".into()),
                ("/z/data/nested/a".into(), "a".into()),
            ])
        );
    }

    #[test]
    fn child_mapping_overrides_parent_and_identical_mappings_do_not_duplicate_files() {
        let workspace = Workspace::new();
        workspace.write("parent/ordinary/file", "ordinary");
        workspace.write("parent/private/nested/config", "private");
        let source = MappedSource::new(&[
            workspace.mapping("parent", "data"),
            workspace.mapping("parent/ordinary", "data/ordinary"),
            workspace.mapping("parent/private", "settings"),
            workspace.mapping("parent/private/nested", "settings/nested"),
        ])
        .unwrap();
        let files = contents(&source);
        assert_eq!(files.len(), 2);
        assert_eq!(files["/data/ordinary/file"], "ordinary");
        assert_eq!(files["/settings/nested/config"], "private");
        assert_eq!(
            source
                .entries()
                .filter(|entry| entry.as_ref().is_ok_and(|entry| entry.node.is_file()))
                .count(),
            2
        );
    }

    #[test]
    fn rejects_destinations_below_files_and_symlinks() {
        let workspace = Workspace::new();
        workspace.write("parent/file", "old");
        workspace.write("other/payload", "new");
        #[cfg(unix)]
        {
            use std::os::unix::fs::symlink;
            symlink(workspace.0.join("other"), workspace.0.join("parent/link")).unwrap();
            symlink(
                workspace.0.join("missing"),
                workspace.0.join("parent/dangling"),
            )
            .unwrap();
        }
        let mut ancestors = vec!["file"];
        #[cfg(unix)]
        ancestors.extend(["link", "dangling"]);
        for ancestor in ancestors {
            assert!(
                MappedSource::new(&[
                    workspace.mapping("parent", "data"),
                    workspace.mapping("other", &format!("data/{ancestor}/missing/nested")),
                ])
                .is_err(),
                "accepted a destination below {ancestor}"
            );
        }
        // A file moved out of the parent no longer blocks a nested destination.
        let source = MappedSource::new(&[
            workspace.mapping("parent", "data"),
            workspace.mapping("parent/file", "moved-file"),
            workspace.mapping("other", "data/file/nested"),
        ])
        .unwrap();
        let files = contents(&source);
        assert_eq!(files["/moved-file"], "old");
        assert_eq!(files["/data/file/nested/payload"], "new");
    }

    #[test]
    fn retains_mapped_empty_directories() {
        let workspace = Workspace::new();
        std::fs::create_dir_all(workspace.0.join("parent/empty")).unwrap();
        let source = MappedSource::new(&[
            workspace.mapping("parent", "data"),
            workspace.mapping("parent/empty", "renamed\"目录"),
        ])
        .unwrap();
        let entries = source.entries().collect::<RusticResult<Vec<_>>>().unwrap();
        assert_eq!(entries.len(), 2);
        assert_eq!(entries[0].path, Path::new("/data"));
        assert_eq!(entries[1].path, Path::new("/renamed\"目录"));
        assert!(entries.iter().all(|entry| entry.node.is_dir()));
        assert_eq!(
            entries[1].node.name(),
            Path::new("renamed\"目录").as_os_str()
        );
    }

    #[test]
    fn mapping_to_snapshot_root_does_not_emit_an_unnamed_node() {
        let workspace = Workspace::new();
        workspace.write("parent/file", "payload");
        let source = MappedSource::new(&[workspace.mapping("parent", "/")]).unwrap();
        assert_eq!(
            contents(&source),
            BTreeMap::from([("/file".into(), "payload".into())])
        );
        assert_eq!(source.entries().count(), 1);
    }

    #[test]
    fn rejects_ambiguous_destinations_and_invalid_paths() {
        let workspace = Workspace::new();
        workspace.write("parent/existing/file", "old");
        workspace.write("other/file", "new");
        for target in ["data", "data/existing"] {
            assert!(
                MappedSource::new(&[
                    workspace.mapping("parent", "data"),
                    workspace.mapping("other", target),
                ])
                .is_err()
            );
        }
        for target in ["", "../escape", "data/../escape"] {
            assert!(MappedSource::new(&[workspace.mapping("parent", target)]).is_err());
        }
        assert!(MappedSource::new(&[workspace.mapping("other/file", "/")]).is_err());
        assert!(
            MappedSource::new(&[
                workspace.mapping("parent", "one"),
                workspace.mapping("parent/.", "two"),
            ])
            .is_err()
        );
        assert!(MappedSource::new(&[]).is_err());
        // Distinct sources can share a destination ancestor when no physical entries collide.
        let source = MappedSource::new(&[
            workspace.mapping("parent", "data"),
            workspace.mapping("other", "data/new"),
        ])
        .unwrap();
        assert_eq!(contents(&source).len(), 2);
    }

    #[test]
    fn file_removed_after_enumeration_vetoes_commit_even_if_open_error_is_ignored() {
        let workspace = Workspace::new();
        let file = workspace.write("app/db", "payload");
        let source = MappedSource::new(&[workspace.mapping("app", "app")]).unwrap();
        let open = source.entries().nth(1).unwrap().unwrap().open.unwrap();
        std::fs::remove_file(file).unwrap();
        assert!(open.open().is_err());
        assert!(source.validate_before_commit().is_err());
    }

    #[test]
    fn file_truncated_after_open_vetoes_commit_even_if_read_error_is_ignored() {
        let workspace = Workspace::new();
        let file = workspace.write("app/db", "payload");
        let source = MappedSource::new(&[workspace.mapping("app", "app")]).unwrap();
        let open = source.entries().nth(1).unwrap().unwrap().open.unwrap();
        let mut reader = open.open().unwrap();
        std::fs::write(file, "short").unwrap();
        let error = reader.read_to_end(&mut Vec::new()).unwrap_err();
        assert_eq!(error.kind(), ErrorKind::UnexpectedEof);
        assert!(source.validate_before_commit().is_err());
    }

    #[test]
    fn guarded_open_errors_are_collected_without_stopping_other_apps() {
        let workspace = Workspace::new();
        let mappings = ["a", "b", "c"].map(|name| {
            workspace.write(name, "payload");
            workspace.mapping(name, name)
        });
        let paths = mappings
            .each_ref()
            .map(|mapping| mapping.source_path.clone());
        let lifecycle = RecordingLifecycle::new();
        let source =
            MappedSource::new_with_lifecycle(&mappings, &paths, Some(lifecycle.clone())).unwrap();
        let mut entries = source.entries();
        for path in &paths[..2] {
            let file = entries.next().unwrap().unwrap().open.unwrap();
            std::fs::remove_file(path).unwrap();
            assert!(file.open().is_err());
        }
        let healthy = entries.next().unwrap().unwrap().open.unwrap();
        assert!(healthy.open().is_ok());
        assert!(entries.next().is_none());
        assert!(source.validate_before_commit().is_err());
        let events = lifecycle.events();
        for path in &paths[..2] {
            assert!(events.contains(&format!("error:{path}")));
        }
        assert!(!events.contains(&format!("error:{}", paths[2])));
    }

    #[test]
    fn size_scan_does_not_trigger_lifecycle_callbacks() {
        let workspace = Workspace::new();
        workspace.write("first/a", "hello");
        workspace.write("second/b", "world!!");
        let first = workspace.0.join("first").to_string_lossy().into_owned();
        let second = workspace.0.join("second").to_string_lossy().into_owned();
        let lifecycle = RecordingLifecycle::new();
        let source = MappedSource::new_with_lifecycle(
            &[
                workspace.mapping("first", "a"),
                workspace.mapping("second", "b"),
            ],
            &[first, second],
            Some(lifecycle.clone()),
        )
        .unwrap();
        assert_eq!(source.size().unwrap(), Some(12));
        assert!(lifecycle.events().is_empty());
    }

    #[test]
    fn guarded_roots_enter_lazily_and_leave_after_reader_drops() {
        let workspace = Workspace::new();
        workspace.write("first/file", "one");
        workspace.write("second/file", "two");
        workspace.write("unguarded/file", "three");
        let first = workspace.0.join("first").to_string_lossy().into_owned();
        let second = workspace.0.join("second").to_string_lossy().into_owned();
        let lifecycle = RecordingLifecycle::new();
        let source = MappedSource::new_with_lifecycle(
            &[
                workspace.mapping("first", "1-first"),
                workspace.mapping("unguarded", "2-unguarded"),
                workspace.mapping("second", "3-second"),
            ],
            &[first.clone(), second.clone()],
            Some(lifecycle.clone()),
        )
        .unwrap();

        let mut iter = source.entries();
        assert!(lifecycle.events().is_empty());

        let first_dir = iter.next().unwrap().unwrap();
        assert_eq!(first_dir.path, Path::new("/1-first"));
        assert_eq!(lifecycle.events(), vec![format!("enter:{first}")]);

        let first_file = iter.next().unwrap().unwrap();
        assert_eq!(first_file.path, Path::new("/1-first/file"));
        let mut first_reader = first_file.open.unwrap().open().unwrap();

        // Advancing to the unguarded root finishes first's traversal, but reader still holds its lease.
        let unguarded_dir = iter.next().unwrap().unwrap();
        assert_eq!(unguarded_dir.path, Path::new("/2-unguarded"));
        assert_eq!(lifecycle.events(), vec![format!("enter:{first}")]);

        let mut text = String::new();
        first_reader.read_to_string(&mut text).unwrap();
        assert_eq!(text, "one");
        drop(first_reader);
        assert_eq!(
            lifecycle.events(),
            vec![format!("enter:{first}"), format!("leave:{first}")]
        );

        let unguarded_file = iter.next().unwrap().unwrap();
        assert_eq!(unguarded_file.path, Path::new("/2-unguarded/file"));
        assert_eq!(
            lifecycle.events(),
            vec![format!("enter:{first}"), format!("leave:{first}")]
        );

        let second_dir = iter.next().unwrap().unwrap();
        assert_eq!(second_dir.path, Path::new("/3-second"));
        assert_eq!(
            lifecycle.events(),
            vec![
                format!("enter:{first}"),
                format!("leave:{first}"),
                format!("enter:{second}"),
            ]
        );
        let second_file = iter.next().unwrap().unwrap();
        assert!(iter.next().is_none());
        // Still held by second_file's unopened GuardedOpen.
        assert_eq!(
            lifecycle.events(),
            vec![
                format!("enter:{first}"),
                format!("leave:{first}"),
                format!("enter:{second}"),
            ]
        );
        drop(second_file);
        assert_eq!(
            lifecycle.events(),
            vec![
                format!("enter:{first}"),
                format!("leave:{first}"),
                format!("enter:{second}"),
                format!("leave:{second}"),
            ]
        );
    }

    #[test]
    fn empty_guarded_directory_invokes_enter_and_leave() {
        let workspace = Workspace::new();
        std::fs::create_dir_all(workspace.0.join("empty")).unwrap();
        let empty = workspace.0.join("empty").to_string_lossy().into_owned();
        let lifecycle = RecordingLifecycle::new();
        let source = MappedSource::new_with_lifecycle(
            &[workspace.mapping("empty", "empty")],
            std::slice::from_ref(&empty),
            Some(lifecycle.clone()),
        )
        .unwrap();
        let entries = source.entries().collect::<RusticResult<Vec<_>>>().unwrap();
        assert_eq!(entries.len(), 1);
        assert_eq!(
            lifecycle.events(),
            vec![format!("enter:{empty}"), format!("leave:{empty}")]
        );
    }

    #[test]
    fn guarded_child_inside_unguarded_parent_stays_guarded_without_duplication() {
        let workspace = Workspace::new();
        workspace.write("parent/ordinary", "parent");
        workspace.write("parent/guarded/data", "child");
        let guarded = workspace
            .0
            .join("parent/guarded")
            .to_string_lossy()
            .into_owned();
        let lifecycle = RecordingLifecycle::new();
        let source = MappedSource::new_with_lifecycle(
            &[
                workspace.mapping("parent", "data"),
                workspace.mapping("parent/guarded", "data/guarded"),
            ],
            std::slice::from_ref(&guarded),
            Some(lifecycle.clone()),
        )
        .unwrap();
        assert_eq!(
            contents(&source),
            BTreeMap::from([
                ("/data/guarded/data".into(), "child".into()),
                ("/data/ordinary".into(), "parent".into()),
            ])
        );
        assert_eq!(
            lifecycle.events(),
            vec![format!("enter:{guarded}"), format!("leave:{guarded}")]
        );
    }

    #[cfg(unix)]
    #[test]
    fn symlinked_source_reports_original_path_to_lifecycle() {
        use std::os::unix::fs::symlink;

        let workspace = Workspace::new();
        workspace.write("real/item", "data");
        let alias = workspace.0.join("alias");
        symlink(workspace.0.join("real"), &alias).unwrap();
        let alias_str = alias.to_string_lossy().into_owned();
        let lifecycle = RecordingLifecycle::new();
        let source = MappedSource::new_with_lifecycle(
            &[SourceMapping {
                source_path: alias_str.clone(),
                snapshot_path: "alias".into(),
            }],
            std::slice::from_ref(&alias_str),
            Some(lifecycle.clone()),
        )
        .unwrap();
        assert_eq!(
            contents(&source),
            BTreeMap::from([("/alias/item".into(), "data".into())])
        );
        assert_eq!(
            lifecycle.events(),
            vec![format!("enter:{alias_str}"), format!("leave:{alias_str}")]
        );
    }

    #[test]
    fn on_enter_error_stops_iteration_and_cleans_up_open_roots() {
        let workspace = Workspace::new();
        workspace.write("first/a", "a");
        workspace.write("second/b", "b");
        let first = workspace.0.join("first").to_string_lossy().into_owned();
        let second = workspace.0.join("second").to_string_lossy().into_owned();
        let lifecycle = RecordingLifecycle::failing_on(second.clone());
        let source = MappedSource::new_with_lifecycle(
            &[
                workspace.mapping("first", "1-first"),
                workspace.mapping("second", "2-second"),
            ],
            &[first.clone(), second.clone()],
            Some(lifecycle.clone()),
        )
        .unwrap();
        let entries = source.entries().collect::<RusticResult<Vec<_>>>().unwrap();
        assert_eq!(entries.len(), 2);
        drop(entries);
        assert_eq!(
            source.take_abort_error().as_deref(),
            Some(format!("rejected:{second}").as_str())
        );
        assert_eq!(
            lifecycle.events(),
            vec![
                format!("enter:{first}"),
                format!("enter:{second}"),
                format!("leave:{first}"),
            ]
        );
    }

    #[test]
    fn rejects_unmapped_guarded_paths_and_missing_lifecycle() {
        let workspace = Workspace::new();
        workspace.write("first/a", "a");
        let first = workspace.0.join("first").to_string_lossy().into_owned();
        let missing = workspace.0.join("missing").to_string_lossy().into_owned();
        let lifecycle = RecordingLifecycle::new();
        assert!(
            MappedSource::new_with_lifecycle(
                &[workspace.mapping("first", "first")],
                &[first],
                None,
            )
            .is_err()
        );
        assert!(
            MappedSource::new_with_lifecycle(
                &[workspace.mapping("first", "first")],
                &[missing],
                Some(lifecycle),
            )
            .is_err()
        );
    }
}
