use super::*;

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

/// Structured host-git capability result; the probe never panics.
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
    /// The explicit declared root this slice was captured from. There is no
    /// implied primary root; the value is the caller's selected `rootId`.
    /// `#[serde(default)]` lets a reader accept payloads that omit the field.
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
    /// Every nested repository this capture discovered: the staged gitlink
    /// candidates regardless of policy (flattened, opaque, or
    /// declared-root-excluded), depth-ascending (parents before children).
    /// Internal wire only — the control plane warms its TTL cache from this and
    /// never persists it. `skip_serializing_if` keeps an empty list out of the
    /// JSON, so fixtures with no nested repository stay byte-identical.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub nested_repos: Vec<String>,
    /// Slice ref this capture was compared against / created on top of.
    pub predecessor: Option<String>,
}

/// Result of one internal git-path capture: the public outcome plus the
/// staged tree and the ref target so a self-mode backup can record them.
pub(crate) struct GitPathCapture {
    pub(crate) outcome: CaptureOutcome,
    pub(crate) tree: String,
    pub(crate) ref_target_commit: Option<String>,
}

/// Migration report: one root's shadow slice refs -> store sidecars.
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

/// Result of one explicit shadow-repository cleanup.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CleanupOutcome {
    /// `true` when a shadow repository existed and was removed.
    pub removed: bool,
    /// Bytes deleted across shadow repositories and store sidecars. Runtime logs
    /// this diagnostic; it is deliberately not part of the HTTP wire.
    #[serde(skip)]
    pub bytes_freed: u64,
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
/// This is the "待提交" side of the dual-diff separation: the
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
/// tree against its index.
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

/// `GET .../git-log` body: newest-first commit window of the user repository.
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

/// Stable git facts only (branch + short HEAD); no dirty list.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct WorkspaceGitFacts {
    pub is_repository: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub branch: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub head: Option<String>,
}

pub(crate) struct GitOutput {
    pub(crate) status: ExitStatus,
    pub(crate) stdout: Vec<u8>,
    pub(crate) stderr: Vec<u8>,
}

#[derive(Default)]
pub(crate) struct ProbeCache {
    pub(crate) capability: Option<GitCapability>,
    pub(crate) checked_at: Option<Instant>,
}

/// Guard for one short engine lock (capture or restore); keeps the diagnostics
/// counters accurate on every exit path, panics included.
pub struct LockGuard {
    pub(crate) _guard: tokio::sync::OwnedMutexGuard<()>,
    pub(crate) counter: Arc<AtomicUsize>,
}

impl Drop for LockGuard {
    fn drop(&mut self) {
        self.counter.fetch_sub(1, Ordering::SeqCst);
    }
}

/// Short-lived scratch files (temp index / dynamic excludes) removed on drop.
pub(crate) struct ScratchFiles {
    pub(crate) paths: Vec<PathBuf>,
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
    pub(crate) host_root: PathBuf,
    pub(crate) git_binary: String,
    pub(crate) locks: StdMutex<HashMap<String, Arc<tokio::sync::Mutex<()>>>>,
    /// Per-workspace effective work-tree overrides. Handlers refresh these from
    /// the validated `ExecutionSpec`/materialized instance path before each
    /// operation, so a direct-attach workspace whose `hostPath` is not
    /// `<hostRoot>/<workspaceId>` captures and restores the real directory.
    /// An empty map falls back to `<hostRoot>/<workspaceId>`.
    pub(crate) work_tree_overrides: StdMutex<HashMap<String, PathBuf>>,
    /// Ordered declared roots (`(root_id, host_path)`) per workspace, registered
    /// by the same seam that refreshes the work tree. Capture uses them to route
    /// to the requested root and to keep a parent root's slice from flattening a
    /// nested declared root, which has its own shadow repo.
    pub(crate) declared_roots: StdMutex<HashMap<String, Vec<(String, String)>>>,
    pub(crate) git_tree_cache: StdMutex<HashMap<String, CachedGitTree>>,
    pub(crate) active_capture_locks: Arc<AtomicUsize>,
    pub(crate) active_restore_locks: Arc<AtomicUsize>,
    pub(crate) probe_cache: StdMutex<ProbeCache>,
    pub(crate) max_untracked_file_bytes: u64,
    pub(crate) nested_repo_policy: NestedRepoPolicy,
    pub(crate) checkpoint_storage: CheckpointStorageMode,
    pub(crate) store: Option<Store>,
    pub(crate) store_failures: Arc<AtomicU64>,
    /// Best-effort shadow backup failures after a successful store capture.
    /// Never blocks the store result; surfaced in diagnostics.
    pub(crate) shadow_backup_failures: Arc<AtomicU64>,
    pub(crate) call_timeout: Duration,
}
