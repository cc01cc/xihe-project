//! Host-side shadow-git checkpoint engine (PLAN-0338 slice model).
//!
//! Operating model (spec `slice-model.md`):
//!
//! - the shadow repository lives at `<hostRoot>/.xihe-shadow/<workspaceId>.git`,
//!   outside the workspace and never bind-mounted into the sandbox;
//! - `GIT_DIR` is the shadow and `core.worktree` points at `<hostRoot>/<workspaceId>`,
//!   so the user's own `.git` is never read or written;
//! - every git call runs with an isolated environment (`GIT_CONFIG_GLOBAL` /
//!   `GIT_CONFIG_SYSTEM` pointed at the OS null device, `--no-optional-locks`) and a
//!   short-lived `GIT_INDEX_FILE`, so no user config, hook or lock is involved;
//! - one slice per capture: `add -A` → `write-tree` → `commit-tree` (no parent) →
//!   `refs/xihe/slices/<capturedAtEpochMs>-<commitHash>`; a capture whose tree equals
//!   the chain tail writes no ref at all (`noChange`); the predecessor of a slice is
//!   the lexicographically newest pre-existing slice ref;
//! - captures serialize per workspace through a short capture lock
//!   ([`ShadowGit::lock_capture`]); restore execution uses a separate restore lock
//!   ([`ShadowGit::try_lock_restore`]), so concurrent workspace writes stay allowed.
//!
//! Restore execution lives in [`crate::checkpoint_revert`]; this module owns the
//! primitives it consumes (isolated env, scratch index/excludes, git plumbing).

#[cfg(test)]
use std::collections::BTreeMap;
use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};
use std::process::{ExitStatus, Stdio};
use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex as StdMutex, PoisonError};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use serde::Serialize;
use thiserror::Error;
use tokio::process::Command;
use tracing::{debug, info, warn};

use crate::checkpoint_store::audit::{self, DualPendingRecord};
#[cfg(test)]
use crate::checkpoint_store::audit::{AuditFinding, AuditReport};
use crate::checkpoint_store::capture::{
    CaptureOptions, CaptureResult, GitTreeEntry, capture_from_git_entries,
    capture_root_with_options, read_tail_manifest, tail_slice,
};
use crate::checkpoint_store::manifest::{FileMode, Manifest};
use crate::checkpoint_store::refs::{self, RefRecord};
use crate::checkpoint_store::store::{Store, StoreError};
use crate::checkpoint_store::walk::{WalkEntryKind, walk_workspace};
use crate::error::RuntimeError;
use crate::nested_repo_kind::{
    NestedRepoItem, classify as classify_nested_path, has_git_marker, sort_items_depth_ascending,
};
use crate::storage;

/// Directory under `hostRoot` that holds all shadow repositories.
pub const SHADOW_DIR_NAME: &str = ".xihe-shadow";

/// Minimum usable host git version (spec §6.0).
pub const MIN_GIT_VERSION: (u32, u32) = (2, 20);

/// Ref namespace of checkpoint slices: `refs/xihe/slices/<epochMs>-<hash>`.
pub const SLICE_REF_PREFIX: &str = "refs/xihe/slices/";

/// Default retention: keep the newest N slices per workspace (decision #10).
pub const DEFAULT_RETENTION_MAX_SLICES: usize = 50;

/// Default retention: delete slices older than this (decision #10).
pub const DEFAULT_RETENTION_TTL_DAYS: u64 = 30;

/// Default size cap for untracked files entering the snapshot (decision #14).
pub const DEFAULT_MAX_UNTRACKED_FILE_BYTES: u64 = 10 * 1024 * 1024;

/// P1 checkpoint storage selector (D53-05). `Git` is the default and performs
/// no store access; `Dual` writes the store after the authoritative git slice.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum CheckpointStorageMode {
    #[default]
    Git,
    Dual,
    Self_,
}

impl CheckpointStorageMode {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Git => "git",
            Self::Dual => "dual",
            Self::Self_ => "self",
        }
    }

    pub fn parse(value: &str) -> std::result::Result<Self, String> {
        match value.trim().to_ascii_lowercase().as_str() {
            "git" => Ok(Self::Git),
            "dual" => Ok(Self::Dual),
            "self" => Ok(Self::Self_),
            other => Err(format!(
                "invalid checkpoint storage {other:?}; expected git|dual|self"
            )),
        }
    }
}

