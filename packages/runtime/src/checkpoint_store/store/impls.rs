use super::*;

impl Store {
    /// Create the v1 layout and VERSION file if absent. An existing VERSION
    /// must match; `init` never migrates or downgrades silently.
    pub fn init(root: impl AsRef<Path>) -> Result<Self, StoreError> {
        let root = root.as_ref();
        fs::create_dir_all(root).map_err(|source| io_error(root, source))?;
        for relative in ["objects", "manifests", "slices", "index/stat", "gc", "tmp"] {
            let dir = root.join(relative);
            fs::create_dir_all(&dir).map_err(|source| io_error(&dir, source))?;
        }
        let version_path = root.join(VERSION_FILE);
        if !version_path.exists() {
            fs::write(&version_path, format!("{STORE_VERSION}\n"))
                .map_err(|source| io_error(&version_path, source))?;
        }
        Self::open(root)
    }

    /// Open an existing store. The root is canonicalized (Windows gets the
    /// `\\?\` long-path form); VERSION must match exactly (trailing newline
    /// tolerated).
    pub fn open(root: impl AsRef<Path>) -> Result<Self, StoreError> {
        let root =
            fs::canonicalize(root.as_ref()).map_err(|source| io_error(root.as_ref(), source))?;
        let version_path = root.join(VERSION_FILE);
        let content = match fs::read_to_string(&version_path) {
            Ok(content) => content,
            Err(source) if source.kind() == std::io::ErrorKind::NotFound => {
                return Err(StoreError::VersionMissing { path: version_path });
            }
            Err(source) => return Err(io_error(&version_path, source)),
        };
        let found = content.trim_end_matches(['\n', '\r']).to_owned();
        if found != STORE_VERSION {
            return Err(StoreError::VersionMismatch {
                expected: STORE_VERSION.to_owned(),
                found,
            });
        }
        Ok(Self { root })
    }

    pub fn root(&self) -> &Path {
        &self.root
    }

    pub fn version(&self) -> &'static str {
        STORE_VERSION
    }

    pub fn blob_path(&self, hash: &str) -> PathBuf {
        super::super::blob::blob_path(&self.root, hash)
    }

    pub fn manifest_path(&self, manifest_id: &str) -> PathBuf {
        debug_assert_eq!(manifest_id.len(), 64, "manifest id must be 64 hex chars");
        self.root
            .join("manifests")
            .join(&manifest_id[0..2])
            .join(&manifest_id[2..4])
            .join(format!("{manifest_id}.json"))
    }

    pub fn slice_dir(&self, root_id: &str) -> PathBuf {
        self.root.join("slices").join(root_id_dir(root_id))
    }

    pub fn stat_cache_path(&self, root_id: &str) -> PathBuf {
        self.root
            .join("index")
            .join("stat")
            .join(format!("{}.json", root_id_dir(root_id)))
    }

    pub fn lock_path(&self) -> PathBuf {
        self.root.join(LOCK_FILE)
    }

    pub fn gc_lock_path(&self) -> PathBuf {
        self.root.join("gc.lock")
    }

    pub fn root_lock_path(&self, root_id: &str) -> PathBuf {
        self.root
            .join("locks")
            .join("roots")
            .join(format!("{}.lock", root_id_dir(root_id)))
    }

    /// Read the diagnostic lock owner, if the lock file exists and is valid.
    #[cfg(test)]
    pub fn lock_owner(&self) -> Result<Option<LockOwner>, StoreError> {
        let path = self.lock_path();
        let bytes = match fs::read(&path) {
            Ok(bytes) => bytes,
            Err(source) if source.kind() == std::io::ErrorKind::NotFound => return Ok(None),
            Err(source) => return Err(io_error(&path, source)),
        };
        if bytes.is_empty() {
            return Ok(None);
        }
        serde_json::from_slice(&bytes)
            .map(Some)
            .map_err(|error| StoreError::LockOwnerInvalid {
                path,
                reason: error.to_string(),
            })
    }

    /// Acquire the v1 store-wide lock immediately; never waits.
    pub fn lock(&self) -> Result<StoreLock, StoreError> {
        StoreLock::acquire(self)
    }

    /// Per-root lease used by capture/restore; independent roots can proceed.
    pub fn lock_root(&self, root_id: &str) -> Result<StoreLock, StoreError> {
        self.ensure_store_root()?;
        StoreLock::acquire_path(&self.root_lock_path(root_id))
    }

    /// Global GC lock, separate from per-root leases.
    pub fn lock_gc(&self) -> Result<StoreLock, StoreError> {
        self.ensure_store_root()?;
        StoreLock::acquire_path(&self.gc_lock_path())
    }

    pub(crate) fn ensure_store_root(&self) -> Result<(), StoreError> {
        if self.root.join(VERSION_FILE).is_file() {
            Ok(())
        } else {
            Err(io_error(
                &self.root,
                std::io::Error::new(std::io::ErrorKind::NotFound, "store root is missing"),
            ))
        }
    }

    /// Acquire every existing root lease for a GC pass. Any busy root means the
    /// caller must abort (conservative: never delete while a root is active).
    pub fn lock_all_roots(&self) -> Result<Vec<StoreLock>, StoreError> {
        let roots_dir = self.root.join("slices");
        let mut locks = Vec::new();
        if roots_dir.is_dir() {
            for entry in fs::read_dir(&roots_dir).map_err(|source| io_error(&roots_dir, source))? {
                let entry = entry.map_err(|source| io_error(&roots_dir, source))?;
                if !entry
                    .file_type()
                    .map_err(|source| io_error(&entry.path(), source))?
                    .is_dir()
                {
                    continue;
                }
                let path = self
                    .root
                    .join("locks")
                    .join("roots")
                    .join(format!("{}.lock", entry.file_name().to_string_lossy()));
                locks.push(StoreLock::acquire_path(&path)?);
            }
        }
        Ok(locks)
    }

    /// Write an immutable object atomically through `<store>/tmp` (manifest,
    /// slice record, stat cache). Existing files are left untouched.
    pub fn write_atomic(&self, final_path: &Path, bytes: &[u8]) -> Result<(), StoreError> {
        if final_path.is_file() {
            return Ok(());
        }
        if let Some(parent) = final_path.parent() {
            fs::create_dir_all(parent).map_err(|source| io_error(parent, source))?;
        }
        let tmp_dir = self.root.join("tmp");
        fs::create_dir_all(&tmp_dir).map_err(|source| io_error(&tmp_dir, source))?;
        let mut tmp = tempfile::Builder::new()
            .prefix(".store-")
            .tempfile_in(&tmp_dir)
            .map_err(|source| io_error(&tmp_dir, source))?;
        tmp.write_all(bytes)
            .map_err(|source| io_error(tmp.path(), source))?;
        tmp.as_file()
            .sync_all()
            .map_err(|source| io_error(tmp.path(), source))?;
        tmp.persist(final_path)
            .map_err(|error| io_error(final_path, error.error))?;
        Ok(())
    }
}
