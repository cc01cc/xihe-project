use super::*;

/// Capture behavior for store callers. `exclude_opaque_nested` is used by the
/// store-mirror path: git `Opaque` records only a gitlink, so the store must
/// not add nested contents to entries; nested roots remain in slice metadata.
#[derive(Debug, Clone, Default)]
pub struct CaptureOptions {
    pub declared_roots: Vec<String>,
    pub exclude_opaque_nested: bool,
    /// Test-only crash hook: panic after N files have been hashed in this capture.
    #[cfg(test)]
    pub crash_after_files: Option<usize>,
    /// Test-only crash hook: panic after the manifest rename but before the slice
    /// record is committed, leaving an orphan manifest.
    #[cfg(test)]
    pub crash_before_slice_commit: bool,
}

/// Capture one root into the store. The caller decides which roots exist; this
/// function never combines roots into one slice.
#[allow(clippy::needless_update)]
pub fn capture_root(
    store: &Store,
    root: &Path,
    root_id: &str,
    run_id: Option<&str>,
    principal_id: Option<&str>,
) -> Result<CaptureResult, CaptureError> {
    capture_root_with_options(
        store,
        root,
        root_id,
        run_id,
        principal_id,
        &CaptureOptions::default(),
    )
}

/// Capture one root, excluding workspace-declared roots from `nested_roots`
/// (0639 multi-root semantics: a declared root owns its own slice chain).
#[allow(clippy::needless_update)]
#[cfg(test)]
pub fn capture_root_with_declared_roots(
    store: &Store,
    root: &Path,
    root_id: &str,
    run_id: Option<&str>,
    principal_id: Option<&str>,
    declared_roots: &[String],
) -> Result<CaptureResult, CaptureError> {
    capture_root_with_options(
        store,
        root,
        root_id,
        run_id,
        principal_id,
        &CaptureOptions {
            declared_roots: declared_roots.to_vec(),
            exclude_opaque_nested: false,
            ..CaptureOptions::default()
        },
    )
}

