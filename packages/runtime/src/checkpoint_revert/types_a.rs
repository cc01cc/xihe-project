use super::*;

/// Frozen type-conflict reason code.
pub const TYPE_CHANGE_REASON: &str = "TYPE_CHANGE";

/// Max paths per batched `git checkout` (Windows argv headroom).
pub(crate) const RESTORE_CHECKOUT_CHUNK: usize = 64;

/// `Unavailable` reason for a missing or failing host git.
pub const RESTORE_REASON_GIT_UNAVAILABLE: &str = "GIT_UNAVAILABLE";

/// `Unavailable` reason for a host git below the frozen minimum version.
pub const RESTORE_REASON_GIT_TOO_OLD: &str = "GIT_TOO_OLD";

/// `Unavailable` reason for an unknown workspace directory.
pub const RESTORE_REASON_WORKSPACE_UNKNOWN: &str = "WORKSPACE_UNKNOWN";

/// Blob read cap for the slice blob endpoint (plain-text previews only).
pub const MAX_BLOB_BYTES: u64 = 1024 * 1024;

/// Maximum pathspec entries per `git diff` call (command-line size safety).
pub(crate) const PATHSPEC_CHUNK: usize = 128;

pub(crate) static SCRATCH_COUNTER: AtomicU64 = AtomicU64::new(0);

/// What restoring one plan entry must do.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "lowercase")]
pub enum RestoreAction {
    /// Write the slice-tree content back to the path (`M`/`D`).
    Restore,
    /// Remove the path (it exists in the workspace but not in the slice).
    Delete,
}

impl RestoreAction {
    /// Frozen wire name (`restore` / `delete`).
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Restore => "restore",
            Self::Delete => "delete",
        }
    }
}

/// State of one plan entry.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum RestoreEntryState {
    /// Safe to execute.
    Execute,
    /// Already at target; no action needed (reserved for idempotent replays).
    Noop,
    /// File ↔ directory or file ↔ symlink change: requires an explicit ack.
    TypeConflict,
}

impl RestoreEntryState {
    /// Frozen wire name (`execute` / `noop` / `type_conflict`).
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Execute => "execute",
            Self::Noop => "noop",
            Self::TypeConflict => "type_conflict",
        }
    }
}

/// Per-path execution outcome.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "lowercase")]
pub enum RestoreItemOutcome {
    Restored,
    Deleted,
    Failed,
    /// The operation ran, but the path no longer matches the target slice when
    /// re-checked (a concurrent write won the race).
    Suspect,
}

/// One entry of a [`RestorePreview`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RestorePreviewEntry {
    /// Workspace-relative path with forward slashes.
    pub path: String,
    pub action: RestoreAction,
    pub state: RestoreEntryState,
    /// Frozen reason code when `state == TypeConflict`.
    pub reason: Option<String>,
}

/// Dry-run counts of a [`RestorePreview`] (full plan, before any truncation).
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct RestorePreviewCounts {
    pub restore: usize,
    pub delete: usize,
    pub type_conflict: usize,
}

/// Read-only restore dry-run for one slice.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RestorePreview {
    pub slice_ref: String,
    pub commit: String,
    pub entries: Vec<RestorePreviewEntry>,
    pub counts: RestorePreviewCounts,
    /// Undeclared nested repos this restore touches.
    pub nested_repo_affected: Vec<NestedRepoAffected>,
}
