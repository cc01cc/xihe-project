use super::*;

pub fn gc(store: &Store, options: &GcOptions) -> Result<GcReport, GcError> {
    let _gc_lock = store.lock_gc().map_err(|error| match error {
        StoreError::Busy { .. } => GcError::Busy,
        other => GcError::Store(other),
    })?;
    let _root_leases: Vec<_> = store.lock_all_roots().map_err(|error| match error {
        StoreError::Busy { .. } => GcError::Busy,
        other => GcError::Store(other),
    })?;
    let now = now_ms();
    let grace_ms = options.grace_seconds.saturating_mul(1000);
    let (referenced, manifest_count) = collect_references(store)?;
    let mut candidates = Vec::new();
    let mut skipped_grace = 0usize;
    for (hash, path) in list_blobs(store)? {
        if referenced.contains(&hash) {
            continue;
        }
        let metadata = fs::symlink_metadata(&path)?;
        let mtime = metadata.modified().ok();
        let mtime_ms = mtime
            .and_then(|time| time.duration_since(UNIX_EPOCH).ok())
            .map(|duration| duration.as_millis() as u64)
            .unwrap_or(now);
        if now.saturating_sub(mtime_ms) < grace_ms {
            skipped_grace += 1;
            continue;
        }
        candidates.push(GcCandidate {
            hash,
            path: path.display().to_string(),
            size: metadata.len(),
            mtime_ms,
        });
    }
    // Recover candidates from any incomplete planned journal, then re-apply the
    // reference/grace filters. This is how a crash after planning is continued.
    let mut recovered_journals = 0usize;
    let gc_dir = store.root().join("gc");
    if gc_dir.is_dir() {
        for entry in fs::read_dir(&gc_dir)? {
            let entry = entry?;
            let path = entry.path();
            if path.extension().is_none_or(|ext| ext != "json") {
                continue;
            }
            let Ok(value) = serde_json::from_slice::<GcJournal>(&fs::read(&path)?) else {
                continue;
            };
            if value.phase == "completed" {
                continue;
            }
            recovered_journals += 1;
            for candidate in value.candidates {
                if referenced.contains(&candidate.hash) {
                    continue;
                }
                if !Path::new(&candidate.path).exists() {
                    continue;
                }
                if !candidates.iter().any(|item| item.hash == candidate.hash) {
                    candidates.push(candidate);
                }
            }
        }
    }
    candidates.sort_by(|left, right| left.hash.cmp(&right.hash));
    let candidate_bytes = candidates.iter().map(|item| item.size).sum();
    let mut report = GcReport {
        dry_run: !options.repair,
        grace_seconds: options.grace_seconds,
        referenced_manifests: manifest_count,
        referenced_blobs: referenced.len(),
        candidates: candidates.len(),
        candidate_bytes,
        skipped_grace,
        recovered_journals,
        ..GcReport::default()
    };
    if !options.repair || candidates.is_empty() {
        return Ok(report);
    }

    let journal_path = gc_dir.join(format!("{now}-gc.json"));
    let planned = GcJournal {
        v: 1,
        phase: "planned".into(),
        created_at_ms: now,
        grace_seconds: options.grace_seconds,
        referenced_blobs: referenced.len(),
        candidates: candidates.clone(),
    };
    write_journal(store, &journal_path, &planned)?;
    report.journal_path = Some(journal_path.display().to_string());
    #[cfg(test)]
    if options.crash_after_plan {
        return Err(GcError::InjectedCrash);
    }

    let mut deleted_hashes = BTreeSet::new();
    for candidate in &candidates {
        let path = Path::new(&candidate.path);
        match fs::remove_file(path) {
            Ok(()) => {
                report.deleted += 1;
                report.bytes_freed = report.bytes_freed.saturating_add(candidate.size);
                deleted_hashes.insert(candidate.hash.clone());
                #[cfg(test)]
                if let Some(after_deletes) = options.crash_after_deletes
                    && report.deleted >= after_deletes
                {
                    panic!("injected GC crash after {after_deletes} deletes");
                }
            }
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
            Err(error) => {
                // Leave the journal planned; the error tells the operator which
                // object failed, and a retry re-checks existence.
                return Err(GcError::Io(error));
            }
        }
    }
    report.cache_entries_removed = clean_cache_entries(store, &deleted_hashes)?;
    let completed = GcJournal {
        phase: "completed".into(),
        ..planned
    };
    write_journal(store, &journal_path, &completed)?;
    Ok(report)
}

