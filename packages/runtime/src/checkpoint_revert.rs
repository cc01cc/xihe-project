//! PLAN-0338 slice model: restore execution engine.
//!
//! Restore = "go back to the target slice" (spec `slice-model.md` §4):
//!
//! - the plan is git-native: stage the current workspace into a short-lived temp
//!   index (`add -A`, so excluded paths never enter the tree and are therefore
//!   never touched), then `git diff --name-status <sliceTree> <currentTree>` gives
//!   `M`/`D` → restore and `A` → delete;
//! - type changes (file ↔ directory, file ↔ symlink) are reported as
//!   `type_conflict` and are only executed after an explicit acknowledgement;
//! - execution: deletes first (fs unlink + empty-dir prune), then restores in
//!   **batched** `git checkout <sliceCommit> -- :(literal)<path>...` chunks
//!   (PLAN-0358; per-path fallback on chunk failure); failures are reported
//!   per path and never abort the remaining plan;
//! - no attribution and no content-conflict skipping: every difference to the
//!   target slice is a restore target. The restore lock is held for the execution
//!   only (a second concurrent restore fails fast with
//!   [`RestoreError::RestoreLocked`]); workspace writes stay allowed, so each
//!   restored/deleted path is re-checked against the slice afterwards and reported
//!   as `suspect` when a concurrent write won the race;
//! - no rollback/audit refs are written (the CP slice projection is the durable
//!   record).
//!
//! Blob reads for the slice detail endpoint live here too ([`ShadowGit::slice_blob`]).
//! HTTP wiring lives in [`crate::checkpoint_revert_api`].

use std::collections::HashSet;
use std::path::{Component, Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Instant;

use serde::Serialize;
use thiserror::Error;
use tracing::{debug, info, warn};

use crate::checkpoint::{
    CheckpointError, ExcludeProfile, ScratchFiles, ShadowGit, parse_slice_ref,
    scratch_excludes_path, scratch_index_path, validate_workspace_id,
};

/// Frozen type-conflict reason code (spec §5).
pub const TYPE_CHANGE_REASON: &str = "TYPE_CHANGE";

/// Max paths per batched `git checkout` (Windows argv headroom; PLAN-0358).
const RESTORE_CHECKOUT_CHUNK: usize = 64;

/// `Unavailable` reason for a missing or failing host git.
pub const RESTORE_REASON_GIT_UNAVAILABLE: &str = "GIT_UNAVAILABLE";
/// `Unavailable` reason for a host git below the frozen minimum version.
pub const RESTORE_REASON_GIT_TOO_OLD: &str = "GIT_TOO_OLD";
/// `Unavailable` reason for an unknown workspace directory.
pub const RESTORE_REASON_WORKSPACE_UNKNOWN: &str = "WORKSPACE_UNKNOWN";

/// Blob read cap for the slice blob endpoint (plain-text previews only).
pub const MAX_BLOB_BYTES: u64 = 1024 * 1024;

/// Maximum pathspec entries per `git diff` call (command-line size safety).
const PATHSPEC_CHUNK: usize = 128;

static SCRATCH_COUNTER: AtomicU64 = AtomicU64::new(0);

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
    /// PLAN-0641 M3 (T4.3): undeclared nested repos this restore touches.
    pub nested_repo_affected: Vec<NestedRepoAffected>,
}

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
    /// PLAN-0641 M3 (T4.3): undeclared nested repos this restore touched.
    pub nested_repo_affected: Vec<NestedRepoAffected>,
}

/// One blob read out of a slice tree (plain-text preview payload).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SliceBlob {
    pub path: String,
    pub content: Vec<u8>,
}

/// PLAN-0641 M3 (T4.1): one undeclared nested repository touched by a restore plan.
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

/// Result of one nested-repo probe (T4.1). `git_calls` is the zero-cost short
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

    /// PLAN-0641 M3 T4.2: an undeclared nested repo has uncommitted changes —
    /// restoring would overwrite them permanently (scenario b). `force` passes.
    #[error("nested repositories have uncommitted changes: {}", repos.join(", "))]
    NestedRepoDirty { repos: Vec<String> },

    /// PLAN-0641 M3 T4.2: clean repos whose content will differ from their HEAD
    /// after the restore (scenario c) must be listed in `acknowledgeNestedRepos`.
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

type Result<T> = std::result::Result<T, RestoreError>;

/// One atomic restore plan entry.
#[derive(Debug, Clone, PartialEq, Eq)]
struct PlannedEntry {
    path: String,
    action: RestoreAction,
    state: RestoreEntryState,
    reason: Option<String>,
}

