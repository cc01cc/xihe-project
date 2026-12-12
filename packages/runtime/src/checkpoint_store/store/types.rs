use super::*;

pub const STORE_VERSION: &str = "xh-checkpoint-store/1";

pub const VERSION_FILE: &str = "VERSION";

pub const LOCK_FILE: &str = "lock";

#[derive(Debug, thiserror::Error)]
pub enum StoreError {
    #[error("store I/O failed at {path:?}: {source}")]
    Io {
        path: PathBuf,
        #[source]
        source: std::io::Error,
    },
    #[error("store VERSION file is missing at {path:?}")]
    VersionMissing { path: PathBuf },
    #[error("store version mismatch: expected {expected:?}, found {found:?}")]
    VersionMismatch { expected: String, found: String },
    #[error("store is busy: {path:?} is locked by another process")]
    Busy { path: PathBuf },
    #[error("lock owner file at {path:?} is invalid: {reason}")]
    LockOwnerInvalid { path: PathBuf, reason: String },
    #[error("lock owner serialization failed: {reason}")]
    LockOwnerEncode { reason: String },
}

/// Diagnostic lock owner. The OS lock is authoritative; this metadata is for
/// stale detection (PID reuse, crash) and human debugging.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct LockOwner {
    pub pid: u32,
    pub created_at_ms: u64,
    /// Opaque process start token (Windows: raw FILETIME ticks; Linux: the
    /// starttime field from /proc). Comparable only for the same boot.
    pub process_start_token: Option<u64>,
}

impl LockOwner {
    /// `evaluated_start_token` is looked up for `pid` by the caller (injected
    /// in tests). A vanished process or a different start token means the PID
    /// was recycled, so the on-disk owner is stale.
    #[cfg(test)]
    pub fn looks_stale(&self, evaluated_start_token: Option<u64>) -> bool {
        match (self.process_start_token, evaluated_start_token) {
            (Some(stored), Some(current)) => stored != current,
            _ => true,
        }
    }
}

#[derive(Debug, Clone)]
pub struct Store {
    pub(crate) root: PathBuf,
}

/// Exclusive store lock. Dropping it releases the OS lock; a process crash
/// releases it too, so stale `lock` files are not blocking.
#[derive(Debug)]
pub struct StoreLock {
    pub(crate) file: File,
}

impl StoreLock {
    pub fn acquire(store: &Store) -> Result<Self, StoreError> {
        Self::acquire_path(&store.lock_path())
    }

    pub fn acquire_path(path: &Path) -> Result<Self, StoreError> {
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent).map_err(|source| io_error(parent, source))?;
        }
        let mut file = OpenOptions::new()
            .read(true)
            .write(true)
            .create(true)
            .truncate(false)
            .open(path)
            .map_err(|source| io_error(path, source))?;
        match file.try_lock_exclusive() {
            Ok(()) => {}
            Err(source)
                if source.kind() == std::io::ErrorKind::WouldBlock
                    || source.raw_os_error() == Some(33) =>
            {
                return Err(StoreError::Busy {
                    path: path.to_path_buf(),
                });
            }
            Err(source) => return Err(io_error(path, source)),
        }
        file.set_len(0).map_err(|source| io_error(path, source))?;
        file.seek(SeekFrom::Start(0))
            .map_err(|source| io_error(path, source))?;
        let owner = LockOwner {
            pid: std::process::id(),
            created_at_ms: now_ms(),
            process_start_token: process_start_token(std::process::id()),
        };
        let encoded = serde_json::to_vec(&owner).map_err(|error| StoreError::LockOwnerEncode {
            reason: error.to_string(),
        })?;
        file.write_all(&encoded)
            .map_err(|source| io_error(path, source))?;
        Ok(Self { file })
    }
}

impl Drop for StoreLock {
    fn drop(&mut self) {
        let _ = self.file.unlock();
    }
}