pub fn capture_root_with_options(
    store: &Store,
    root: &Path,
    root_id: &str,
    run_id: Option<&str>,
    principal_id: Option<&str>,
    options: &CaptureOptions,
) -> Result<CaptureResult, CaptureError> {
    let started = Instant::now();
    let lock_started = Instant::now();
    let _lock = store.lock_root(root_id)?;
    let lock_ms = lock_started.elapsed().as_millis() as u64;
    let walk_started = Instant::now();
    let walk = walk_workspace(root)?;
    let walk_ms = walk_started.elapsed().as_millis() as u64;
    if !walk.issues.is_empty() {
        return Err(CaptureError::WalkIssues(walk.issues));
    }
    let nested_started = Instant::now();
    let nested_roots = discover_nested_roots(root, &options.declared_roots)?;
    let nested_scan_ms = nested_started.elapsed().as_millis() as u64;
    let walk_entries: Vec<WalkEntry> = if options.exclude_opaque_nested {
        walk.entries
            .into_iter()
            .filter(|entry| {
                let under_nested = nested_roots.iter().any(|nested| {
                    entry.path == *nested || entry.path.starts_with(&format!("{nested}/"))
                });
                let under_declared = options.declared_roots.iter().any(|declared| {
                    entry.path == *declared || entry.path.starts_with(&format!("{declared}/"))
                });
                !under_nested && !under_declared
            })
            .collect()
    } else {
        walk.entries
    };
    let cache_started = Instant::now();
    let cache = read_cache(store, root_id)?;
    let cache_read_ms = cache_started.elapsed().as_millis() as u64;
    let tail_started = Instant::now();
    let tail = tail_slice(store, root_id)?;
    let tail_read_ms = tail_started.elapsed().as_millis() as u64;

    if let Some(tail) = &tail
        && let Some(hits) = fast_no_change(store, tail, &walk_entries, &cache)?
    {
        let manifest = read_tail_manifest(store, tail)?;
        return Ok(CaptureResult {
            slice_id: tail.id.clone(),
            manifest_id: tail.manifest.clone(),
            entry_count: manifest.entries.len(),
            total_bytes: manifest.total_bytes,
            cache_hits: hits,
            hashed_files: 0,
            no_change: true,
            duration_ms: started.elapsed().as_millis() as u64,
            walk_ms,
            blob_write_ms: 0,
            manifest_ms: 0,
            lock_ms,
            cache_read_ms,
            cache_write_ms: 0,
            slice_write_ms: 0,
            entries_ms: 0,
            nested_scan_ms,
            tail_read_ms,
            nested_roots,
            ..CaptureResult::default()
        });
    }

    let mut entries = Vec::with_capacity(walk_entries.len());
    let mut next_cache = HashMap::with_capacity(walk_entries.len());
    let mut blobs_new = 0;
    let mut blobs_dedup = 0;
    let mut cache_hits = 0;
    let mut hashed_files = 0;
    let mut total_bytes = 0u64;
    let mut blob_write_ms = 0u64;

    let entries_started = Instant::now();
    for walk_entry in &walk_entries {
        match walk_entry.kind {
            WalkEntryKind::File => {
                let metadata = file_metadata(&walk_entry.absolute_path)?;
                let size = metadata.len();
                if size > MAX_BLOB_RAW_BYTES {
                    return Err(CaptureError::TooLarge {
                        path: walk_entry.absolute_path.clone(),
                        size,
                        limit: MAX_BLOB_RAW_BYTES,
                    });
                }
                let mtime = mtime_ns(&metadata);
                let file_id = file_identity(&metadata, &walk_entry.absolute_path);
                let hash = match cache.get(&walk_entry.path) {
                    Some(cached) if cache_matches(cached, size, mtime, file_id.as_deref()) => {
                        cache_hits += 1;
                        cached.hash.clone()
                    }
                    _ => {
                        let bytes = read_file(&walk_entry.absolute_path)?;
                        if bytes.len() as u64 > MAX_BLOB_RAW_BYTES {
                            return Err(CaptureError::TooLarge {
                                path: walk_entry.absolute_path.clone(),
                                size: bytes.len() as u64,
                                limit: MAX_BLOB_RAW_BYTES,
                            });
                        }
                        hashed_files += 1;
                        let blob_started = Instant::now();
                        let outcome = write_blob(store.root(), &bytes)?;
                        blob_write_ms += blob_started.elapsed().as_millis() as u64;
                        #[cfg(test)]
                        if let Some(after_files) = options.crash_after_files
                            && hashed_files >= after_files
                        {
                            panic!("injected capture crash after {after_files} files");
                        }
                        if outcome.deduped {
                            blobs_dedup += 1;
                        } else {
                            blobs_new += 1;
                        }
                        outcome.hash
                    }
                };
                next_cache.insert(
                    walk_entry.path.clone(),
                    StatCacheEntry {
                        hash: hash.clone(),
                        size,
                        mtime_ns: mtime,
                        file_id,
                    },
                );
                total_bytes = total_bytes.saturating_add(size);
                entries.push(ManifestEntry::new(
                    walk_entry.path.clone(),
                    walk_entry.mode,
                    size,
                    hash,
                )?);
            }
            WalkEntryKind::Symlink => {
                let Some(target) = walk_entry.symlink_target.as_deref() else {
                    return Err(CaptureError::WalkIssues(vec![WalkIssue {
                        path: Some(walk_entry.path.clone()),
                        kind: WalkIssueKind::ReparseUnreadable,
                        message: "symlink entry has no target".into(),
                    }]));
                };
                let blob_started = Instant::now();
                let outcome = write_blob(store.root(), target.as_bytes())?;
                blob_write_ms += blob_started.elapsed().as_millis() as u64;
                if outcome.deduped {
                    blobs_dedup += 1;
                } else {
                    blobs_new += 1;
                }
                let size = target.len() as u64;
                total_bytes = total_bytes.saturating_add(size);
                entries.push(ManifestEntry::new(
                    walk_entry.path.clone(),
                    FileMode::Symlink,
                    size,
                    outcome.hash,
                )?);
            }
        }
    }

    let entries_ms = (entries_started.elapsed().as_millis() as u64).saturating_sub(blob_write_ms);

    let manifest_started = Instant::now();
    let manifest = Manifest::from_entries(entries)?;
    let manifest_bytes = manifest.canonical_bytes()?;
    let manifest_id = manifest.manifest_id()?;
    let manifest_ms = manifest_started.elapsed().as_millis() as u64;
    store.write_atomic(&store.manifest_path(&manifest_id), &manifest_bytes)?;

    let cache_write = || write_cache(store, root_id, next_cache.clone());
    let mut cache_write_ms = 0u64;
    if let Some(tail) = &tail
        && tail.manifest == manifest_id
    {
        let cache_started = Instant::now();
        if let Err(error) = cache_write() {
            tracing::warn!(root_id, %error, "checkpoint stat cache write failed");
        }
        cache_write_ms = cache_started.elapsed().as_millis() as u64;
        return Ok(CaptureResult {
            slice_id: tail.id.clone(),
            manifest_id,
            entry_count: manifest.entries.len(),
            total_bytes: manifest.total_bytes,
            blobs_new,
            blobs_dedup,
            cache_hits,
            hashed_files,
            no_change: true,
            duration_ms: started.elapsed().as_millis() as u64,
            walk_ms,
            blob_write_ms,
            manifest_ms,
            lock_ms,
            cache_read_ms,
            cache_write_ms,
            slice_write_ms: 0,
            entries_ms,
            nested_scan_ms,
            tail_read_ms,
            nested_roots,
        });
    }

    let captured_at = Utc::now();
    let captured_at_ms = now_ms();
    let slice_id = format!("{captured_at_ms:013}-{}", &manifest_id[..12]);
    let slice_path = store.slice_dir(root_id).join(format!("{slice_id}.json"));
    let (patterns, gitignore_files) = exclusion_patterns(root);
    let stats = serde_json::json!({
        "scanned_files": walk_entries.len(),
        "hashed_files": hashed_files,
        "hashed_bytes": manifest.total_bytes,
        "cache_hits": cache_hits,
        "blobs_new": blobs_new,
        "blobs_dedup": blobs_dedup,
        "reparse_skipped": [],
        "non_utf8_skipped": [],
        "suspects": [],
        "warnings": [],
        "duration_ms": started.elapsed().as_millis() as u64,
        "walk_ms": walk_ms,
        "blob_write_ms": blob_write_ms,
        "manifest_ms": manifest_ms,
        "lock_ms": lock_ms,
        "cache_read_ms": cache_read_ms,
        "cache_write_ms": cache_write_ms,
    });
    let slice = serde_json::json!({
        "v": 1,
        "id": slice_id,
        "parent": tail.as_ref().map(|tail| tail.id.clone()),
        "root_id": root_id,
        "run_id": run_id,
        "principal_id": principal_id,
        "captured_at_ms": captured_at_ms,
        "captured_at": captured_at.format("%Y-%m-%dT%H:%M:%S%.3fZ").to_string(),
        "manifest": manifest_id,
        "merkle_root": manifest.merkle_root,
        "entry_count": manifest.entries.len(),
        "total_bytes": manifest.total_bytes,
        "exclusion_patterns": patterns,
        "gitignore_files": gitignore_files,
        "nested_roots": nested_roots.clone(),
        "stats": stats,
        "state": "captured",
        "migrated_from": serde_json::Value::Null,
    });
    let slice_write_started = Instant::now();
    let slice_bytes =
        serde_json::to_vec(&slice).map_err(|error| CaptureError::Encode(error.to_string()))?;
    #[cfg(test)]
    if options.crash_before_slice_commit {
        panic!("injected capture crash before slice record commit");
    }
    store.write_atomic(&slice_path, &slice_bytes)?;
    let slice_write_ms = slice_write_started.elapsed().as_millis() as u64;
    let cache_started = Instant::now();
    if let Err(error) = cache_write() {
        tracing::warn!(root_id, %error, "checkpoint stat cache write failed");
    }
    cache_write_ms = cache_started.elapsed().as_millis() as u64;

    Ok(CaptureResult {
        slice_id,
        manifest_id,
        entry_count: manifest.entries.len(),
        total_bytes: manifest.total_bytes,
        blobs_new,
        blobs_dedup,
        cache_hits,
        hashed_files,
        no_change: false,
        duration_ms: started.elapsed().as_millis() as u64,
        walk_ms,
        blob_write_ms,
        manifest_ms,
        lock_ms,
        cache_read_ms,
        cache_write_ms,
        slice_write_ms,
        entries_ms,
        nested_scan_ms,
        tail_read_ms,
        nested_roots,
    })
}
