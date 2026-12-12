//! Store-backed capture path (`FORMAT.md` §5/§6).
//!
//! One capture = one root = one slice. The walker supplies paths/metadata,
//! blobs are content-addressed and deduplicated, the manifest is canonical
//! JSON, and the slice record is the sole visibility commit point. Captures are
//! serialized by the store lock; stat-cache hits reuse a previous blob hash and
//! skip both the file read and the blob write.

pub(crate) use std::collections::HashMap;
pub(crate) use std::fs;
pub(crate) use std::path::{Path, PathBuf};
pub(crate) use std::time::{Instant, SystemTime, UNIX_EPOCH};

pub(crate) use chrono::Utc;
pub(crate) use serde::{Deserialize, Serialize};

pub(crate) use super::blob::{MAX_BLOB_RAW_BYTES, write_blob};
pub(crate) use super::manifest::{FileMode, Manifest, ManifestEntry};
pub(crate) use super::store::{Store, StoreError};
pub(crate) use super::walk::{WalkEntry, WalkEntryKind, WalkIssue, WalkIssueKind, walk_workspace};
mod apis;
mod discover;
mod git_entries;
mod stat_cache;
mod types;
pub use apis::*;
pub(crate) use discover::*;
pub use git_entries::*;
pub(crate) use stat_cache::*;
pub use types::*;

#[cfg(test)]
mod tests;
