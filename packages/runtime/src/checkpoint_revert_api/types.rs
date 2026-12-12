use super::*;

/// Preview entry cap: the counts always cover the full plan, `truncated` marks a
/// shortened `entries` list (response-size guard for very large plans).
pub const MAX_PREVIEW_ENTRIES: usize = 1000;

/// One entry of the restore preview.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RestorePreviewEntry {
    /// Workspace-relative path with forward slashes.
    pub path: String,
    /// `restore` (M/D) or `delete` (A).
    pub action: String,
    /// `execute` / `noop` / `type_conflict`.
    pub state: String,
    /// Frozen type-change reason (`TYPE_CHANGE`) when this entry is a conflict.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub reason: Option<String>,
}

/// Preview counts over the full plan: `restore`/`delete` count by action
/// (type-conflict entries included), `typeConflict` counts by state.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RestorePreviewCounts {
    pub restore: usize,
    pub delete: usize,
    pub type_conflict: usize,
}

/// One undeclared nested repository touched by a restore.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct NestedRepoAffectedView {
    /// Workspace-relative POSIX path of the repository root.
    pub repo_path: String,
    /// `nested|gitdir|submodule|bare|symlink`.
    pub kind: String,
    /// The repository has uncommitted changes (blocks unless `force`).
    pub dirty: bool,
    /// Clean repository whose restored content differs from its HEAD tree.
    pub head_moved: bool,
}

pub(crate) fn nested_repo_views(affected: Vec<NestedRepoAffected>) -> Vec<NestedRepoAffectedView> {
    affected
        .into_iter()
        .map(|repo| NestedRepoAffectedView {
            repo_path: repo.repo_path,
            kind: repo.kind.to_string(),
            dirty: repo.dirty,
            head_moved: repo.head_moved,
        })
        .collect()
}

/// `POST .../checkpoints/revert/preview` 200 body.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RestorePreviewOutcome {
    pub slice_ref: String,
    pub counts: RestorePreviewCounts,
    pub entries: Vec<RestorePreviewEntry>,
    /// `true` when `entries` was cut at [`MAX_PREVIEW_ENTRIES`].
    pub truncated: bool,
    /// Undeclared nested repos this revert touches.
    pub nested_repo_affected: Vec<NestedRepoAffectedView>,
}

/// One entry of the restore execution result.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RestoreExecuteEntry {
    pub path: String,
    /// `restored` / `deleted` / `failed` / `suspect`.
    pub outcome: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub reason: Option<String>,
}

/// Execution counts (suspects are listed separately on the response).
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RestoreExecuteCounts {
    pub restored: usize,
    pub deleted: usize,
    pub failed: usize,
}

/// `POST .../checkpoints/revert` 200 body.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RestoreExecuteOutcome {
    pub slice_ref: String,
    pub counts: RestoreExecuteCounts,
    pub entries: Vec<RestoreExecuteEntry>,
    pub duration_ms: u64,
    /// Executed paths that no longer match the target slice (concurrent write).
    pub suspects: Vec<String>,
    /// Undeclared nested repos this revert touched.
    pub nested_repo_affected: Vec<NestedRepoAffectedView>,
}

/// One blob read result; `content` is raw (text policy lives in the handler).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BlobOutcome {
    pub path: String,
    pub content: Vec<u8>,
}

/// `revert/preview` / `revert` failures mapped to 404 / 409 / 503.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum RestoreFailure {
    NotFound {
        detail: String,
    },
    TypeChangesUnacknowledged {
        paths: Vec<String>,
    },
    RestoreLocked,
    /// Dirty undeclared nested repos; `force` overrides.
    NestedRepoDirty {
        repos: Vec<String>,
    },
    /// Head-drifted repos missing from `acknowledgeNestedRepos`.
    NestedReposUnacknowledged {
        repos: Vec<String>,
    },
    Unavailable {
        reason: Cow<'static, str>,
        detail: String,
    },
}

/// Blob endpoint failures mapped to 400 / 404 / 413 / 503.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum BlobFailure {
    NotFound {
        detail: String,
    },
    Invalid {
        detail: String,
    },
    TooLarge {
        path: String,
        size: u64,
        max: u64,
    },
    Unavailable {
        reason: Cow<'static, str>,
        detail: String,
    },
}

/// `git-status` failures mapped to 400 / 503.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum GitStatusFailure {
    Validation {
        detail: String,
    },
    Unavailable {
        reason: Cow<'static, str>,
        detail: String,
    },
}
