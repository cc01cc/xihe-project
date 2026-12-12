//! Manifest codec, merkle root, and path-set diff (`FORMAT.md` §4).
//!
//! The manifest is the canonical, content-addressed description of one slice's
//! file set. Writers sort entries by UTF-8 path bytes and emit compact JSON
//! with a fixed key order; readers reject anything that is not canonical,
//! sorted, unique, and internally consistent. That strictness is what makes
//! `manifest_id = SHA-256(canonical bytes)` usable as an object name.

pub(crate) use serde::{Deserialize, Serialize};
pub(crate) use sha2::{Digest, Sha256};

pub(crate) use super::blob::is_valid_blob_hash;
mod hash;
mod impls;
mod types;
pub use hash::*;
pub use types::*;

#[cfg(test)]
mod tests;
