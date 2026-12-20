use std::sync::Arc;

use bytes::Bytes;
use rustic_core::{FileType, Id, ReadBackend, RepositoryBackends, RusticResult, WriteBackend};

use crate::mapped_source::MappedSource;

/// Rustic treats iterator EOF as success and skips some I/O failures. Gate the single
/// snapshot publication write after its workers finish, without requiring delete access.
pub(crate) struct SnapshotBackend {
    inner: Arc<dyn WriteBackend>,
    source: Arc<MappedSource>,
}

impl SnapshotBackend {
    pub fn wrap(backends: RepositoryBackends, source: Arc<MappedSource>) -> RepositoryBackends {
        let wrap = |inner| {
            Arc::new(Self {
                inner,
                source: source.clone(),
            }) as Arc<dyn WriteBackend>
        };
        RepositoryBackends::new(wrap(backends.repository()), backends.repo_hot().map(wrap))
    }
}

impl WriteBackend for SnapshotBackend {
    fn write_bytes(&self, tpe: FileType, id: &Id, cacheable: bool, buf: Bytes) -> RusticResult<()> {
        if tpe == FileType::Snapshot {
            self.source.validate_before_commit()?;
        }
        self.inner.write_bytes(tpe, id, cacheable, buf)
    }

    fn remove(&self, tpe: FileType, id: &Id, cacheable: bool) -> RusticResult<()> {
        self.inner.remove(tpe, id, cacheable)
    }

    fn create(&self) -> RusticResult<()> {
        self.inner.create()
    }
}

impl ReadBackend for SnapshotBackend {
    fn location(&self) -> String {
        self.inner.location()
    }

    fn list_with_size(&self, tpe: FileType) -> RusticResult<Vec<(Id, u32)>> {
        self.inner.list_with_size(tpe)
    }

    fn read_full(&self, tpe: FileType, id: &Id) -> RusticResult<Bytes> {
        self.inner.read_full(tpe, id)
    }

    fn read_partial(
        &self,
        tpe: FileType,
        id: &Id,
        cacheable: bool,
        offset: u32,
        length: u32,
    ) -> RusticResult<Bytes> {
        self.inner.read_partial(tpe, id, cacheable, offset, length)
    }

    fn warmup_path(&self, tpe: FileType, id: &Id) -> String {
        self.inner.warmup_path(tpe, id)
    }
}