/// Capture context shared by the dual-write and consistency helpers.
struct DualWriteContext<'a> {
    workspace_id: &'a str,
    root_id: &'a str,
    run_id: &'a str,
    actor: &'a str,
    work_tree: &'a Path,
    git_tree: &'a str,
    previous_tree: Option<&'a str>,
    changed_paths: Option<&'a HashSet<String>>,
    git_ref: Option<&'a str>,
    env: &'a [(String, String)],
    git_ms: u64,
}

#[derive(Debug, Clone)]
struct CachedGitTree {
    tree: String,
    entries: Vec<GitTreeEntry>,
    nested_roots: Vec<String>,
}

fn parse_git_tree_output(output: &[u8]) -> (Vec<GitTreeEntry>, Vec<String>) {
    let mut entries = Vec::new();
    let mut nested_roots = Vec::new();
    for record in output.split(|byte| *byte == 0) {
        if record.is_empty() {
            continue;
        }
        let Some(tab) = record.iter().position(|byte| *byte == b'\t') else {
            continue;
        };
        let header = String::from_utf8_lossy(&record[..tab]);
        let path = String::from_utf8_lossy(&record[tab + 1..]).replace('\\', "/");
        let mut fields = header.split_whitespace();
        let mode = fields.next().unwrap_or_default();
        let kind = fields.next().unwrap_or_default();
        let oid = fields.next().unwrap_or_default().to_owned();
        let size = fields.next().unwrap_or_default();
        if kind == "commit" {
            nested_roots.push(path);
            continue;
        }
        if kind != "blob" {
            continue;
        }
        let mode = match mode {
            "100644" => FileMode::Regular,
            "100755" => FileMode::Executable,
            "120000" => FileMode::Symlink,
            _ => continue,
        };
        let Ok(size) = size.parse::<u64>() else {
            continue;
        };
        entries.push(GitTreeEntry {
            path,
            mode,
            size,
            oid,
        });
    }
    (entries, nested_roots)
}

/// B3 safety class (PLAN-0641 M5 T6.1): credential material and Runtime infrastructure.
/// Always excluded on **every** root — declaring a child root must not make credentials
/// (or the shadow/store machinery itself) capturable.
pub const SAFETY_EXCLUDE_PATTERNS: &[&str] = &[
    "*.pem",
    "*.key",
    "*.p12",
    ".npmrc",
    ".netrc",
    "id_rsa*",
    ".env",
    ".xihe-sentinel",
    ".xihe-probe-writable",
    ".xihe-container-runtime.log",
    ".xihe-container-runtime.pid",
    ".xihe-bridge-*.pid",
    ".xihe-shadow/",
    ".xihe-store/",
    ".xhs-restore-inprogress",
    ".xhs-restore-trash/",
];

/// B3 noise class (PLAN-0641 M5 T6.1): generated output. Kept on the primary root (the
/// historical decision-#14 table); a declared root is an independent repository, so its
/// products are judged by **that root's own `.gitignore`** instead of XH's global guess.
pub const NOISE_EXCLUDE_PATTERNS: &[&str] =
    &["node_modules/", "dist/", "build/", ".cache/", ".tmp/"];

/// PLAN-0641 M5 T6.1/T6.2 (B3=(a) graded default): which static-exclusion class one root
/// takes. Derived from root identity only — no env var, no config switch (T6.2).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ExcludeProfile {
    /// Root[0]: keeps both classes (pre-M5 behaviour unchanged).
    PrimaryRoot,
    /// Any declared root: safety class only.
    DeclaredRoot,
}

impl ExcludeProfile {
    /// Default derivation (T6.2): `root_id == workspaceId` is the primary root; every other
    /// routable root is declared. No call site can opt out of the grading.
    pub fn for_root(workspace_id: &str, root_id: &str) -> Self {
        if root_id == workspace_id {
            Self::PrimaryRoot
        } else {
            Self::DeclaredRoot
        }
    }

    /// The static patterns this profile applies, in the frozen order (safety first).
    pub fn patterns(self) -> impl Iterator<Item = &'static str> {
        let noise: &[&'static str] = match self {
            Self::PrimaryRoot => NOISE_EXCLUDE_PATTERNS,
            Self::DeclaredRoot => &[],
        };
        SAFETY_EXCLUDE_PATTERNS.iter().chain(noise.iter()).copied()
    }
}

const BOOTSTRAP_MARKER: &str = ".xihe-bootstrapped";

