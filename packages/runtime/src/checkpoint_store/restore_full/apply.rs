use super::*;

/// Single-path/subtree restore; reuses the full plan and safety rules.
pub fn restore_path(
    store: &Store,
    root_id: &str,
    slice_id: &str,
    work_tree: &Path,
    path: &str,
    options: &FullRestoreOptions,
) -> Result<FullRestoreStats, FullRestoreError> {
    validate_path(path)?;
    let mut scoped = options.clone();
    scoped.path_prefix = Some(path.to_owned());
    restore_full(store, root_id, slice_id, work_tree, &scoped)
}

/// Batch restore: literal paths are restored in chunks of
/// [`RESTORE_CHECKOUT_CHUNK`], in deterministic order. No git subprocess is
/// spawned; chunking is only the semantic boundary used by the git fallback.
pub fn restore_paths(
    store: &Store,
    root_id: &str,
    slice_id: &str,
    work_tree: &Path,
    paths: &[String],
    options: &FullRestoreOptions,
) -> Result<FullRestoreStats, FullRestoreError> {
    let mut ordered = paths.to_vec();
    ordered.sort();
    ordered.dedup();
    for path in &ordered {
        validate_path(path)?;
    }
    let mut total = FullRestoreStats::default();
    for chunk in ordered.chunks(RESTORE_CHECKOUT_CHUNK) {
        let mut scoped = options.clone();
        scoped.path_prefix = None;
        scoped.paths = chunk.to_vec();
        let part = restore_full(store, root_id, slice_id, work_tree, &scoped)?;
        total.restored += part.restored;
        total.deleted += part.deleted;
        total.pruned_dirs += part.pruned_dirs;
        total.skipped_already_absent += part.skipped_already_absent;
        total
            .skipped_modified_deletions
            .extend(part.skipped_modified_deletions);
        total.bytes = total.bytes.saturating_add(part.bytes);
        total.duration_ms = total.duration_ms.saturating_add(part.duration_ms);
        total.chunks_executed += 1;
    }
    Ok(total)
}

