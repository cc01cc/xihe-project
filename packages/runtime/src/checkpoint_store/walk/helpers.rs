use super::*;

pub(crate) fn relative_utf8(path: &Path, root: &Path) -> Result<String, WalkIssue> {
    let relative = path.strip_prefix(root).map_err(|_| WalkIssue {
        path: Some(path.display().to_string()),
        kind: WalkIssueKind::WalkError,
        message: "walked path is outside the workspace root".into(),
    })?;
    let text = relative.to_str().ok_or_else(|| WalkIssue {
        path: Some(relative.to_string_lossy().into_owned()),
        kind: WalkIssueKind::NonUtf8,
        message: "non-UTF-8 path skipped".into(),
    })?;
    Ok(text.replace('\\', "/"))
}

pub(crate) fn issue_for_io(path: Option<&Path>, source: &std::io::Error) -> WalkIssue {
    let kind = match source.kind() {
        std::io::ErrorKind::PermissionDenied => WalkIssueKind::PermissionDenied,
        std::io::ErrorKind::NotFound => WalkIssueKind::Vanished,
        _ => WalkIssueKind::WalkError,
    };
    WalkIssue {
        path: path.map(|path| path.display().to_string()),
        kind,
        message: source.to_string(),
    }
}

pub(crate) fn first_ignore_error_path(error: &ignore::Error) -> Option<&Path> {
    match error {
        ignore::Error::WithPath { path, .. } => Some(path),
        ignore::Error::WithLineNumber { err, .. } | ignore::Error::WithDepth { err, .. } => {
            first_ignore_error_path(err)
        }
        ignore::Error::Partial(errors) => errors.iter().find_map(first_ignore_error_path),
        _ => None,
    }
}

pub(crate) fn issue_path(path: &Path, root: &Path) -> String {
    relative_utf8(path, root).unwrap_or_else(|_| path.display().to_string())
}

pub(crate) fn ignore_error_issue(error: &ignore::Error, root: &Path) -> WalkIssue {
    let path = first_ignore_error_path(error);
    let relative = path.map(|path| issue_path(path, root));
    match error.io_error() {
        Some(source) => WalkIssue {
            path: relative,
            kind: match source.kind() {
                std::io::ErrorKind::PermissionDenied => WalkIssueKind::PermissionDenied,
                std::io::ErrorKind::NotFound => WalkIssueKind::Vanished,
                _ => WalkIssueKind::WalkError,
            },
            message: source.to_string(),
        },
        None => WalkIssue {
            path: relative,
            kind: WalkIssueKind::WalkError,
            message: error.to_string(),
        },
    }
}

/// Windows reparse points include junctions and both file/directory symlinks.
/// Treat every reparse point as a symlink entry and never descend into it.
#[cfg(windows)]
pub(crate) fn is_reparse_point(path: &Path) -> bool {
    use std::os::windows::fs::MetadataExt;
    const FILE_ATTRIBUTE_REPARSE_POINT: u32 = 0x400;
    fs::symlink_metadata(path)
        .map(|metadata| metadata.file_attributes() & FILE_ATTRIBUTE_REPARSE_POINT != 0)
        .unwrap_or(false)
}

#[cfg(not(windows))]
pub(crate) fn is_reparse_point(path: &Path) -> bool {
    fs::symlink_metadata(path)
        .map(|metadata| metadata.file_type().is_symlink())
        .unwrap_or(false)
}

pub(crate) fn file_mode(_metadata: &fs::Metadata) -> FileMode {
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        if _metadata.permissions().mode() & 0o111 != 0 {
            return FileMode::Executable;
        }
    }
    FileMode::Regular
}

pub(crate) fn symlink_entry(path: &Path, root: &Path) -> Result<WalkEntry, WalkIssue> {
    let relative = relative_utf8(path, root)?;
    let target = fs::read_link(path).map_err(|source| WalkIssue {
        path: Some(relative.clone()),
        kind: WalkIssueKind::ReparseUnreadable,
        message: source.to_string(),
    })?;
    let target = target.to_string_lossy().replace('\\', "/");
    Ok(WalkEntry {
        path: relative,
        absolute_path: path.to_path_buf(),
        kind: WalkEntryKind::Symlink,
        mode: FileMode::Symlink,
        size: target.len() as u64,
        mtime_ns: 0,
        symlink_target: Some(target),
    })
}

pub(crate) fn static_exclude_matcher(root: &Path) -> Result<Gitignore, WalkError> {
    let mut builder = GitignoreBuilder::new(root);
    // The store walk and git-path capture share the same safety-only
    // table; build-output noise comes from each root's own `.gitignore`.
    for pattern in crate::checkpoint::ExcludeProfile::AllRoots.patterns() {
        builder
            .add_line(None, pattern)
            .map_err(|error| WalkError::ExcludeMatcher {
                reason: error.to_string(),
            })?;
    }
    builder.build().map_err(|error| WalkError::ExcludeMatcher {
        reason: error.to_string(),
    })
}

/// Walk `root` and return files/symlinks plus per-path issues. The root is
/// canonicalized first so Windows long paths use the `\\?\` form throughout.
pub fn walk_workspace(root: &Path) -> Result<WalkOutcome, WalkError> {
    walk_workspace_with_hook(root, |_| {})
}
