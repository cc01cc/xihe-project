use super::*;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
pub enum FsckFindingKind {
    OrphanBlob,
    MissingBlob,
    TruncatedBlob,
    OrphanSlice,
    CacheStale,
    CorruptManifest,
    CorruptSlice,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
pub enum FsckAction {
    ReportOnly,
    AutoRepair,
    Unrepairable,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct FsckFinding {
    pub kind: FsckFindingKind,
    pub path: String,
    pub detail: String,
    pub action: FsckAction,
    pub repaired: bool,
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct FsckReport {
    pub findings: Vec<FsckFinding>,
    pub repaired: bool,
    pub journal: Option<PathBuf>,
}

impl FsckReport {
    pub fn is_clean(&self) -> bool {
        self.findings.is_empty()
    }

    pub fn count(&self, kind: FsckFindingKind) -> usize {
        self.findings
            .iter()
            .filter(|finding| finding.kind == kind)
            .count()
    }
}

#[derive(Debug, thiserror::Error)]
pub enum FsckError {
    #[error("store error: {0}")]
    Store(#[from] StoreError),
    #[error("I/O error at {path:?}: {source}")]
    Io {
        path: PathBuf,
        #[source]
        source: std::io::Error,
    },
    #[error("JSON error at {path:?}: {source}")]
    Json {
        path: PathBuf,
        #[source]
        source: serde_json::Error,
    },
}