/// Persisted index with valid stat cache (PLAN-0358): seeded into the next
/// scratch index so `add -A` skips re-hashing unchanged files.
const LAST_INDEX_NAME: &str = "last-index";
const PROBE_RETRY_BACKOFF: Duration = Duration::from_secs(60);
const PROBE_TIMEOUT: Duration = Duration::from_secs(15);
const GIT_CALL_TIMEOUT: Duration = Duration::from_secs(120);
/// G8 `git_diff` patch cap (256 KiB, PLAN-0686): larger patches are cut on a
/// UTF-8 character boundary and flagged `truncated`; never silently dropped.
const GIT_DIFF_PATCH_CAP: usize = 256 * 1024;
/// G8 `git_log` window (PLAN-0686): default page size and hard upper bound.
/// `truncated: true` only means "more commits matched than `limit`", never
/// "this is the whole repository history".
pub const GIT_LOG_DEFAULT_LIMIT: usize = 20;
const GIT_LOG_MAX_LIMIT: usize = 200;
const MAX_RUN_ID_LEN: usize = 128;
const MAX_DYNAMIC_EXCLUDES: usize = 4096;
const LOCK_MAP_PRUNE_THRESHOLD: usize = 1024;

/// Nested-repository capture policy (PLAN-0361; default `Flatten`).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum NestedRepoPolicy {
    /// L1 file-level flatten (default, PLAN-0361): each nested repository's files
    /// are staged as ordinary blobs in the parent slice, so their contents are
    /// captured and restorable per file. Any `.git` entry (directory or `gitdir:`
    /// pointer) is skipped and never enters the shadow object store.
    Flatten,
    /// Legacy (PLAN-0338): record nested repositories as opaque gitlinks whose
    /// contents are neither captured nor restorable.
    Opaque,
    /// Opt-in hard limit: refuse the capture when any nested repository is
    /// present, with an explicit degraded reason (never silent).
    Reject,
}

impl NestedRepoPolicy {
    /// Wire/diagnostics token (`flatten` / `opaque` / `reject`).
    pub fn as_str(self) -> &'static str {
        match self {
            NestedRepoPolicy::Flatten => "flatten",
            NestedRepoPolicy::Opaque => "opaque",
            NestedRepoPolicy::Reject => "reject",
        }
    }
}

#[derive(Debug, Error)]
pub enum CheckpointError {
    #[error("host git is unavailable for checkpointing: {0}")]
    GitUnavailable(String),

    #[error("invalid {kind} {value:?}: {detail}")]
    InvalidIdentifier {
        kind: &'static str,
        value: String,
        detail: String,
    },

    #[error("workspace directory does not exist: {0}")]
    WorkspaceMissing(String),

    #[error("git command failed [{command}]: {detail}")]
    GitCommand { command: String, detail: String },

    #[error("checkpoint io error: {0}")]
    Io(#[from] std::io::Error),

    #[error("nested repositories present and the hard limit is enabled: {paths:?}")]
    NestedRepoLimit { paths: Vec<String> },

    #[error("self-mode store capture failed: {detail}")]
    StoreCaptureFailed { detail: String },

    /// Fail-closed store/self adapter failure with an open-set reason token.
    /// Known values use `STORE_*`/`SELF_*`; unknown values are carried through
    /// unchanged (never normalized to `GIT_FAILED`).
    #[error("checkpoint store failure [{reason}]: {detail}")]
    StoreFailure { reason: String, detail: String },

    #[error("checkpoint cleanup rejected: a capture or restore owns workspace {0}")]
    CleanupBusy(String),
}

impl From<CheckpointError> for RuntimeError {
    fn from(error: CheckpointError) -> Self {
        match error {
            CheckpointError::Io(io) => RuntimeError::Io(io),
            other => RuntimeError::Command(other.to_string()),
        }
    }
}

pub type Result<T> = std::result::Result<T, CheckpointError>;

/// Structured host-git capability result (spec §6.0; never panics).
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct GitCapability {
    pub available: bool,
    pub version: Option<String>,
    pub detail: String,
}

/// One entry of a checkpoint change set (`git diff --name-status`).
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct ChangedFile {
    /// Raw git status, e.g. `M`, `A`, `D`; the first character is the class.
    pub status: String,
    /// Workspace-relative path with forward slashes.
    pub path: String,
    /// Source path of a rename/copy; rename detection is disabled on the wire
    /// path, so this stays `None` for captures and is omitted from the JSON.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub old_path: Option<String>,
}

/// One checkpoint slice ref: `refs/xihe/slices/<epochMs>-<hash>`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct SliceRef {
    /// Full ref name.
    pub name: String,
    /// Capture time in Unix milliseconds (parsed out of the leaf).
    pub epoch_ms: i64,
    /// Full commit hash of the slice.
    pub commit: String,
}

