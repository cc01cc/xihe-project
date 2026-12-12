use super::*;

pub const RESTORE_MARKER: &str = ".xhs-restore-inprogress";

pub const RESTORE_TRASH: &str = ".xhs-restore-trash";

pub const RESTORE_CHECKOUT_CHUNK: usize = 64;

/// Files above this size are streamed from blob to temp file instead of
/// being buffered in memory.
pub const STREAMING_BLOB_THRESHOLD: u64 = 8 * 1024 * 1024;

#[derive(Debug, Clone, Default)]
pub struct FullRestoreOptions {
    /// Explicitly allow deleting a path whose current content differs from the
    /// tail manifest. Default is to preserve it and report it.
    pub force_modified_deletions: bool,
    /// Resume a marker left by an interrupted restore of the same target.
    pub resume_same_target: bool,
    /// Subtree scope: `None` = full workspace; `Some("dir")` = that path
    /// and its children (literal path semantics, no wildcard).
    pub path_prefix: Option<String>,
    /// Batch scope: all listed paths (literal, no wildcard). Chunked at
    /// [`RESTORE_CHECKOUT_CHUNK`] by [`restore_paths`].
    pub paths: Vec<String>,
    /// Test-only fault injection after the destructive deletion phase.
    #[cfg(test)]
    pub fail_after_deletes: bool,
    /// Test-only crash hook: panic after N files have been restored.
    #[cfg(test)]
    pub fail_after_files: Option<usize>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
pub enum FullRestoreAction {
    Restore,
    Delete,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
pub enum FullRestoreState {
    Execute,
    SkippedModified,
    AlreadyAbsent,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FullRestorePreviewEntry {
    pub path: String,
    pub action: FullRestoreAction,
    pub state: FullRestoreState,
    pub detail: Option<String>,
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct FullRestorePreview {
    pub entries: Vec<FullRestorePreviewEntry>,
    pub restore: usize,
    pub delete: usize,
    pub skipped_modified: Vec<String>,
    pub already_absent: usize,
    pub bytes: u64,
}

pub(crate) struct FullRestorePlan {
    pub(crate) tail_slice: Option<TailSlice>,
    pub(crate) writes: Vec<super::super::manifest::ManifestEntry>,
    pub(crate) deletions: Vec<super::super::manifest::ManifestEntry>,
    pub(crate) skipped_modified: Vec<String>,
    pub(crate) already_absent: Vec<String>,
}

#[derive(Debug, Clone, serde::Deserialize, serde::Serialize, PartialEq, Eq)]
pub struct RestoreMarker {
    pub v: u32,
    pub restore_id: String,
    pub root_id: String,
    pub target_slice: String,
    pub tail_slice: Option<String>,
    pub pid: u32,
    pub started_at_ms: u64,
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct RestoreStatus {
    pub incomplete: bool,
    pub marker: Option<RestoreMarker>,
    pub marker_path: PathBuf,
    pub trash_entries: Vec<String>,
    pub message: Option<String>,
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct FullRestoreStats {
    pub restored: usize,
    pub deleted: usize,
    pub pruned_dirs: usize,
    pub skipped_already_absent: usize,
    pub skipped_modified_deletions: Vec<String>,
    pub bytes: u64,
    pub duration_ms: u64,
    pub chunks_executed: usize,
}

#[derive(Debug, thiserror::Error)]
pub enum FullRestoreError {
    #[error("invalid slice id {0:?}")]
    InvalidSliceId(String),
    #[error("slice not found: {0:?}")]
    SliceMissing(PathBuf),
    #[error("slice is corrupt: {0}")]
    SliceCorrupt(String),
    #[error("manifest error: {0}")]
    Manifest(#[from] ManifestError),
    #[error("blob error: {0}")]
    Blob(#[from] BlobError),
    #[error("store error: {0}")]
    Store(#[from] StoreError),
    #[error("unsafe restore path {0:?}")]
    UnsafePath(String),
    #[error("symlink entries are not supported by the full restore: {0}")]
    SymlinkUnsupported(String),
    #[error("type conflict at {path:?}: {detail}")]
    TypeConflict { path: String, detail: String },
    #[error("another restore is incomplete; marker exists at {0:?}")]
    RestoreIncomplete(PathBuf),
    #[error("restore marker is corrupt: {0}")]
    MarkerCorrupt(String),
    #[error("modified since capture (tail {expected:?}, current {actual:?}): {path:?}")]
    ModifiedDeletion {
        path: String,
        expected: String,
        actual: String,
    },
    #[error("restored size/hash mismatch at {path:?}")]
    VerifyFailed { path: String },
    #[error("I/O error at {path:?}: {source}")]
    Io {
        path: PathBuf,
        #[source]
        source: std::io::Error,
    },
}
