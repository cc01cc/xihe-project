use super::*;

/// Result of [`write_blob`]. `deduped` tells the caller whether the content
/// was already present, so capture stats can count `blobs_new` vs
/// `blobs_dedup` without re-statting the object path.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BlobWriteOutcome {
    pub hash: String,
    pub deduped: bool,
}

/// Write a blob atomically and return its SHA-256. Existing content is left
/// untouched (content-addressed dedup). The temporary file lives under
/// `<store>/tmp/`, is fsynced, and only then renamed into `objects/`.
pub fn write_blob(store_root: &Path, raw: &[u8]) -> Result<BlobWriteOutcome, BlobError> {
    #[cfg(test)]
    use std::time::Instant;

    #[cfg(test)]
    let started = Instant::now();
    if raw.len() as u64 > MAX_BLOB_RAW_BYTES {
        return Err(BlobError::RawContentTooLarge {
            actual_len: raw.len() as u64,
            limit: MAX_BLOB_RAW_BYTES,
        });
    }
    let hash = blob_hash(raw);
    #[cfg(test)]
    record_blob_timing(0, started);
    let final_path = blob_path(store_root, &hash);
    if final_path.is_file() {
        return Ok(BlobWriteOutcome {
            hash,
            deduped: true,
        });
    }

    #[cfg(test)]
    let started = Instant::now();
    let encoded = encode_blob(raw)?;
    let tmp_dir = store_root.join("tmp");
    fs::create_dir_all(&tmp_dir).map_err(|source| io_error(&tmp_dir, source))?;
    if let Some(parent) = final_path.parent() {
        fs::create_dir_all(parent).map_err(|source| io_error(parent, source))?;
    }

    let mut tmp = tempfile::Builder::new()
        .prefix(".blob-")
        .tempfile_in(&tmp_dir)
        .map_err(|source| io_error(&tmp_dir, source))?;
    tmp.write_all(&encoded)
        .map_err(|source| io_error(tmp.path(), source))?;
    #[cfg(test)]
    record_blob_timing(1, started);

    #[cfg(test)]
    let started = Instant::now();
    tmp.as_file()
        .sync_all()
        .map_err(|source| io_error(tmp.path(), source))?;
    #[cfg(test)]
    record_blob_timing(2, started);

    #[cfg(test)]
    let started = Instant::now();
    tmp.persist(&final_path)
        .map_err(|error| io_error(&final_path, error.error))?;
    #[cfg(test)]
    record_blob_timing(3, started);
    Ok(BlobWriteOutcome {
        hash,
        deduped: false,
    })
}

#[cfg(test)]
pub(crate) static BLOB_WRITE_TIMING: [std::sync::atomic::AtomicU64; 4] = [
    std::sync::atomic::AtomicU64::new(0),
    std::sync::atomic::AtomicU64::new(0),
    std::sync::atomic::AtomicU64::new(0),
    std::sync::atomic::AtomicU64::new(0),
];

#[cfg(test)]
pub(crate) fn record_blob_timing(index: usize, started: std::time::Instant) {
    BLOB_WRITE_TIMING[index].fetch_add(
        started.elapsed().as_micros() as u64,
        std::sync::atomic::Ordering::Relaxed,
    );
}

#[cfg(test)]
pub(crate) fn reset_blob_timing() {
    for counter in &BLOB_WRITE_TIMING {
        counter.store(0, std::sync::atomic::Ordering::Relaxed);
    }
}