/// Result of one capture. Serialized verbatim as the frozen HTTP body.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CaptureOutcome {
    pub run_id: String,
    /// PLAN-0639 M7 (VM11): the root this slice was captured from. Equals
    /// `workspaceId` for the primary root (primary-root invariant), so a
    /// single-root body is unchanged; `#[serde(default)]` keeps old readers and
    /// pre-M7 fixtures deserializing.
    #[serde(default)]
    pub root_id: String,
    /// `true` when the captured tree equals the chain tail: no ref was written.
    pub no_change: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub slice_ref: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub commit: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub captured_at: Option<String>,
    /// `captured` or `abnormal-captured`.
    pub state: String,
    pub changed_files: Vec<ChangedFile>,
    /// Sub-directories recorded as opaque gitlinks (mode 160000); their contents
    /// are not captured and cannot be restored.
    pub opaque_nested_repos: Vec<String>,
    /// PLAN-0641 T2.1 (D41-24): every nested repository this capture discovered —
    /// the staged gitlink candidates regardless of policy (flattened, opaque, or
    /// declared-root-excluded), depth-ascending (parents before children).
    /// Internal wire only (contract-draft F1): CP warms its TTL cache from this
    /// and never persists it — zero durable migration. `skip_serializing_if`
    /// keeps pre-M1 readers and fixtures byte-identical when nothing is found.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub nested_repos: Vec<String>,
    /// Slice ref this capture was compared against / created on top of.
    pub predecessor: Option<String>,
}

/// Result of one internal git-path capture: the public outcome plus the
/// staged tree and the ref target so a self-mode backup can record them.
struct GitPathCapture {
    outcome: CaptureOutcome,
    tree: String,
    ref_target_commit: Option<String>,
}

/// T3.1 migration report: one root's shadow slice refs -> store sidecars.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct MigrationReport {
    pub root_id: String,
    pub total_refs: usize,
    pub migrated: usize,
    pub skipped_existing: usize,
    pub failed: usize,
    pub errors: Vec<String>,
}

/// Retention result (counts slices; abnormal slices participate equally).
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RetentionReport {
    /// Slice ref names deleted oldest-first.
    pub deleted_slices: Vec<String>,
    /// Slices kept by this sweep.
    pub kept: usize,
    pub gc_ran: bool,
}

/// Result of one explicit shadow-repository cleanup (frozen plan B).
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CleanupOutcome {
    /// `true` when a shadow repository existed and was removed.
    pub removed: bool,
}

/// One entry of the user repository's porcelain status (`GET .../git-status`).
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct GitStatusEntry {
    /// Raw two-character porcelain code (`" M"`, `"??"`, `"R "`), unmodified.
    pub status: String,
    /// Workspace-relative path with forward slashes.
    pub path: String,
}

/// `GET .../git-status` body: the user repository's own pending changes.
///
/// This is the "待提交" side of the dual-diff separation (spec §6.4 / S4): the
/// shadow slice change set and the user repository status are two independent
/// projections and must never be mixed.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct WorkspaceGitStatus {
    /// `false` when the workspace root has no user `.git` (non-Git workspaces work).
    pub is_repository: bool,
    pub entries: Vec<GitStatusEntry>,
}

/// `GET .../git-diff` body: read-only unified diff of the user repository's work
/// tree against its index (G8 `git_diff` v1, PLAN-0686).
///
/// `patch_bytes` is the untruncated raw byte length; `patch` is capped at
/// [`GIT_DIFF_PATCH_CAP`] on a UTF-8 character boundary with `truncated: true`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct WorkspaceGitDiff {
    /// `false` when the workspace root has no user `.git` marker (non-Git workspaces work).
    pub is_repository: bool,
    pub patch: String,
    pub truncated: bool,
    pub patch_bytes: u64,
}

/// `GET .../git-log` body: newest-first commit window of the user repository
/// (G8 `git_log` v1, PLAN-0686).
///
/// `truncated: true` means more commits matched the query than `limit` returned;
/// it says nothing about the rest of the repository history.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct WorkspaceGitLog {
    /// `false` when the workspace root has no user `.git` marker (non-Git workspaces work).
    pub is_repository: bool,
    pub entries: Vec<GitLogEntry>,
    pub truncated: bool,
}

/// One commit row of [`WorkspaceGitLog`]; human fields are control-char sanitised.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct GitLogEntry {
    pub hash: String,
    pub short_hash: String,
    pub author: String,
    pub committed_at: String,
    pub subject: String,
}

/// PLAN-0340 L1b git half: stable facts only (branch + short HEAD), no dirty.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct WorkspaceGitFacts {
    pub is_repository: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub branch: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub head: Option<String>,
}

