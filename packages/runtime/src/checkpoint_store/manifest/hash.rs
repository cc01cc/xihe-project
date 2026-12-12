use super::*;

pub(crate) fn validate_path(path: &str) -> Result<(), ManifestError> {
    if path.is_empty() {
        return Err(ManifestError::InvalidPath {
            path: path.to_owned(),
            reason: "path is empty".into(),
        });
    }
    if path.starts_with('/') {
        return Err(ManifestError::InvalidPath {
            path: path.to_owned(),
            reason: "path must be relative".into(),
        });
    }
    if path.contains('\\') {
        return Err(ManifestError::InvalidPath {
            path: path.to_owned(),
            reason: "path must use '/' separators".into(),
        });
    }
    for segment in path.split('/') {
        if segment.is_empty() || segment == "." || segment == ".." {
            return Err(ManifestError::InvalidPath {
                path: path.to_owned(),
                reason: "path contains an empty, '.', or '..' segment".into(),
            });
        }
    }
    Ok(())
}

pub(crate) fn checked_total(entries: &[ManifestEntry]) -> Result<u64, ManifestError> {
    let mut total = 0u64;
    for entry in entries {
        total = total
            .checked_add(entry.size)
            .ok_or(ManifestError::SizeOverflow)?;
    }
    Ok(total)
}

pub(crate) fn to_hex(bytes: &[u8]) -> String {
    use std::fmt::Write;
    let mut out = String::with_capacity(bytes.len() * 2);
    for byte in bytes {
        write!(out, "{byte:02x}").expect("writing to String cannot fail");
    }
    out
}

pub(crate) fn sha256_hex(bytes: &[u8]) -> String {
    to_hex(&Sha256::digest(bytes))
}

pub(crate) fn leaf_hash(entry: &ManifestEntry) -> [u8; 32] {
    let mut hasher = Sha256::new();
    hasher.update([0u8]);
    hasher.update(entry.path.as_bytes());
    hasher.update([0u8]);
    hasher.update(entry.mode.as_str().as_bytes());
    hasher.update([0u8]);
    hasher.update(entry.size.to_string().as_bytes());
    hasher.update([0u8]);
    hasher.update(entry.blob_hash.as_bytes());
    hasher.finalize().into()
}

pub(crate) fn node_hash(left: &[u8; 32], right: &[u8; 32]) -> [u8; 32] {
    let mut hasher = Sha256::new();
    hasher.update([1u8]);
    hasher.update(left);
    hasher.update(right);
    hasher.finalize().into()
}

/// Empty-tree root is 32 zero bytes, i.e. 64 `0` characters.
pub fn empty_merkle_root() -> String {
    "0".repeat(64)
}

/// Merkle root over sorted entries. Odd nodes are promoted unchanged.
pub fn merkle_root(entries: &[ManifestEntry]) -> String {
    if entries.is_empty() {
        return empty_merkle_root();
    }
    let mut level: Vec<[u8; 32]> = entries.iter().map(leaf_hash).collect();
    while level.len() > 1 {
        let mut next = Vec::with_capacity(level.len().div_ceil(2));
        for pair in level.chunks(2) {
            next.push(match pair {
                [left, right] => node_hash(left, right),
                [only] => *only,
                _ => unreachable!("chunks(2) yields one or two elements"),
            });
        }
        level = next;
    }
    to_hex(&level[0])
}

pub(crate) fn entry_from_raw(
    path: String,
    mode: String,
    size: u64,
    blob_hash: String,
) -> Result<ManifestEntry, ManifestError> {
    validate_path(&path)?;
    let mode = FileMode::parse(&mode, &path)?;
    if !is_valid_blob_hash(&blob_hash) {
        return Err(ManifestError::InvalidBlobHash {
            path,
            hash: blob_hash,
        });
    }
    Ok(ManifestEntry {
        path,
        mode,
        size,
        blob_hash,
    })
}