/// Full restore of one slice into `work_tree`.
pub fn restore_full(
    store: &Store,
    root_id: &str,
    slice_id: &str,
    work_tree: &Path,
    options: &FullRestoreOptions,
) -> Result<FullRestoreStats, FullRestoreError> {
    let started = Instant::now();
    let _store_lease = store.lock_root(root_id)?;
    let plan = build_plan(store, root_id, slice_id, work_tree, options)?;
    let tail_slice = plan.tail_slice.clone();

    let trash_base = ensure_trash_base(work_tree)?;
    let marker_path = work_tree.join(RESTORE_MARKER);
    let existing = read_marker(work_tree)?;
    let (marker, restore_id) = match existing {
        Some(marker) => {
            if !options.resume_same_target
                || marker.root_id != root_id
                || marker.target_slice != slice_id
            {
                return Err(FullRestoreError::RestoreIncomplete(marker_path));
            }
            (marker_path, marker.restore_id)
        }
        None => {
            let restore_id = format!("{}-{}", std::process::id(), now_ms());
            let marker = mark_incomplete(
                work_tree,
                root_id,
                slice_id,
                &restore_id,
                tail_slice.as_ref(),
            )?;
            (marker, restore_id)
        }
    };
    let trash_root = trash_base.join(&restore_id);
    let mut stats = FullRestoreStats {
        skipped_already_absent: plan.already_absent.len(),
        skipped_modified_deletions: plan.skipped_modified.clone(),
        chunks_executed: 1,
        ..FullRestoreStats::default()
    };
    let result = (|| -> Result<(), FullRestoreError> {
        fs::create_dir_all(&trash_root).map_err(|error| io_error(&trash_root, error))?;
        for entry in &plan.deletions {
            validate_path(&entry.path)?;
            check_ancestors(work_tree, &entry.path)?;
            let current = safe_join(work_tree, &entry.path)?;
            let metadata = match fs::symlink_metadata(&current) {
                Ok(metadata) => metadata,
                Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
                    stats.skipped_already_absent += 1;
                    continue;
                }
                Err(error) => return Err(io_error(&current, error)),
            };
            if is_reparse(&metadata) || metadata.is_dir() {
                stats.skipped_modified_deletions.push(entry.path.clone());
                continue;
            }
            let raw = fs::read(&current).map_err(|error| io_error(&current, error))?;
            let actual = blob_hash(&raw);
            if raw.len() as u64 != entry.size
                || actual != entry.blob_hash
                || !mode_matches(entry, &metadata)
            {
                if options.force_modified_deletions {
                    // force still only removes a regular file, never a symlink/dir
                    if is_reparse(&metadata) || metadata.is_dir() {
                        return Err(FullRestoreError::UnsafePath(entry.path.clone()));
                    }
                } else {
                    stats.skipped_modified_deletions.push(entry.path.clone());
                    continue;
                }
            }
            let trash_path = safe_join(&trash_root, &entry.path)?;
            if let Some(parent) = trash_path.parent() {
                fs::create_dir_all(parent).map_err(|error| io_error(parent, error))?;
            }
            fs::rename(&current, &trash_path).map_err(|error| FullRestoreError::Io {
                path: current.clone(),
                source: std::io::Error::other(format!(
                    "quarantine rename failed (refusing to unlink): {error}"
                )),
            })?;
            stats.deleted += 1;
            prune_empty_dirs(work_tree, &entry.path, &mut stats.pruned_dirs);
        }
        #[cfg(test)]
        if options.fail_after_deletes {
            return Err(FullRestoreError::Io {
                path: work_tree.to_path_buf(),
                source: std::io::Error::other("injected failure after deletes"),
            });
        }

        for entry in &plan.writes {
            validate_path(&entry.path)?;
            check_ancestors(work_tree, &entry.path)?;
            let destination = safe_join(work_tree, &entry.path)?;
            if let Some(parent) = destination.parent() {
                fs::create_dir_all(parent).map_err(|error| io_error(parent, error))?;
            }
            check_ancestors(work_tree, &entry.path)?;
            if let Ok(metadata) = fs::symlink_metadata(&destination)
                && (is_reparse(&metadata) || metadata.is_dir())
            {
                return Err(FullRestoreError::UnsafePath(entry.path.clone()));
            }
            let streamed = entry.size > STREAMING_BLOB_THRESHOLD;
            let tmp = destination
                .with_file_name(format!(".xhs-restore-tmp-{restore_id}-{}", stats.restored));
            let mut file = OpenOptions::new()
                .write(true)
                .create_new(true)
                .open(&tmp)
                .map_err(|error| io_error(&tmp, error))?;
            if streamed {
                stream_blob_to_writer(store.root(), &entry.blob_hash, &mut file)?;
            } else {
                let raw = read_blob(store.root(), &entry.blob_hash)?;
                if raw.len() as u64 != entry.size {
                    return Err(FullRestoreError::VerifyFailed {
                        path: entry.path.clone(),
                    });
                }
                file.write_all(&raw)
                    .map_err(|error| io_error(&tmp, error))?;
            }
            drop(file);
            #[cfg(unix)]
            {
                use std::os::unix::fs::PermissionsExt;
                let mode = if entry.mode == FileMode::Executable {
                    0o755
                } else {
                    0o644
                };
                fs::set_permissions(&tmp, fs::Permissions::from_mode(mode))
                    .map_err(|error| io_error(&tmp, error))?;
            }
            // No per-file fsync: tmp->rename only guarantees no half-written
            // file after a process crash, not power-loss durability.
            if let Err(error) = fs::rename(&tmp, &destination) {
                let _ = fs::remove_file(&tmp);
                return Err(io_error(&destination, error));
            }
            let verified_ok = if streamed {
                fs::metadata(&destination)
                    .map(|metadata| metadata.len() == entry.size)
                    .unwrap_or(false)
            } else {
                let verified =
                    fs::read(&destination).map_err(|error| io_error(&destination, error))?;
                verified.len() as u64 == entry.size && blob_hash(&verified) == entry.blob_hash
            };
            if !verified_ok {
                return Err(FullRestoreError::VerifyFailed {
                    path: entry.path.clone(),
                });
            }
            stats.restored += 1;
            #[cfg(test)]
            if let Some(after_files) = options.fail_after_files
                && stats.restored >= after_files
            {
                panic!("injected restore crash after {after_files} files");
            }
            stats.bytes = stats.bytes.saturating_add(entry.size);
        }
        Ok(())
    })();
    if result.is_err() {
        // Deliberately leave the marker and quarantine for manual recovery.
        return result.map(|()| stats);
    }
    // Successful restore: remove the quarantine and only then the marker.
    remove_trash(&trash_root)?;
    clear_marker(&marker)?;
    stats.duration_ms = started.elapsed().as_millis() as u64;
    Ok(stats)
}
