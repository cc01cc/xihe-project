use super::*;

impl Manifest {
    /// Writer path: accepts any order, sorts, validates, and computes the
    /// derived fields. The result's [`Self::canonical_bytes`] is deterministic.
    pub fn from_entries(mut entries: Vec<ManifestEntry>) -> Result<Self, ManifestError> {
        entries.sort_by(|left, right| left.path.as_bytes().cmp(right.path.as_bytes()));
        for (index, entry) in entries.iter().enumerate() {
            validate_path(&entry.path)?;
            if !is_valid_blob_hash(&entry.blob_hash) {
                return Err(ManifestError::InvalidBlobHash {
                    path: entry.path.clone(),
                    hash: entry.blob_hash.clone(),
                });
            }
            if index > 0 && entries[index - 1].path == entry.path {
                return Err(ManifestError::DuplicatePath {
                    path: entry.path.clone(),
                });
            }
        }
        let total_bytes = checked_total(&entries)?;
        let merkle_root = merkle_root(&entries);
        Ok(Self {
            entries,
            merkle_root,
            total_bytes,
        })
    }

    pub(crate) fn to_raw(&self) -> RawManifest {
        RawManifest {
            v: MANIFEST_VERSION,
            entries: self
                .entries
                .iter()
                .map(|entry| {
                    (
                        entry.path.clone(),
                        entry.mode.as_str().to_owned(),
                        entry.size,
                        entry.blob_hash.clone(),
                    )
                })
                .collect(),
            merkle_root: self.merkle_root.clone(),
            total_bytes: self.total_bytes,
        }
    }

    /// Compact, fixed-key-order JSON without trailing newline.
    pub fn canonical_bytes(&self) -> Result<Vec<u8>, ManifestError> {
        serde_json::to_vec(&self.to_raw()).map_err(|error| ManifestError::Serialize {
            reason: error.to_string(),
        })
    }

    /// `SHA-256(canonical bytes)`, lowercase hex.
    pub fn manifest_id(&self) -> Result<String, ManifestError> {
        Ok(sha256_hex(&self.canonical_bytes()?))
    }

    /// Strict reader: JSON shape, version, paths/modes/hashes, sorted/unique
    /// order, total bytes, merkle root, and canonical byte representation.
    pub fn parse(bytes: &[u8]) -> Result<Self, ManifestError> {
        let raw: RawManifest =
            serde_json::from_slice(bytes).map_err(|error| ManifestError::Json {
                reason: error.to_string(),
            })?;
        if raw.v != MANIFEST_VERSION {
            return Err(ManifestError::UnsupportedVersion { version: raw.v });
        }

        let mut entries = Vec::with_capacity(raw.entries.len());
        for (path, mode, size, blob_hash) in raw.entries {
            entries.push(entry_from_raw(path, mode, size, blob_hash)?);
        }

        for pair in entries.windows(2) {
            let left = pair[0].path.as_bytes();
            let right = pair[1].path.as_bytes();
            if left == right {
                return Err(ManifestError::DuplicatePath {
                    path: pair[0].path.clone(),
                });
            }
            if left > right {
                return Err(ManifestError::UnsortedEntries);
            }
        }

        let actual_total = checked_total(&entries)?;
        if actual_total != raw.total_bytes {
            return Err(ManifestError::TotalBytesMismatch {
                declared: raw.total_bytes,
                actual: actual_total,
            });
        }
        let manifest = Self {
            entries,
            merkle_root: raw.merkle_root,
            total_bytes: raw.total_bytes,
        };
        let actual_merkle = merkle_root(&manifest.entries);
        if actual_merkle != manifest.merkle_root {
            return Err(ManifestError::MerkleMismatch {
                declared: manifest.merkle_root.clone(),
                actual: actual_merkle,
            });
        }

        let canonical = manifest.canonical_bytes()?;
        if canonical.as_slice() != bytes {
            return Err(ManifestError::NonCanonical);
        }
        Ok(manifest)
    }

    /// Parse and verify the content-addressed file name (`SHA-256(bytes)`).
    pub fn parse_verified(bytes: &[u8], expected_id: &str) -> Result<Self, ManifestError> {
        let manifest = Self::parse(bytes)?;
        let actual = manifest.manifest_id()?;
        if actual != expected_id {
            return Err(ManifestError::ManifestIdMismatch {
                expected: expected_id.to_owned(),
                actual,
            });
        }
        Ok(manifest)
    }

    /// Path-set diff: added/removed by path, modified by any of
    /// `(mode, size, blob_hash)`. Inputs are sorted by construction.
    pub fn diff(&self, other: &Self) -> ManifestDiff {
        let mut diff = ManifestDiff::default();
        let mut left = 0usize;
        let mut right = 0usize;
        while left < self.entries.len() && right < other.entries.len() {
            let left_entry = &self.entries[left];
            let right_entry = &other.entries[right];
            match left_entry.path.as_bytes().cmp(right_entry.path.as_bytes()) {
                std::cmp::Ordering::Less => {
                    diff.removed.push(left_entry.path.clone());
                    left += 1;
                }
                std::cmp::Ordering::Greater => {
                    diff.added.push(right_entry.path.clone());
                    right += 1;
                }
                std::cmp::Ordering::Equal => {
                    if left_entry.mode != right_entry.mode
                        || left_entry.size != right_entry.size
                        || left_entry.blob_hash != right_entry.blob_hash
                    {
                        diff.modified.push(left_entry.path.clone());
                    }
                    left += 1;
                    right += 1;
                }
            }
        }
        diff.removed
            .extend(self.entries[left..].iter().map(|entry| entry.path.clone()));
        diff.added.extend(
            other.entries[right..]
                .iter()
                .map(|entry| entry.path.clone()),
        );
        diff
    }
}
