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
pub(crate) fn sha256_hex_bytes(data: impl AsRef<[u8]>) -> String {
    use sha2::{Digest, Sha256};
    Sha256::digest(data.as_ref())
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect()
}

#[cfg(test)]
mod v8_crash;
