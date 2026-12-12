use super::*;

pub(crate) fn io_error(path: &Path, source: std::io::Error) -> FullRestoreError {
    FullRestoreError::Io {
        path: path.to_path_buf(),
        source,
    }
}

pub(crate) fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_millis() as u64)
        .unwrap_or(0)
}

pub(crate) fn validate_path(path: &str) -> Result<(), FullRestoreError> {
    if path.is_empty() || path.contains('\\') {
        return Err(FullRestoreError::UnsafePath(path.to_owned()));
    }
    let candidate = Path::new(path);
    if candidate.is_absolute() {
        return Err(FullRestoreError::UnsafePath(path.to_owned()));
    }
    for segment in path.split('/') {
        if segment.is_empty() || segment == "." || segment == ".." {
            return Err(FullRestoreError::UnsafePath(path.to_owned()));
        }
        #[cfg(windows)]
        {
            if segment.ends_with('.') || segment.ends_with(' ') || segment.contains(':') {
                return Err(FullRestoreError::UnsafePath(path.to_owned()));
            }
            let stem = segment.split('.').next().unwrap_or(segment);
            let upper = stem.to_ascii_uppercase();
            let reserved = matches!(upper.as_str(), "CON" | "PRN" | "AUX" | "NUL")
                || (upper.len() == 4
                    && (upper.starts_with("COM") || upper.starts_with("LPT"))
                    && upper.as_bytes()[3].is_ascii_digit()
                    && upper.as_bytes()[3] != b'0');
            if reserved {
                return Err(FullRestoreError::UnsafePath(path.to_owned()));
            }
        }
        if segment.eq_ignore_ascii_case(".git") {
            return Err(FullRestoreError::UnsafePath(path.to_owned()));
        }
    }
    for component in candidate.components() {
        if !matches!(component, Component::Normal(_)) {
            return Err(FullRestoreError::UnsafePath(path.to_owned()));
        }
    }
    if path.len() > 240 {
        return Err(FullRestoreError::UnsafePath(path.to_owned()));
    }
    Ok(())
}

pub(crate) fn safe_join(root: &Path, relative: &str) -> Result<PathBuf, FullRestoreError> {
    validate_path(relative)?;
    Ok(root.join(relative.replace('/', std::path::MAIN_SEPARATOR_STR)))
}

pub(crate) fn is_reparse(metadata: &fs::Metadata) -> bool {
    #[cfg(windows)]
    {
        use std::os::windows::fs::MetadataExt;
        const FILE_ATTRIBUTE_REPARSE_POINT: u32 = 0x400;
        metadata.file_attributes() & FILE_ATTRIBUTE_REPARSE_POINT != 0
    }
    #[cfg(not(windows))]
    {
        metadata.file_type().is_symlink()
    }
}

pub(crate) fn check_ancestors(root: &Path, relative: &str) -> Result<(), FullRestoreError> {
    let mut current = root.to_path_buf();
    let mut parts = relative.split('/').peekable();
    while let Some(part) = parts.next() {
        if parts.peek().is_none() {
            break;
        }
        current.push(part);
        match fs::symlink_metadata(&current) {
            Ok(metadata) => {
                if is_reparse(&metadata) {
                    return Err(FullRestoreError::UnsafePath(relative.to_owned()));
                }
                if !metadata.is_dir() {
                    return Err(FullRestoreError::TypeConflict {
                        path: relative.to_owned(),
                        detail: "ancestor is not a directory".into(),
                    });
                }
            }
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(()),
            Err(error) => return Err(io_error(&current, error)),
        }
    }
    Ok(())
}

pub(crate) fn mode_matches(
    entry: &super::super::manifest::ManifestEntry,
    metadata: &fs::Metadata,
) -> bool {
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let executable = metadata.permissions().mode() & 0o111 != 0;
        matches!(
            (entry.mode, executable),
            (FileMode::Executable, true) | (FileMode::Regular, false)
        )
    }
    #[cfg(not(unix))]
    {
        let _ = (entry, metadata);
        true
    }
}

pub(crate) fn prune_empty_dirs(root: &Path, relative: &str, pruned: &mut usize) {
    let Some(parent) = Path::new(relative).parent() else {
        return;
    };
    let mut current = root.to_path_buf();
    for component in parent.components() {
        current.push(component.as_os_str());
    }
    while current != root && current.starts_with(root) {
        if fs::remove_dir(&current).is_err() {
            break;
        }
        *pruned += 1;
        if !current.pop() {
            break;
        }
    }
}