struct GitOutput {
    status: ExitStatus,
    stdout: Vec<u8>,
    stderr: Vec<u8>,
}

#[derive(Default)]
struct ProbeCache {
    capability: Option<GitCapability>,
    checked_at: Option<Instant>,
}

/// Guard for one short engine lock (capture or restore); keeps the diagnostics
/// counters accurate on every exit path, panics included.
pub struct LockGuard {
    _guard: tokio::sync::OwnedMutexGuard<()>,
    counter: Arc<AtomicUsize>,
}

impl Drop for LockGuard {
    fn drop(&mut self) {
        self.counter.fetch_sub(1, Ordering::SeqCst);
    }
}

/// Short-lived scratch files (temp index / dynamic excludes) removed on drop.
pub(crate) struct ScratchFiles {
    paths: Vec<PathBuf>,
}

impl ScratchFiles {
    pub(crate) fn new(paths: Vec<PathBuf>) -> Self {
        Self { paths }
    }
}

impl Drop for ScratchFiles {
    fn drop(&mut self) {
        for path in &self.paths {
            if let Err(error) = std::fs::remove_file(path)
                && error.kind() != std::io::ErrorKind::NotFound
            {
                debug!(
                    path = %path.display(),
                    %error,
                    "failed to remove shadow checkpoint scratch file"
                );
            }
        }
    }
}

/// Shadow-git checkpoint engine for one host root.
///
/// All operations serialize per workspace through an in-process mutex map:
/// capture locks use the plain workspace key, restore locks a `#restore` suffix
/// so a restore never blocks workspace writes (and vice versa).
pub struct ShadowGit {
    host_root: PathBuf,
    git_binary: String,
    locks: StdMutex<HashMap<String, Arc<tokio::sync::Mutex<()>>>>,
    /// PLAN-0470 (decision #17): per-workspace effective work-tree overrides.
    /// Handlers refresh these from the validated `ExecutionSpec`/materialized
    /// instance path before each operation, so direct-attach workspaces whose
    /// `hostPath` is not `<hostRoot>/<workspaceId>` capture/restore the real
    /// directory. Empty map falls back to the legacy `<hostRoot>/<workspaceId>`.
    work_tree_overrides: StdMutex<HashMap<String, PathBuf>>,
    /// PLAN-0639 M7 (VM13): ordered declared roots (`(root_id, host_path)`) per
    /// workspace, registered by the same seam that refreshes the work tree.
    /// Capture uses them to (a) route to the requested root and (b) keep a parent
    /// root's slice from flattening/overwriting a nested declared root, which is
    /// captured by its own shadow repo (D39-5b①).
    declared_roots: StdMutex<HashMap<String, Vec<(String, String)>>>,
    git_tree_cache: StdMutex<HashMap<String, CachedGitTree>>,
    active_capture_locks: Arc<AtomicUsize>,
    active_restore_locks: Arc<AtomicUsize>,
    probe_cache: StdMutex<ProbeCache>,
    max_untracked_file_bytes: u64,
    nested_repo_policy: NestedRepoPolicy,
    checkpoint_storage: CheckpointStorageMode,
    store: Option<Store>,
    store_failures: Arc<AtomicU64>,
    /// P3 T2.5: best-effort shadow backup failures after a successful store
    /// capture. Never blocks the store result; surfaced in diagnostics.
    shadow_backup_failures: Arc<AtomicU64>,
    pub(crate) call_timeout: Duration,
}

mod capture;
mod engine;
mod facts;
mod gc;
mod init;
mod paths;
mod store;

// task-1263: the implementation now lives in the submodules above. These imports keep every
// `crate::checkpoint::*` call site, the private helpers used by the sibling impl blocks and
// `checkpoint::tests` reachable without touching any consumer file.
use paths::{
    absolute_for_git, absolutize_host_root_lossy, bounded_git_diff_patch, normalize_path_for_git,
    normalize_user_git_paths, null_device, parse_git_log_entries, parse_git_version,
    parse_name_status_z, parse_nested_dir_records, parse_porcelain_status_z, parse_slice_refs,
    parse_staged_gitlinks, platform_env, resolve_user_git_dir, restore_lock_key, rfc3339_ms,
    slice_message, validate_git_log_limit, validate_git_log_range, wall_clock_ms,
};
pub(crate) use paths::{
    gitignore_literal, parse_slice_ref, scratch_excludes_path, scratch_index_path,
};
pub use paths::{validate_run_id, validate_workspace_id};

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::TempDir;

    include!("checkpoint/tests_engine.rs");
    include!("checkpoint/tests_store.rs");
}
