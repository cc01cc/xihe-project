//! Product full restore.
//!
//! Safety model: deletion candidates come only from the current store
//! tail manifest; modified files are preserved unless explicitly forced; deleted
//! files are quarantined; symlinks are rejected before any mutation.

pub(crate) use std::collections::BTreeSet;
pub(crate) use std::fs::{self, OpenOptions};
pub(crate) use std::io::Write;
pub(crate) use std::path::{Component, Path, PathBuf};
pub(crate) use std::time::{Instant, SystemTime, UNIX_EPOCH};

pub(crate) use serde_json::Value;

pub(crate) use super::blob::{BlobError, blob_hash, read_blob, stream_blob_to_writer};
pub(crate) use super::capture::{TailSlice, read_tail_manifest, tail_slice};
pub(crate) use super::manifest::{FileMode, Manifest, ManifestError};
pub(crate) use super::store::{Store, StoreError};
mod apply;
mod markers;
mod plan;
mod safety;
mod types;
pub use apply::*;
pub use markers::*;
pub use plan::*;
pub(crate) use safety::*;
pub use types::*;

#[cfg(test)]
mod tests;
