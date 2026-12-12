use super::*;

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct CaptureResult {
    pub slice_id: String,
    pub manifest_id: String,
    pub entry_count: usize,
    pub total_bytes: u64,
    pub blobs_new: usize,
    pub blobs_dedup: usize,
    pub cache_hits: usize,
    pub hashed_files: usize,
    pub no_change: bool,
    pub duration_ms: u64,
    pub walk_ms: u64,
    pub blob_write_ms: u64,
    pub manifest_ms: u64,
    pub lock_ms: u64,
    pub cache_read_ms: u64,
    pub cache_write_ms: u64,
    pub slice_write_ms: u64,
    pub entries_ms: u64,
    pub nested_scan_ms: u64,
    pub tail_read_ms: u64,
    pub nested_roots: Vec<String>,
}

#[derive(Debug, thiserror::Error)]
pub enum CaptureError {
    #[error("workspace walk failed: {0}")]
    Walk(#[from] super::super::walk::WalkError),
    #[error("workspace walk reported issues: {0:?}")]
    WalkIssues(Vec<WalkIssue>),
    #[error("blob error: {0}")]
    Blob(#[from] super::super::blob::BlobError),
    #[error("manifest error: {0}")]
    Manifest(#[from] super::super::manifest::ManifestError),
    #[error("store error: {0}")]
    Store(#[from] StoreError),
    #[error("failed to read {path:?}: {source}")]
    Read {
        path: PathBuf,
        #[source]
        source: std::io::Error,
    },
    #[error("file disappeared while reading {path:?}")]
    Vanished { path: PathBuf },
    #[error("file {path:?} is {size} bytes, above the {limit}-byte blob limit")]
    TooLarge {
        path: PathBuf,
        size: u64,
        limit: u64,
    },
    #[error("slice {path:?} is corrupt: {reason}")]
    SliceCorrupt { path: PathBuf, reason: String },
    #[error("stat cache {path:?} is corrupt: {reason}")]
    StatCacheCorrupt { path: PathBuf, reason: String },
    #[error("failed to encode capture JSON: {0}")]
    Encode(String),
    #[error("git tree references {path:?} but no changed blob or previous manifest entry exists")]
    MissingGitBlob { path: String },
    #[error("git blob size mismatch for {path:?}: expected {expected}, got {actual}")]
    GitBlobSizeMismatch {
        path: String,
        expected: u64,
        actual: u64,
    },
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub(crate) struct StatCacheEntry {
    pub(crate) hash: String,
    pub(crate) size: u64,
    pub(crate) mtime_ns: u64,
    #[serde(default)]
    pub(crate) file_id: Option<String>,
}

#[derive(Debug, Default, Serialize, Deserialize)]
pub(crate) struct StatCacheFile {
    pub(crate) v: u8,
    pub(crate) entries: HashMap<String, StatCacheEntry>,
}

#[derive(Debug, Clone)]
pub(crate) struct TailSlice {
    pub(crate) id: String,
    pub(crate) manifest: String,
}
