use super::*;

#[derive(Debug, Clone)]
pub struct GcOptions {
    pub repair: bool,
    /// Blobs with mtime younger than this are never deleted.
    pub grace_seconds: u64,
    #[cfg(test)]
    pub crash_after_plan: bool,
    /// Test-only crash hook: panic after N candidate blobs have been deleted.
    #[cfg(test)]
    pub crash_after_deletes: Option<usize>,
}

impl Default for GcOptions {
    fn default() -> Self {
        Self {
            repair: false,
            grace_seconds: 86_400,
            #[cfg(test)]
            crash_after_plan: false,
            #[cfg(test)]
            crash_after_deletes: None,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct GcCandidate {
    pub hash: String,
    pub path: String,
    pub size: u64,
    pub mtime_ms: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct GcJournal {
    pub v: u8,
    pub phase: String,
    pub created_at_ms: u64,
    pub grace_seconds: u64,
    pub referenced_blobs: usize,
    pub candidates: Vec<GcCandidate>,
}

#[derive(Debug, Clone, Default, Serialize, PartialEq, Eq)]
pub struct GcReport {
    pub dry_run: bool,
    pub grace_seconds: u64,
    pub referenced_manifests: usize,
    pub referenced_blobs: usize,
    pub candidates: usize,
    pub candidate_bytes: u64,
    pub skipped_grace: usize,
    pub deleted: usize,
    pub bytes_freed: u64,
    pub cache_entries_removed: usize,
    pub recovered_journals: usize,
    pub journal_path: Option<String>,
}

#[derive(Debug, thiserror::Error)]
pub enum GcError {
    #[error("GC_STORE_BUSY: capture/restore holds the store lease")]
    Busy,
    #[error("GC_REFERENCE_CORRUPT: {0}")]
    ReferenceCorrupt(String),
    #[error("GC_IO: {0}")]
    Io(#[from] std::io::Error),
    #[error("GC_STORE: {0}")]
    Store(#[from] StoreError),
    #[error("GC_CRASH_INJECTED: planned journal left for recovery")]
    InjectedCrash,
}
