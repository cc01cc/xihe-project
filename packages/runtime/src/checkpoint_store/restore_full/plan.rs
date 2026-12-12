use super::*;

pub(crate) fn build_plan(
    store: &Store,
    root_id: &str,
    slice_id: &str,
    work_tree: &Path,
    options: &FullRestoreOptions,
) -> Result<FullRestorePlan, FullRestoreError> {
    if !work_tree.is_dir() {
        return Err(FullRestoreError::TypeConflict {
            path: work_tree.display().to_string(),
            detail: "work tree is not a directory".into(),
        });
    }
    if let Some(prefix) = options.path_prefix.as_deref() {
        validate_path(prefix)?;
    }
    for path in &options.paths {
        validate_path(path)?;
    }
    let (target, _manifest_id) = read_target_manifest(store, root_id, slice_id)?;
    let tail_slice = tail_slice(store, root_id).map_err(|error| {
        FullRestoreError::SliceCorrupt(format!("tail slice read failed: {error}"))
    })?;
    let tail_manifest = match &tail_slice {
        Some(tail) => Some(read_tail_manifest(store, tail).map_err(|error| {
            FullRestoreError::SliceCorrupt(format!("tail manifest read failed: {error}"))
        })?),
        None => None,
    };
    preflight(store, &target, tail_manifest.as_ref())?;
    let target_paths: BTreeSet<&str> = target
        .entries
        .iter()
        .filter(|entry| scope_ok(&entry.path, options))
        .map(|entry| entry.path.as_str())
        .collect();
    let mut writes = Vec::new();
    for entry in &target.entries {
        if !scope_ok(&entry.path, options) {
            continue;
        }
        check_ancestors(work_tree, &entry.path)?;
        let destination = safe_join(work_tree, &entry.path)?;
        if let Ok(metadata) = fs::symlink_metadata(&destination) {
            if is_reparse(&metadata) {
                return Err(FullRestoreError::UnsafePath(entry.path.clone()));
            }
            if metadata.is_dir() {
                return Err(FullRestoreError::TypeConflict {
                    path: entry.path.clone(),
                    detail: "directory exists where a file is expected".into(),
                });
            }
        }
        writes.push(entry.clone());
    }
    let mut deletions = Vec::new();
    let mut skipped_modified = Vec::new();
    let mut already_absent = Vec::new();
    if let Some(tail) = &tail_manifest {
        for entry in &tail.entries {
            if target_paths.contains(entry.path.as_str()) || !scope_ok(&entry.path, options) {
                continue;
            }
            validate_path(&entry.path)?;
            check_ancestors(work_tree, &entry.path)?;
            let current = safe_join(work_tree, &entry.path)?;
            let metadata = match fs::symlink_metadata(&current) {
                Ok(metadata) => metadata,
                Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
                    already_absent.push(entry.path.clone());
                    continue;
                }
                Err(error) => return Err(io_error(&current, error)),
            };
            if is_reparse(&metadata) || metadata.is_dir() {
                skipped_modified.push(entry.path.clone());
                continue;
            }
            let raw = fs::read(&current).map_err(|error| io_error(&current, error))?;
            let modified = raw.len() as u64 != entry.size
                || blob_hash(&raw) != entry.blob_hash
                || !mode_matches(entry, &metadata);
            if modified && !options.force_modified_deletions {
                skipped_modified.push(entry.path.clone());
            } else {
                deletions.push(entry.clone());
            }
        }
    }
    Ok(FullRestorePlan {
        tail_slice,
        writes,
        deletions,
        skipped_modified,
        already_absent,
    })
}

/// Preview the same plan that [`restore_full`] executes. Read-only.
pub fn preview_full(
    store: &Store,
    root_id: &str,
    slice_id: &str,
    work_tree: &Path,
    options: &FullRestoreOptions,
) -> Result<FullRestorePreview, FullRestoreError> {
    let plan = build_plan(store, root_id, slice_id, work_tree, options)?;
    let mut preview = FullRestorePreview::default();
    for entry in &plan.writes {
        preview.restore += 1;
        preview.bytes = preview.bytes.saturating_add(entry.size);
        preview.entries.push(FullRestorePreviewEntry {
            path: entry.path.clone(),
            action: FullRestoreAction::Restore,
            state: FullRestoreState::Execute,
            detail: None,
        });
    }
    for entry in &plan.deletions {
        preview.delete += 1;
        preview.entries.push(FullRestorePreviewEntry {
            path: entry.path.clone(),
            action: FullRestoreAction::Delete,
            state: FullRestoreState::Execute,
            detail: None,
        });
    }
    // The plan also carries skipped/missing decisions; recompute their labels
    // from the same tail/worktree inputs without another mutation pass.
    if options.path_prefix.is_some() || !options.paths.is_empty() {
        preview
            .entries
            .retain(|entry| scope_ok(&entry.path, options));
    }
    for path in &plan.skipped_modified {
        preview.skipped_modified.push(path.clone());
        preview.entries.push(FullRestorePreviewEntry {
            path: path.clone(),
            action: FullRestoreAction::Delete,
            state: FullRestoreState::SkippedModified,
            detail: Some("modified since capture; preserved by default".into()),
        });
    }
    preview.already_absent = plan.already_absent.len();
    for path in &plan.already_absent {
        preview.entries.push(FullRestorePreviewEntry {
            path: path.clone(),
            action: FullRestoreAction::Delete,
            state: FullRestoreState::AlreadyAbsent,
            detail: Some("already absent".into()),
        });
    }
    preview.entries.sort_by(|left, right| {
        left.path
            .cmp(&right.path)
            .then_with(|| left.action.cmp(&right.action))
    });
    Ok(preview)
}
