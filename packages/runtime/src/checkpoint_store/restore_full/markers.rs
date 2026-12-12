use super::*;

pub(crate) fn read_target_manifest(
    store: &Store,
    root_id: &str,
    slice_id: &str,
) -> Result<(Manifest, String), FullRestoreError> {
    if slice_id.is_empty() || slice_id.contains(['/', '\\']) || slice_id == "." || slice_id == ".."
    {
        return Err(FullRestoreError::InvalidSliceId(slice_id.to_owned()));
    }
    let slice_path = store.slice_dir(root_id).join(format!("{slice_id}.json"));
    let bytes = fs::read(&slice_path).map_err(|error| {
        if error.kind() == std::io::ErrorKind::NotFound {
            FullRestoreError::SliceMissing(slice_path.clone())
        } else {
            io_error(&slice_path, error)
        }
    })?;
    let slice: Value = serde_json::from_slice(&bytes)
        .map_err(|error| FullRestoreError::SliceCorrupt(error.to_string()))?;
    let manifest_id = slice
        .get("manifest")
        .and_then(Value::as_str)
        .ok_or_else(|| FullRestoreError::SliceCorrupt("missing manifest".into()))?
        .to_owned();
    let manifest_path = store.manifest_path(&manifest_id);
    let manifest_bytes =
        fs::read(&manifest_path).map_err(|error| io_error(&manifest_path, error))?;
    let manifest = Manifest::parse_verified(&manifest_bytes, &manifest_id)?;
    Ok((manifest, manifest_id))
}

pub(crate) fn preflight(
    store: &Store,
    target: &Manifest,
    tail: Option<&Manifest>,
) -> Result<(), FullRestoreError> {
    for entry in &target.entries {
        validate_path(&entry.path)?;
        if entry.mode == FileMode::Symlink {
            return Err(FullRestoreError::SymlinkUnsupported(entry.path.clone()));
        }
        let raw = read_blob(store.root(), &entry.blob_hash)?;
        if raw.len() as u64 != entry.size {
            return Err(FullRestoreError::VerifyFailed {
                path: entry.path.clone(),
            });
        }
        if blob_hash(&raw) != entry.blob_hash {
            return Err(FullRestoreError::VerifyFailed {
                path: entry.path.clone(),
            });
        }
    }
    if let Some(tail) = tail {
        for entry in &tail.entries {
            if entry.mode == FileMode::Symlink {
                return Err(FullRestoreError::SymlinkUnsupported(entry.path.clone()));
            }
        }
    }
    Ok(())
}

pub(crate) fn mark_incomplete(
    work_tree: &Path,
    root_id: &str,
    slice_id: &str,
    restore_id: &str,
    tail: Option<&TailSlice>,
) -> Result<PathBuf, FullRestoreError> {
    let path = work_tree.join(RESTORE_MARKER);
    let mut file = OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(&path)
        .map_err(|error| {
            if error.kind() == std::io::ErrorKind::AlreadyExists {
                FullRestoreError::RestoreIncomplete(path.clone())
            } else {
                io_error(&path, error)
            }
        })?;
    let body = serde_json::json!({
        "v": 1,
        "restore_id": restore_id,
        "root_id": root_id,
        "target_slice": slice_id,
        "tail_slice": tail.map(|tail| tail.id.as_str()),
        "pid": std::process::id(),
        "started_at_ms": now_ms(),
    });
    file.write_all(&serde_json::to_vec(&body).map_err(|error| {
        io_error(
            &path,
            std::io::Error::other(format!("marker encode: {error}")),
        )
    })?)
    .map_err(|error| io_error(&path, error))?;
    file.sync_all().map_err(|error| io_error(&path, error))?;
    Ok(path)
}

pub(crate) fn clear_marker(path: &Path) -> Result<(), FullRestoreError> {
    match fs::remove_file(path) {
        Ok(()) => Ok(()),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(()),
        Err(error) => Err(io_error(path, error)),
    }
}

pub(crate) fn read_marker(work_tree: &Path) -> Result<Option<RestoreMarker>, FullRestoreError> {
    let path = work_tree.join(RESTORE_MARKER);
    let bytes = match fs::read(&path) {
        Ok(bytes) => bytes,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(None),
        Err(error) => return Err(io_error(&path, error)),
    };
    serde_json::from_slice(&bytes)
        .map(Some)
        .map_err(|error| FullRestoreError::MarkerCorrupt(error.to_string()))
}

