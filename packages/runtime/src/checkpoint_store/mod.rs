//! Checkpoint store v1 (PLAN-0653).
//!
//! The frozen on-disk contract lives in [`FORMAT.md`](FORMAT.md); implementation
//! modules must follow it. This module is introduced incrementally: M1 starts
//! with the blob codec/atomic write path and the manifest codec.

pub mod audit;
pub mod blob;
pub mod capture;
pub mod fsck;
pub mod gc;
pub mod manifest;
pub mod preflight;
pub mod reads;
pub mod refs;
pub mod restore;
pub mod restore_full;
pub mod store;
pub mod walk;

/// Lowercase SHA-256 hex. `sha2` 0.11 returns a `hybrid-array` that no longer
/// implements `LowerHex`, so hash-hex formatting goes through this helper.
pub fn sha256_hex_bytes(data: impl AsRef<[u8]>) -> String {
    use sha2::{Digest, Sha256};
    sha256_hex_digest(Sha256::digest(data.as_ref()))
}

/// Lowercase hex of an **already computed** SHA-256 digest (the value returned
/// by `Digest::finalize`/`Digest::digest`).
///
/// `finalize()` already produced the digest, so its bytes must be hex-encoded,
/// not hashed again. Passing them to [`sha256_hex_bytes`] hashes the digest a
/// second time and silently yields `sha256(sha256(content))` (task-1135).
pub fn sha256_hex_digest(digest: impl AsRef<[u8]>) -> String {
    digest
        .as_ref()
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect()
}

#[cfg(test)]
mod v8_crash;
