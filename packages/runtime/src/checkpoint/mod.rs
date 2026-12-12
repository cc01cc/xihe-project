//! Host-side shadow-git checkpoint engine (slice model, `spec/workspace/storage-checkpoint.md`).
//!
//! Operating model:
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
pub(crate) use std::collections::BTreeMap;
pub(crate) use std::collections::{HashMap, HashSet};
pub(crate) use std::path::{Path, PathBuf};
pub(crate) use std::process::{ExitStatus, Stdio};
pub(crate) use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering};
pub(crate) use std::sync::{Arc, Mutex as StdMutex, PoisonError};
pub(crate) use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

pub(crate) use serde::Serialize;
pub(crate) use thiserror::Error;
pub(crate) use tokio::process::Command;
pub(crate) use tracing::{debug, info, warn};

pub(crate) use crate::checkpoint_store::audit::{self, DualPendingRecord};
#[cfg(test)]
pub(crate) use crate::checkpoint_store::audit::{AuditFinding, AuditReport};
pub(crate) use crate::checkpoint_store::capture::{
    CaptureOptions, CaptureResult, GitTreeEntry, capture_from_git_entries,
    capture_root_with_options, read_tail_manifest, tail_slice,
};
pub(crate) use crate::checkpoint_store::manifest::{FileMode, Manifest};
pub(crate) use crate::checkpoint_store::refs::{self, RefRecord};
pub(crate) use crate::checkpoint_store::store::{Store, StoreError};
pub(crate) use crate::checkpoint_store::walk::{WalkEntryKind, walk_workspace};
pub(crate) use crate::error::RuntimeError;
pub(crate) use crate::nested_repo_kind::{
    NestedRepoItem, classify as classify_nested_path, has_git_marker, sort_items_depth_ascending,
};
pub(crate) use crate::storage;
mod types_a;
mod types_b;
pub use types_a::*;
pub use types_b::*;

mod capture;

mod engine;

mod facts;

mod gc;

mod init;

mod paths;

mod store;

// The submodules above hold the implementation. These re-exports keep every
// `crate::checkpoint::*` call site, the private helpers used by the sibling impl
// blocks, and `checkpoint::tests` reachable without touching consumer modules.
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

    fn declare_workspace_root(engine: &ShadowGit, workspace_id: &str) {
        let work_tree = engine.work_tree(workspace_id).expect("workspace work tree");
        engine.set_declared_roots(
            workspace_id,
            vec![(
                workspace_id.to_string(),
                work_tree.to_string_lossy().into_owned(),
            )],
        );
    }

    include!("tests_engine.rs");
    include!("tests_engine_b.rs");
    include!("tests_store.rs");
    include!("tests_store_b.rs");
}
