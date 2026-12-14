use super::*;

/// Directory under `hostRoot` that holds all shadow repositories.
pub const SHADOW_DIR_NAME: &str = ".xihe-shadow";

/// Minimum usable host git version; older binaries fail the capability probe.
pub const MIN_GIT_VERSION: (u32, u32) = (2, 20);

/// Ref namespace of checkpoint slices: `refs/xihe/slices/<epochMs>-<hash>`.
pub const SLICE_REF_PREFIX: &str = "refs/xihe/slices/";

/// Default retention: keep the newest N slices per workspace.
pub const DEFAULT_RETENTION_MAX_SLICES: usize = 50;

/// Default retention: delete slices older than this.
pub const DEFAULT_RETENTION_TTL_DAYS: u64 = 30;

/// Default size cap for untracked files entering the snapshot.
pub const DEFAULT_MAX_UNTRACKED_FILE_BYTES: u64 = 10 * 1024 * 1024;

/// Checkpoint storage selector. `Self_` is the product default (selected by
/// `XIHE_CHECKPOINT_STORAGE` in `http/checkpoint_env.rs`): the checkpoint store
/// is the primary path and the git shadow is a best-effort backup. `Git` is the
/// explicit-only mode that keeps the shadow repository as the single store and
/// never opens or creates a checkpoint store.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CheckpointStorageMode {
    Git,
    Self_,
}

impl CheckpointStorageMode {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Git => "git",
            Self::Self_ => "self",
        }
    }

    pub fn parse(value: &str) -> std::result::Result<Self, String> {
        match value.trim().to_ascii_lowercase().as_str() {
            "git" => Ok(Self::Git),
            "self" => Ok(Self::Self_),
            other => Err(format!(
                "invalid checkpoint storage {other:?}; expected git|self"
            )),
        }
    }
}

/// Capture context shared by the git-fed store mirror helpers.
pub(crate) struct StoreMirrorContext<'a> {
    pub(crate) workspace_id: &'a str,
    pub(crate) root_id: &'a str,
    pub(crate) run_id: &'a str,
    pub(crate) actor: &'a str,
    pub(crate) work_tree: &'a Path,
    pub(crate) git_tree: &'a str,
    pub(crate) previous_tree: Option<&'a str>,
    pub(crate) changed_paths: Option<&'a HashSet<String>>,
    pub(crate) git_ref: Option<&'a str>,
    pub(crate) env: &'a [(String, String)],
    pub(crate) git_ms: u64,
}

#[derive(Debug, Clone)]
pub(crate) struct CachedGitTree {
    pub(crate) tree: String,
    pub(crate) entries: Vec<GitTreeEntry>,
    pub(crate) nested_roots: Vec<String>,
}

pub(crate) fn parse_git_tree_output(output: &[u8]) -> (Vec<GitTreeEntry>, Vec<String>) {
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

/// Safety excludes: credential material and Runtime infrastructure. Always
/// excluded on **every** root — declaring a child root must not make credentials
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

/// Every declared root uses the same safety table; build-output noise is not a
/// hidden second profile. Each root's own `.gitignore` remains authoritative for
/// its products.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ExcludeProfile {
    AllRoots,
}

impl ExcludeProfile {
    /// The static patterns this profile applies, in the frozen order (safety first).
    pub fn patterns(self) -> impl Iterator<Item = &'static str> {
        SAFETY_EXCLUDE_PATTERNS.iter().copied()
    }
}

pub(crate) const BOOTSTRAP_MARKER: &str = ".xihe-bootstrapped";

/// Persisted index with a valid stat cache, seeded into the next scratch index
/// so `add -A` skips re-hashing unchanged files.
pub(crate) const LAST_INDEX_NAME: &str = "last-index";

pub(crate) const PROBE_RETRY_BACKOFF: Duration = Duration::from_secs(60);

pub(crate) const PROBE_TIMEOUT: Duration = Duration::from_secs(15);

pub(crate) const GIT_CALL_TIMEOUT: Duration = Duration::from_secs(120);

/// `git_diff` patch cap (256 KiB): larger patches are cut on a UTF-8 character
/// boundary and flagged `truncated`; never silently dropped.
pub(crate) const GIT_DIFF_PATCH_CAP: usize = 256 * 1024;

/// `git_log` window: default page size and hard upper bound. `truncated: true`
/// only means "more commits matched than `limit`", never "this is the whole
/// repository history".
pub const GIT_LOG_DEFAULT_LIMIT: usize = 20;

pub(crate) const GIT_LOG_MAX_LIMIT: usize = 200;

pub(crate) const MAX_RUN_ID_LEN: usize = 128;

pub(crate) const MAX_DYNAMIC_EXCLUDES: usize = 4096;

pub(crate) const LOCK_MAP_PRUNE_THRESHOLD: usize = 1024;

/// Nested-repository capture policy (default `Flatten`).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum NestedRepoPolicy {
    /// File-level flatten (default): each nested repository's files are staged as
    /// ordinary blobs in the parent slice, so their contents are captured and
    /// restorable per file. Any `.git` entry (directory or `gitdir:` pointer) is
    /// skipped and never enters the shadow object store.
    Flatten,
    /// Record nested repositories as opaque gitlinks whose contents are neither
    /// captured nor restorable.
    Opaque,
    /// Opt-in hard limit: refuse the capture when any nested repository is
    /// present, with an explicit degraded reason (never silent).
    Reject,
}