pub(crate) fn trash_entries(work_tree: &Path) -> Vec<String> {
    fn walk(root: &Path, current: &Path, out: &mut Vec<String>) {
        let Ok(entries) = fs::read_dir(current) else {
            return;
        };
        for entry in entries.flatten() {
            let path = entry.path();
            let Ok(metadata) = fs::symlink_metadata(&path) else {
                continue;
            };
            if metadata.is_dir() && !is_reparse(&metadata) {
                walk(root, &path, out);
            } else if metadata.is_file() {
                out.push(
                    path.strip_prefix(root)
                        .unwrap_or(&path)
                        .to_string_lossy()
                        .replace('\\', "/"),
                );
            }
        }
    }
    let base = work_tree.join(RESTORE_TRASH);
    let mut out = Vec::new();
    walk(&base, &base, &mut out);
    out.sort();
    out
}

/// Report whether an interrupted restore left a marker/trash. This is the
/// status primitive consumed by the runtime/CP projection.
pub fn restore_status(work_tree: &Path) -> Result<RestoreStatus, FullRestoreError> {
    let marker_path = work_tree.join(RESTORE_MARKER);
    let trash_entries = trash_entries(work_tree);
    match read_marker(work_tree) {
        Ok(Some(marker)) => Ok(RestoreStatus {
            incomplete: true,
            message: Some(format!(
                "restore {} for slice {} was interrupted; rerun the same target with resume_same_target=true; quarantined files: {}",
                marker.restore_id,
                marker.target_slice,
                trash_entries.len()
            )),
            marker: Some(marker),
            marker_path,
            trash_entries,
        }),
        Ok(None) => Ok(RestoreStatus {
            incomplete: false,
            marker: None,
            marker_path,
            trash_entries,
            message: None,
        }),
        Err(error) => Ok(RestoreStatus {
            incomplete: true,
            marker: None,
            marker_path,
            trash_entries,
            message: Some(format!("restore marker cannot be parsed: {error}")),
        }),
    }
}

pub(crate) fn ensure_trash_base(work_tree: &Path) -> Result<PathBuf, FullRestoreError> {
    let base = work_tree.join(RESTORE_TRASH);
    match fs::symlink_metadata(&base) {
        Ok(metadata) if is_reparse(&metadata) || !metadata.is_dir() => {
            return Err(FullRestoreError::UnsafePath(RESTORE_TRASH.to_owned()));
        }
        Ok(_) => {}
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
        Err(error) => return Err(io_error(&base, error)),
    }
    fs::create_dir_all(&base).map_err(|error| io_error(&base, error))?;
    let metadata = fs::symlink_metadata(&base).map_err(|error| io_error(&base, error))?;
    if is_reparse(&metadata) || !metadata.is_dir() {
        return Err(FullRestoreError::UnsafePath(RESTORE_TRASH.to_owned()));
    }
    Ok(base)
}

pub(crate) fn remove_trash(trash_root: &Path) -> Result<(), FullRestoreError> {
    if !trash_root.exists() {
        return Ok(());
    }
    let metadata = fs::symlink_metadata(trash_root).map_err(|error| io_error(trash_root, error))?;
    if is_reparse(&metadata) || !metadata.is_dir() {
        return Err(FullRestoreError::UnsafePath(RESTORE_TRASH.to_owned()));
    }
    fs::remove_dir_all(trash_root).map_err(|error| io_error(trash_root, error))?;
    if let Some(parent) = trash_root.parent() {
        let _ = fs::remove_dir(parent);
    }
    Ok(())
}

pub(crate) fn in_scope(path: &str, prefix: Option<&str>) -> bool {
    match prefix {
        None => true,
        Some(prefix) => path == prefix || path.starts_with(&format!("{prefix}/")),
    }
}

pub(crate) fn scope_ok(path: &str, options: &FullRestoreOptions) -> bool {
    let prefix_match = options
        .path_prefix
        .as_deref()
        .is_some_and(|prefix| in_scope(path, Some(prefix)));
    match (options.path_prefix.is_some(), options.paths.is_empty()) {
        (false, true) => true,
        (true, true) => prefix_match,
        (false, false) => options
            .paths
            .iter()
            .any(|prefix| in_scope(path, Some(prefix))),
        (true, false) => {
            prefix_match
                || options
                    .paths
                    .iter()
                    .any(|prefix| in_scope(path, Some(prefix)))
        }
    }
}
