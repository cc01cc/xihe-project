use super::*;

/// One executed path of a [`RestoreResult`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RestoreItemResult {
    pub path: String,
    pub action: RestoreAction,
    pub outcome: RestoreItemOutcome,
    pub reason: Option<String>,
}

/// Counts of a [`RestoreResult`] (suspects are listed separately).
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct RestoreResultCounts {
    pub restored: usize,
    pub deleted: usize,
    pub failed: usize,
}

/// Result of one [`ShadowGit::restore_execute`] call.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RestoreResult {
    pub slice_ref: String,
    pub commit: String,
    pub entries: Vec<RestoreItemResult>,
    pub counts: RestoreResultCounts,
    pub duration_ms: u64,
    /// Executed paths that no longer match the target slice (concurrent write).
    pub suspects: Vec<String>,
    /// Undeclared nested repos this restore touched.
    pub nested_repo_affected: Vec<NestedRepoAffected>,
}

/// One blob read out of a slice tree (plain-text preview payload).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SliceBlob {
    pub path: String,
    pub content: Vec<u8>,
}

/// One undeclared nested repository touched by a restore plan.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct NestedRepoAffected {
    /// Workspace-relative POSIX path of the repository root.
    pub repo_path: String,
    /// Five-kind classification wire value (`nested|gitdir|submodule|bare|symlink`).
    pub kind: &'static str,
    /// The repository work tree has uncommitted changes (`status --porcelain` non-empty).
    pub dirty: bool,
    /// Clean repository whose restored content differs from its current HEAD tree.
    pub head_moved: bool,
}

/// Result of one nested-repo probe. `git_calls` is the zero-cost short
/// circuit proof: an empty ancestor set must spend zero git processes.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct NestedRepoProbe {
    pub affected: Vec<NestedRepoAffected>,
    pub git_calls: usize,
}

/// Typed restore failures mapped by the endpoint layer
/// ([`crate::checkpoint_revert_api`]) to 400/404/409/413/503.
#[derive(Debug, Error)]
pub enum RestoreError {
    #[error("checkpoint slice not found: {0}")]
    SliceNotFound(String),

    #[error("another checkpoint restore is already running for this workspace")]
    RestoreLocked,

    #[error("type changes must be acknowledged before restore: {}", paths.join(", "))]
    TypeChangesUnacknowledged { paths: Vec<String> },

    /// An undeclared nested repo has uncommitted changes —
    /// restoring would overwrite them permanently. `force` passes.
    #[error("nested repositories have uncommitted changes: {}", repos.join(", "))]
    NestedRepoDirty { repos: Vec<String> },

    /// Clean repos whose content will differ from their HEAD
    /// after the restore must be listed in `acknowledgeNestedRepos`.
    #[error("nested repositories must be acknowledged before restore: {}", repos.join(", "))]
    NestedReposUnacknowledged { repos: Vec<String> },

    #[error("checkpoint restore unavailable [{reason}]: {detail}")]
    Unavailable {
        reason: &'static str,
        detail: String,
    },

    /// Malformed request content: non-normal path.
    #[error("checkpoint restore request rejected: {detail}")]
    InvalidRequest { detail: String },

    /// The requested path does not exist in the slice tree.
    #[error("path {path} is not present in the slice tree")]
    PathNotFound { path: String },

    /// The requested blob exceeds the endpoint read cap.
    #[error("checkpoint blob too large: {path} ({size} bytes > {max} bytes)")]
    BlobTooLarge { path: String, size: u64, max: u64 },

    #[error("checkpoint restore failed: {0}")]
    Failed(String),
}

pub(crate) type Result<T> = std::result::Result<T, RestoreError>;

/// One atomic restore plan entry.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct PlannedEntry {
    pub(crate) path: String,
    pub(crate) action: RestoreAction,
    pub(crate) state: RestoreEntryState,
    pub(crate) reason: Option<String>,
}

/// Shadow/worktree/env resolution shared by every restore read.
pub(crate) struct RestoreContext {
    pub(crate) shadow: PathBuf,
    pub(crate) work_tree: PathBuf,
    pub(crate) env: Vec<(String, String)>,
    /// Restore planning stages the current tree through the same
    /// per-root exclusion profile capture used, or a declared root's slice would show
    /// its noise files as diff entries.
    pub(crate) exclude_profile: ExcludeProfile,
}

/// One resolved target slice.
pub(crate) struct SliceTarget {
    pub(crate) slice_ref: String,
    pub(crate) commit: String,
    pub(crate) tree: String,
}

/// One resolved `git ls-tree -l` entry reduced to what a blob read needs.
pub(crate) struct TreeEntry {
    pub(crate) oid: String,
    pub(crate) size: u64,
}

/// Per-call scratch `GIT_INDEX_FILE`; removed on drop (never the user index).
pub(crate) struct ScratchIndex {
    pub(crate) path: PathBuf,
}

impl ScratchIndex {
    pub(crate) fn create(shadow: &Path) -> Self {
        let counter = SCRATCH_COUNTER.fetch_add(1, Ordering::Relaxed);
        let token = format!("restore.{}.{}", std::process::id(), counter);
        Self {
            path: scratch_index_path(shadow, &token),
        }
    }
}

impl Drop for ScratchIndex {
    fn drop(&mut self) {
        if let Err(error) = std::fs::remove_file(&self.path)
            && error.kind() != std::io::ErrorKind::NotFound
        {
            debug!(
                path = %self.path.display(),
                %error,
                "failed to remove restore scratch index"
            );
        }
    }
}
