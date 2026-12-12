//! Slice model: restore execution engine.
//!
//! Restore takes a workspace back to the target slice (`spec/workspace/storage-checkpoint.md`):
//!
//! - the plan is git-native: stage the current workspace into a short-lived temp
//!   index (`add -A`, so excluded paths never enter the tree and are therefore
//!   never touched), then `git diff --name-status <sliceTree> <currentTree>` gives
//!   `M`/`D` → restore and `A` → delete;
//! - type changes (file ↔ directory, file ↔ symlink) are reported as
//!   `type_conflict` and are only executed after an explicit acknowledgement;
//! - execution: deletes first (fs unlink + empty-dir prune), then restores in
//!   **batched** `git checkout <sliceCommit> -- :(literal)<path>...` chunks
//!   (per-path fallback on chunk failure); failures are reported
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
//! Blob reads ([`ShadowGit::slice_blob`]) live here; HTTP wiring in [`crate::checkpoint_revert_api`].

pub(crate) use std::collections::HashSet;
pub(crate) use std::path::{Component, Path, PathBuf};
pub(crate) use std::sync::atomic::{AtomicU64, Ordering};
pub(crate) use std::time::Instant;

pub(crate) use serde::Serialize;
pub(crate) use thiserror::Error;
pub(crate) use tracing::{debug, info, warn};

pub(crate) use crate::checkpoint::{
    CheckpointError, ExcludeProfile, ScratchFiles, ShadowGit, parse_slice_ref,
    scratch_excludes_path, scratch_index_path, validate_workspace_id,
};
mod helpers;
mod types_a;
mod types_b;
pub(crate) use helpers::*;
pub use types_a::*;
pub use types_b::*;

mod engine;

#[cfg(test)]
mod tests {
    include!("tests_restore.rs");
    include!("tests_restore_b.rs");
}
