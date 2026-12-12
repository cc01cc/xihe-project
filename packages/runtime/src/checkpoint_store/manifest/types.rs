use super::*;

pub const MANIFEST_VERSION: u8 = 1;

#[derive(Debug, Clone, Copy, PartialEq, Eq, serde::Serialize)]
pub enum FileMode {
    Regular,
    Executable,
    Symlink,
}

impl FileMode {
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Regular => "100644",
            Self::Executable => "100755",
            Self::Symlink => "120000",
        }
    }

    pub(crate) fn parse(value: &str, path: &str) -> Result<Self, ManifestError> {
        match value {
            "100644" => Ok(Self::Regular),
            "100755" => Ok(Self::Executable),
            "120000" => Ok(Self::Symlink),
            _ => Err(ManifestError::InvalidMode {
                path: path.to_owned(),
                mode: value.to_owned(),
            }),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ManifestEntry {
    pub path: String,
    pub mode: FileMode,
    pub size: u64,
    pub blob_hash: String,
}

impl ManifestEntry {
    pub fn new(
        path: impl Into<String>,
        mode: FileMode,
        size: u64,
        blob_hash: impl Into<String>,
    ) -> Result<Self, ManifestError> {
        let path = path.into();
        let blob_hash = blob_hash.into();
        validate_path(&path)?;
        if !is_valid_blob_hash(&blob_hash) {
            return Err(ManifestError::InvalidBlobHash {
                path,
                hash: blob_hash,
            });
        }
        Ok(Self {
            path,
            mode,
            size,
            blob_hash,
        })
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Manifest {
    pub entries: Vec<ManifestEntry>,
    pub merkle_root: String,
    pub total_bytes: u64,
}

#[derive(Debug, Default, Clone, PartialEq, Eq)]
pub struct ManifestDiff {
    pub added: Vec<String>,
    pub removed: Vec<String>,
    pub modified: Vec<String>,
}

impl ManifestDiff {
    pub fn is_empty(&self) -> bool {
        self.added.is_empty() && self.removed.is_empty() && self.modified.is_empty()
    }
}

#[derive(Debug, thiserror::Error)]
pub enum ManifestError {
    #[error("manifest JSON is invalid: {reason}")]
    Json { reason: String },
    #[error("manifest version {version} is not supported (expected 1)")]
    UnsupportedVersion { version: u8 },
    #[error("manifest entry path {path:?} is invalid: {reason}")]
    InvalidPath { path: String, reason: String },
    #[error("manifest entry {path:?} has unsupported mode {mode:?}")]
    InvalidMode { path: String, mode: String },
    #[error("manifest entry {path:?} has invalid blob hash {hash:?}")]
    InvalidBlobHash { path: String, hash: String },
    #[error("manifest entries are not strictly sorted by path")]
    UnsortedEntries,
    #[error("manifest contains duplicate path {path:?}")]
    DuplicatePath { path: String },
    #[error("manifest total_bytes {declared} does not match sum {actual}")]
    TotalBytesMismatch { declared: u64, actual: u64 },
    #[error("manifest merkle_root {declared:?} does not match computed {actual:?}")]
    MerkleMismatch { declared: String, actual: String },
    #[error("manifest bytes are not canonical")]
    NonCanonical,
    #[error("manifest id mismatch: expected {expected}, got {actual}")]
    ManifestIdMismatch { expected: String, actual: String },
    #[error("manifest size sum overflows u64")]
    SizeOverflow,
    #[error("manifest JSON serialization failed: {reason}")]
    Serialize { reason: String },
}

/// Shared raw shape: field order is the canonical key order, and tuple entries
/// serialize as `[path, mode, size, blob_hash]`.
#[derive(Debug, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct RawManifest {
    pub(crate) v: u8,
    pub(crate) entries: Vec<(String, String, u64, String)>,
    pub(crate) merkle_root: String,
    pub(crate) total_bytes: u64,
}
