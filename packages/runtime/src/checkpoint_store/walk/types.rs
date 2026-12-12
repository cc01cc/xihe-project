use super::*;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
pub enum WalkEntryKind {
    File,
    Symlink,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct WalkEntry {
    /// Workspace-relative, forward-slash path.
    pub path: String,
    pub absolute_path: PathBuf,
    pub kind: WalkEntryKind,
    pub mode: FileMode,
    pub size: u64,
    /// File mtime in nanoseconds since the Unix epoch (0 for symlinks).
    pub mtime_ns: u64,
    /// Present for `Symlink` entries (file symlinks and directory junctions).
    pub symlink_target: Option<String>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
pub enum WalkIssueKind {
    PermissionDenied,
    Vanished,
    TooLarge,
    NonUtf8,
    ReparseUnreadable,
    WalkError,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct WalkIssue {
    pub path: Option<String>,
    pub kind: WalkIssueKind,
    pub message: String,
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct WalkOutcome {
    pub entries: Vec<WalkEntry>,
    pub issues: Vec<WalkIssue>,
}

#[derive(Debug, thiserror::Error)]
pub enum WalkError {
    #[error("workspace root does not exist: {path:?}")]
    RootMissing { path: PathBuf },
    #[error("workspace root is not a directory: {path:?}")]
    RootNotDir { path: PathBuf },
    #[error("workspace root cannot be canonicalized at {path:?}: {source}")]
    RootIo {
        path: PathBuf,
        #[source]
        source: std::io::Error,
    },
    #[error("failed to build static exclude matcher: {reason}")]
    ExcludeMatcher { reason: String },
}
