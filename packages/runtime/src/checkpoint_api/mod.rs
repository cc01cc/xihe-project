//! Run-checkpoint host API surface for the slice model (`spec/workspace/storage-checkpoint.md`).
//!
//! Wires the shadow-git engine ([`crate::checkpoint`]) into the frozen Runtime
//! HTTP contract:
//!
//! - `capture` is the single capture point (Run terminal + abnormal re-capture +
//!   C0 at materialization): the engine writes at most one slice per call, and a
//!   tree equal to the chain tail produces `noChange` without writing a ref;
//! - same-run re-captures are idempotent within one Runtime process through an
//!   in-memory `(workspace, run) → sliceRef` map; after a restart the map is empty
//!   and a replay of an unchanged workspace reports `noChange` against the chain
//!   tail instead (documented limitation of the in-memory record);
//! - retention GC (newest 50 slices + 30-day TTL per workspace) and the
//!   diagnostics projection (active capture/restore lock counts).
//!
//! The axum handlers in `main.rs` only map these outcomes to the frozen
//! Problem+JSON shapes; no control-plane or UI concept lives here.

pub(crate) use std::borrow::Cow;
pub(crate) use std::collections::HashMap;
pub(crate) use std::path::PathBuf;
pub(crate) use std::sync::{Mutex as StdMutex, PoisonError};

pub(crate) use serde::Serialize;
pub(crate) use tracing::{info, warn};

pub(crate) use crate::checkpoint::{
    CaptureOutcome, CheckpointError, CheckpointStorageMode, CleanupOutcome,
    DEFAULT_RETENTION_MAX_SLICES, DEFAULT_RETENTION_TTL_DAYS, NestedRepoPolicy, SHADOW_DIR_NAME,
    ShadowGit, validate_run_id, validate_workspace_id,
};
pub(crate) use crate::checkpoint_store::fsck::fsck_store;
pub(crate) use crate::checkpoint_store::preflight::{PreflightOptions, run_preflight};
pub(crate) use crate::checkpoint_store::reads::list_slices;
pub(crate) use crate::checkpoint_store::restore_full::restore_status;
pub(crate) use crate::checkpoint_store::store::{Store, StoreError};
mod consts;
mod helpers;
mod types;
pub use consts::*;
pub(crate) use helpers::*;
pub use types::*;
mod service_impl_a;
mod service_impl_b;
mod service_impl_c;

#[cfg(test)]
mod tests;
