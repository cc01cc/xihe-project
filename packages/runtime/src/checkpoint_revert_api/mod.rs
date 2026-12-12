//! Slice model: restore + slice-blob + workspace-diff host API surface.
//!
//! Wires the restore engine ([`crate::checkpoint_revert`]) into the frozen Runtime
//! HTTP contract:
//!
//! - `revert/preview` is read-only: the git-native plan (restore/delete actions,
//!   type conflicts flagged, full counts) plus a bounded entry list with
//!   `truncated`; no lock is taken;
//! - `revert` executes per path, requires an explicit acknowledgement for every
//!   `type_conflict` path, fails fast with `CHECKPOINT_RESTORE_LOCKED` while
//!   another restore runs, and reports per-path outcomes plus the `suspects`
//!   written concurrently during the execution;
//! - `blob` serves one regular file of the slice tree as plain text (≤1 MiB);
//! - `git-status` projects the user repository's own porcelain status read-only
//!   (isolated env, no hooks) for the dual-diff separation
//!   (`spec/workspace/storage-checkpoint.md`);
//! - `git-diff` returns the user repository's own work-tree diff read-only
//!   (bounded patch, same isolated env) for the `git_diff` tool.
//!
//! The axum handlers in `main.rs` only map these outcomes to the frozen
//! Problem+JSON shapes; no control-plane or UI concept lives here.

pub(crate) use std::borrow::Cow;
pub(crate) use std::path::PathBuf;

pub(crate) use serde::Serialize;
pub(crate) use tracing::info;

pub(crate) use crate::checkpoint::CheckpointStorageMode;
pub(crate) use crate::checkpoint::{
    CheckpointError, WorkspaceGitDiff, WorkspaceGitLog, WorkspaceGitStatus, validate_workspace_id,
};
pub(crate) use crate::checkpoint_api::{
    CheckpointService, REASON_GIT_FAILED, REASON_WORKSPACE_UNKNOWN, unavailable_reason,
};
pub(crate) use crate::checkpoint_revert::{
    MAX_BLOB_BYTES, NestedRepoAffected, RestoreAction, RestoreEntryState, RestoreError,
    RestoreItemOutcome, RestoreItemResult, RestorePreview, RestoreResult, RestoreResultCounts,
};
pub(crate) use crate::checkpoint_store::blob::read_blob;
pub(crate) use crate::checkpoint_store::manifest::Manifest;
pub(crate) use crate::checkpoint_store::refs;
pub(crate) use crate::checkpoint_store::restore_full::{
    self, FullRestoreError, FullRestoreOptions, FullRestoreState,
};
pub(crate) use crate::checkpoint_store::store::Store;
mod project;
mod types;
pub(crate) use project::*;
pub use types::*;
mod service_impl_a;
mod service_impl_b;

#[cfg(test)]
mod tests;