pub(crate) fn collect_references(store: &Store) -> Result<(BTreeSet<String>, usize), GcError> {
    let mut manifests = BTreeMap::<String, ()>::new();
    let slices_dir = store.root().join("slices");
    if slices_dir.is_dir() {
        for root in fs::read_dir(&slices_dir)? {
            let root = root?;
            if !root.file_type()?.is_dir() {
                continue;
            }
            for entry in fs::read_dir(root.path())? {
                let path = entry?.path();
                if path.extension().is_none_or(|ext| ext != "json") {
                    continue;
                }
                let value: serde_json::Value =
                    serde_json::from_slice(&fs::read(&path)?).map_err(|error| {
                        GcError::ReferenceCorrupt(format!("{}: {error}", path.display()))
                    })?;
                let manifest = value
                    .get("manifest")
                    .and_then(|value| value.as_str())
                    .ok_or_else(|| {
                        GcError::ReferenceCorrupt(format!("{} missing manifest", path.display()))
                    })?;
                manifests.insert(manifest.to_owned(), ());
            }
        }
    }
    let refs_dir = store.root().join("index").join("refs");
    if refs_dir.is_dir() {
        for root in fs::read_dir(&refs_dir)? {
            let root = root?;
            if !root.file_type()?.is_dir() {
                continue;
            }
            for entry in fs::read_dir(root.path())? {
                let path = entry?.path();
                if path.extension().is_none_or(|ext| ext != "json") {
                    continue;
                }
                let record: super::super::refs::RefRecord =
                    serde_json::from_slice(&fs::read(&path)?).map_err(|error| {
                        GcError::ReferenceCorrupt(format!("{}: {error}", path.display()))
                    })?;
                manifests.insert(record.store_manifest_id, ());
            }
        }
    }
    for dir in [audit::pending_dir(store), audit::done_dir(store)] {
        collect_dual_manifests(&dir, &mut manifests)?;
    }
    let mut referenced = BTreeSet::new();
    for manifest_id in manifests.keys() {
        let path = store.manifest_path(manifest_id);
        let bytes = fs::read(&path).map_err(|error| {
            GcError::ReferenceCorrupt(format!("manifest {manifest_id} unreadable: {error}"))
        })?;
        let manifest = Manifest::parse_verified(&bytes, manifest_id).map_err(|error| {
            GcError::ReferenceCorrupt(format!("manifest {manifest_id} invalid: {error}"))
        })?;
        for entry in manifest.entries {
            referenced.insert(entry.blob_hash);
        }
    }
    Ok((referenced, manifests.len()))
}

pub(crate) fn collect_dual_manifests(
    dir: &Path,
    manifests: &mut BTreeMap<String, ()>,
) -> Result<(), GcError> {
    let entries = match fs::read_dir(dir) {
        Ok(entries) => entries,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(()),
        Err(error) => return Err(GcError::Io(error)),
    };
    for entry in entries {
        let entry = entry?;
        let path = entry.path();
        if entry.file_type()?.is_dir() {
            collect_dual_manifests(&path, manifests)?;
            continue;
        }
        if path.extension().is_none_or(|ext| ext != "json") {
            continue;
        }
        let record: audit::DualPendingRecord = serde_json::from_slice(&fs::read(&path)?)
            .map_err(|error| GcError::ReferenceCorrupt(format!("{}: {error}", path.display())))?;
        manifests.insert(record.store_manifest_id, ());
    }
    Ok(())
}

pub(crate) fn list_blobs(store: &Store) -> Result<Vec<(String, PathBuf)>, GcError> {
    let mut out = Vec::new();
    let objects = store.root().join("objects");
    if !objects.is_dir() {
        return Ok(out);
    }
    for first in fs::read_dir(&objects)? {
        let first = first?;
        if !first.file_type()?.is_dir() {
            continue;
        }
        for second in fs::read_dir(first.path())? {
            let second = second?;
            if !second.file_type()?.is_dir() {
                continue;
            }
            for blob in fs::read_dir(second.path())? {
                let blob = blob?;
                let path = blob.path();
                if !blob.file_type()?.is_file() {
                    continue;
                }
                let Some(hash) = path.file_name().and_then(|name| name.to_str()) else {
                    continue;
                };
                if hash.len() == 64 && hash.chars().all(|ch| ch.is_ascii_hexdigit()) {
                    out.push((hash.to_owned(), path));
                }
            }
        }
    }
    Ok(out)
}

pub(crate) fn write_journal(
    store: &Store,
    path: &Path,
    journal: &GcJournal,
) -> Result<(), GcError> {
    let bytes = serde_json::to_vec_pretty(journal)
        .map_err(|error| GcError::ReferenceCorrupt(format!("journal encode: {error}")))?;
    store.write_atomic(path, &bytes)?;
    Ok(())
}

pub(crate) fn clean_cache_entries(
    store: &Store,
    deleted: &BTreeSet<String>,
) -> Result<usize, GcError> {
    let dir = store.root().join("index").join("stat");
    let entries = match fs::read_dir(&dir) {
        Ok(entries) => entries,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(0),
        Err(error) => return Err(GcError::Io(error)),
    };
    let mut removed = 0usize;
    for entry in entries {
        let entry = entry?;
        let path = entry.path();
        if path.extension().is_none_or(|ext| ext != "json") {
            continue;
        }
        let Ok(mut value) = serde_json::from_slice::<serde_json::Value>(&fs::read(&path)?) else {
            continue; // disposable cache; corrupt cache is fsck's concern
        };
        let Some(entries_map) = value
            .get_mut("entries")
            .and_then(|value| value.as_object_mut())
        else {
            continue;
        };
        let before = entries_map.len();
        entries_map.retain(|_, value| {
            value
                .get("hash")
                .and_then(|hash| hash.as_str())
                .is_none_or(|hash| !deleted.contains(hash))
        });
        let changed = before - entries_map.len();
        if changed > 0 {
            removed += changed;
            let bytes = serde_json::to_vec(&value)
                .map_err(|error| GcError::ReferenceCorrupt(format!("cache encode: {error}")))?;
            store.write_atomic(&path, &bytes)?;
        }
    }
    Ok(removed)
}

pub(crate) fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_millis() as u64)
        .unwrap_or(0)
}