/// Shadow/worktree/env resolution shared by every restore read.
struct RestoreContext {
    shadow: PathBuf,
    work_tree: PathBuf,
    env: Vec<(String, String)>,
    /// PLAN-0641 M5 T6.1: restore planning stages the current tree through the same
    /// per-root exclusion profile capture used, or a declared root's slice would show
    /// its noise files as diff entries.
    exclude_profile: ExcludeProfile,
}

/// One resolved target slice.
struct SliceTarget {
    slice_ref: String,
    commit: String,
    tree: String,
}

/// One resolved `git ls-tree -l` entry reduced to what a blob read needs.
struct TreeEntry {
    oid: String,
    size: u64,
}

/// Per-call scratch `GIT_INDEX_FILE`; removed on drop (never the user index).
struct ScratchIndex {
    path: PathBuf,
}

impl ScratchIndex {
    fn create(shadow: &Path) -> Self {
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

mod engine;

/// `(restore, delete, type_conflict)` over the full plan; `restore`/`delete`
/// count by action (type conflicts included), `type_conflict` by state.
fn preview_counts(entries: &[RestorePreviewEntry]) -> RestorePreviewCounts {
    let mut counts = RestorePreviewCounts::default();
    for entry in entries {
        match entry.action {
            RestoreAction::Restore => counts.restore += 1,
            RestoreAction::Delete => counts.delete += 1,
        }
        if entry.state == RestoreEntryState::TypeConflict {
            counts.type_conflict += 1;
        }
    }
    counts
}

fn result_counts(results: &[RestoreItemResult]) -> RestoreResultCounts {
    let mut counts = RestoreResultCounts::default();
    for result in results {
        match result.outcome {
            RestoreItemOutcome::Restored => counts.restored += 1,
            RestoreItemOutcome::Deleted => counts.deleted += 1,
            RestoreItemOutcome::Failed | RestoreItemOutcome::Suspect => {}
        }
        if result.outcome == RestoreItemOutcome::Failed {
            counts.failed += 1;
        }
    }
    counts
}

/// Every `TypeConflict` entry must be acknowledged by exact path; the ack list may
/// arrive with Windows separators or a `./` prefix.
fn ensure_type_changes_acknowledged(
    planned: &[PlannedEntry],
    acknowledge_type_changes: &[String],
) -> Result<()> {
    let acknowledged: HashSet<String> = acknowledge_type_changes
        .iter()
        .map(|path| normalize_ack_path(path))
        .collect();
    let mut unacknowledged = Vec::new();
    for entry in planned {
        if entry.state == RestoreEntryState::TypeConflict && !acknowledged.contains(&entry.path) {
            unacknowledged.push(entry.path.clone());
        }
    }
    if unacknowledged.is_empty() {
        Ok(())
    } else {
        Err(RestoreError::TypeChangesUnacknowledged {
            paths: unacknowledged,
        })
    }
}

fn normalize_ack_path(path: &str) -> String {
    let trimmed = path.trim().replace('\\', "/");
    trimmed.strip_prefix("./").unwrap_or(&trimmed).to_string()
}

/// `true` when any ancestor of `path` exists and is not a directory (a file
/// blocking a slice directory is a file ↔ directory type change).
async fn ancestor_is_not_a_directory(work_tree: &Path, path: &str) -> bool {
    let mut current = work_tree.to_path_buf();
    let mut segments = path.split('/').peekable();
    while let Some(segment) = segments.next() {
        if segments.peek().is_none() {
            break;
        }
        current.push(segment);
        match tokio::fs::symlink_metadata(&current).await {
            Ok(metadata) => {
                if !metadata.is_dir() {
                    return true;
                }
            }
            Err(_) => return false,
        }
    }
    false
}

/// Remove the file's parent directories bottom-up while they are empty; the first
/// directory that cannot be removed (non-empty, permission, workspace root) stops
/// the walk. Never removes the workspace root itself.
async fn prune_empty_dirs(work_tree: &Path, relative_file: &str) {
    let Some(parent) = Path::new(relative_file).parent() else {
        return;
    };
    let mut current = work_tree.to_path_buf();
    for component in parent.components() {
        current.push(component.as_os_str());
    }
    while current != work_tree && current.starts_with(work_tree) {
        if tokio::fs::remove_dir(&current).await.is_err() {
            return;
        }
        if !current.pop() {
            return;
        }
    }
}

/// Reject absolute paths, drive prefixes, backslashes, empty segments and `.`/`..`
/// before any fs or pathspec use (defence in depth: paths come from the shadow diff,
/// which never emits them).
fn validate_relative_path(path: &str) -> std::result::Result<(), String> {
    if path.is_empty() {
        return Err("empty restore path rejected".to_string());
    }
    if path.contains('\\') {
        return Err(format!("backslash in restore path rejected: {path:?}"));
    }
    let candidate = Path::new(path);
    if candidate.is_absolute() {
        return Err(format!("absolute restore path rejected: {path}"));
    }
    for segment in path.split('/') {
        if segment.is_empty() || segment == "." || segment == ".." {
            return Err(format!(
                "non-normal path segment {segment:?} rejected in restore path {path:?}"
            ));
        }
    }
    for component in candidate.components() {
        if !matches!(component, Component::Normal(_)) {
            return Err(format!(
                "non-normal path component {component:?} rejected in restore path {path:?}"
            ));
        }
    }
    Ok(())
}

/// Workspace-relative join without validation (diff-sourced paths only).
fn worktree_path(work_tree: &Path, relative: &str) -> PathBuf {
    work_tree.join(relative.replace('/', std::path::MAIN_SEPARATOR_STR))
}

fn join_worktree_path(work_tree: &Path, relative: &str) -> std::result::Result<PathBuf, String> {
    validate_relative_path(relative)?;
    Ok(work_tree.join(Path::new(relative)))
}

/// `:(literal)` disables glob interpretation so `[`, `*` or spaces in a path cannot
/// widen a pathspec.
fn literal_pathspec(path: &str) -> String {
    format!(":(literal){path}")
}

/// Parse the single `git ls-tree -l -z <commit> -- :(literal)<path>` record.
///
/// A missing record is [`RestoreError::PathNotFound`]; a record whose listed path
/// is not the requested one (a directory pathspec expands to its children) or
/// whose entry is not a regular file (tree, symlink, gitlink) is
/// [`RestoreError::InvalidRequest`].
fn parse_tree_entry(listing: &[u8], path: &str) -> Result<TreeEntry> {
    let field = listing
        .split(|byte| *byte == 0)
        .find(|field| !field.is_empty());
    let Some(field) = field else {
        return Err(RestoreError::PathNotFound {
            path: path.to_string(),
        });
    };
    // Entry format: `<mode> <type> <oid> <size>\t<path>` (size is `-` for trees).
    let Some(tab) = field.iter().position(|byte| *byte == b'\t') else {
        return Err(RestoreError::InvalidRequest {
            detail: format!("unparsable tree entry for {path}"),
        });
    };
    let (header, listed_path) = (&field[..tab], &field[tab + 1..]);
    if listed_path != path.as_bytes() {
        return Err(RestoreError::InvalidRequest {
            detail: format!("{path} is not a file in the slice tree"),
        });
    }
    let header = String::from_utf8_lossy(header);
    let mut parts = header.split_whitespace();
    let mode = parts.next().unwrap_or_default();
    let kind = parts.next().unwrap_or_default();
    let oid = parts.next().unwrap_or_default().to_string();
    if kind != "blob" || !(mode == "100644" || mode == "100755") {
        return Err(RestoreError::InvalidRequest {
            detail: format!("unsupported tree entry ({mode} {kind}) at {path}"),
        });
    }
    let size = parts
        .next()
        .and_then(|value| value.parse::<u64>().ok())
        .ok_or_else(|| RestoreError::InvalidRequest {
            detail: format!("missing blob size for {path}"),
        })?;
    Ok(TreeEntry { oid, size })
}

fn git_unavailable_reason(version: &Option<String>) -> &'static str {
    if version.is_some() {
        RESTORE_REASON_GIT_TOO_OLD
    } else {
        RESTORE_REASON_GIT_UNAVAILABLE
    }
}

fn restore_git_failure(error: CheckpointError) -> RestoreError {
    match error {
        CheckpointError::GitUnavailable(detail) => RestoreError::Unavailable {
            reason: RESTORE_REASON_GIT_UNAVAILABLE,
            detail,
        },
        CheckpointError::WorkspaceMissing(detail) => RestoreError::Unavailable {
            reason: RESTORE_REASON_WORKSPACE_UNKNOWN,
            detail,
        },
        other => RestoreError::Failed(other.to_string()),
    }
}

fn normalize_for_message(path: &Path) -> String {
    path.to_string_lossy().replace('\\', "/")
}

#[cfg(test)]
mod tests {
    include!("checkpoint_revert/tests_restore.rs");
}
