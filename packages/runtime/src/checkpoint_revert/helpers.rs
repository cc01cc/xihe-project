use super::*;

/// `(restore, delete, type_conflict)` over the full plan; `restore`/`delete`
/// count by action (type conflicts included), `type_conflict` by state.
pub(crate) fn preview_counts(entries: &[RestorePreviewEntry]) -> RestorePreviewCounts {
    let mut counts = RestorePreviewCounts::default();
    for entry in entries {
        match entry.action {
            RestoreAction::Restore => counts.restore += 1,
            RestoreAction::Delete => counts.delete += 1,
        }
        if entry.state == RestoreEntryState::TypeConflict {
            counts.type_conflict += 1;
        }
    }
    counts
}

pub(crate) fn result_counts(results: &[RestoreItemResult]) -> RestoreResultCounts {
    let mut counts = RestoreResultCounts::default();
    for result in results {
        match result.outcome {
            RestoreItemOutcome::Restored => counts.restored += 1,
            RestoreItemOutcome::Deleted => counts.deleted += 1,
            RestoreItemOutcome::Failed | RestoreItemOutcome::Suspect => {}
        }
        if result.outcome == RestoreItemOutcome::Failed {
            counts.failed += 1;
        }
    }
    counts
}

/// Every `TypeConflict` entry must be acknowledged by exact path; the ack list may
/// arrive with Windows separators or a `./` prefix.
pub(crate) fn ensure_type_changes_acknowledged(
    planned: &[PlannedEntry],
    acknowledge_type_changes: &[String],
) -> Result<()> {
    let acknowledged: HashSet<String> = acknowledge_type_changes
        .iter()
        .map(|path| normalize_ack_path(path))
        .collect();
    let mut unacknowledged = Vec::new();
    for entry in planned {
        if entry.state == RestoreEntryState::TypeConflict && !acknowledged.contains(&entry.path) {
            unacknowledged.push(entry.path.clone());
        }
    }
    if unacknowledged.is_empty() {
        Ok(())
    } else {
        Err(RestoreError::TypeChangesUnacknowledged {
            paths: unacknowledged,
        })
    }
}

pub(crate) fn normalize_ack_path(path: &str) -> String {
    let trimmed = path.trim().replace('\\', "/");
    trimmed.strip_prefix("./").unwrap_or(&trimmed).to_string()
}

/// `true` when any ancestor of `path` exists and is not a directory (a file
/// blocking a slice directory is a file ↔ directory type change).
pub(crate) async fn ancestor_is_not_a_directory(work_tree: &Path, path: &str) -> bool {
    let mut current = work_tree.to_path_buf();
    let mut segments = path.split('/').peekable();
    while let Some(segment) = segments.next() {
        if segments.peek().is_none() {
            break;
        }
        current.push(segment);
        match tokio::fs::symlink_metadata(&current).await {
            Ok(metadata) => {
                if !metadata.is_dir() {
                    return true;
                }
            }
            Err(_) => return false,
        }
    }
    false
}

/// Remove the file's parent directories bottom-up while they are empty; the first
/// directory that cannot be removed (non-empty, permission, workspace root) stops
/// the walk. Never removes the workspace root itself.
pub(crate) async fn prune_empty_dirs(work_tree: &Path, relative_file: &str) {
    let Some(parent) = Path::new(relative_file).parent() else {
        return;
    };
    let mut current = work_tree.to_path_buf();
    for component in parent.components() {
        current.push(component.as_os_str());
    }
    while current != work_tree && current.starts_with(work_tree) {
        if tokio::fs::remove_dir(&current).await.is_err() {
            return;
        }
        if !current.pop() {
            return;
        }
    }
}

/// Reject absolute paths, drive prefixes, backslashes, empty segments and `.`/`..`
/// before any fs or pathspec use (defence in depth: paths come from the shadow diff,
/// which never emits them).
pub(crate) fn validate_relative_path(path: &str) -> std::result::Result<(), String> {
    if path.is_empty() {
        return Err("empty restore path rejected".to_string());
    }
    if path.contains('\\') {
        return Err(format!("backslash in restore path rejected: {path:?}"));
    }
    let candidate = Path::new(path);
    if candidate.is_absolute() {
        return Err(format!("absolute restore path rejected: {path}"));
    }
    for segment in path.split('/') {
        if segment.is_empty() || segment == "." || segment == ".." {
            return Err(format!(
                "non-normal path segment {segment:?} rejected in restore path {path:?}"
            ));
        }
    }
    for component in candidate.components() {
        if !matches!(component, Component::Normal(_)) {
            return Err(format!(
                "non-normal path component {component:?} rejected in restore path {path:?}"
            ));
        }
    }
    Ok(())
}

/// Workspace-relative join without validation (diff-sourced paths only).
pub(crate) fn worktree_path(work_tree: &Path, relative: &str) -> PathBuf {
    work_tree.join(relative.replace('/', std::path::MAIN_SEPARATOR_STR))
}

pub(crate) fn join_worktree_path(
    work_tree: &Path,
    relative: &str,
) -> std::result::Result<PathBuf, String> {
    validate_relative_path(relative)?;
    Ok(work_tree.join(Path::new(relative)))
}

/// `:(literal)` disables glob interpretation so `[`, `*` or spaces in a path cannot
/// widen a pathspec.
pub(crate) fn literal_pathspec(path: &str) -> String {
    format!(":(literal){path}")
}

/// Parse the single `git ls-tree -l -z <commit> -- :(literal)<path>` record.
///
/// A missing record is [`RestoreError::PathNotFound`]; a record whose listed path
/// is not the requested one (a directory pathspec expands to its children) or
/// whose entry is not a regular file (tree, symlink, gitlink) is
/// [`RestoreError::InvalidRequest`].
pub(crate) fn parse_tree_entry(listing: &[u8], path: &str) -> Result<TreeEntry> {
    let field = listing
        .split(|byte| *byte == 0)
        .find(|field| !field.is_empty());
    let Some(field) = field else {
        return Err(RestoreError::PathNotFound {
            path: path.to_string(),
        });
    };
    // Entry format: `<mode> <type> <oid> <size>\t<path>` (size is `-` for trees).
    let Some(tab) = field.iter().position(|byte| *byte == b'\t') else {
        return Err(RestoreError::InvalidRequest {
            detail: format!("unparsable tree entry for {path}"),
        });
    };
    let (header, listed_path) = (&field[..tab], &field[tab + 1..]);
    if listed_path != path.as_bytes() {
        return Err(RestoreError::InvalidRequest {
            detail: format!("{path} is not a file in the slice tree"),
        });
    }
    let header = String::from_utf8_lossy(header);
    let mut parts = header.split_whitespace();
    let mode = parts.next().unwrap_or_default();
    let kind = parts.next().unwrap_or_default();
    let oid = parts.next().unwrap_or_default().to_string();
    if kind != "blob" || !(mode == "100644" || mode == "100755") {
        return Err(RestoreError::InvalidRequest {
            detail: format!("unsupported tree entry ({mode} {kind}) at {path}"),
        });
    }
    let size = parts
        .next()
        .and_then(|value| value.parse::<u64>().ok())
        .ok_or_else(|| RestoreError::InvalidRequest {
            detail: format!("missing blob size for {path}"),
        })?;
    Ok(TreeEntry { oid, size })
}

pub(crate) fn git_unavailable_reason(version: &Option<String>) -> &'static str {
    if version.is_some() {
        RESTORE_REASON_GIT_TOO_OLD
    } else {
        RESTORE_REASON_GIT_UNAVAILABLE
    }
}

pub(crate) fn restore_git_failure(error: CheckpointError) -> RestoreError {
    match error {
        CheckpointError::GitUnavailable(detail) => RestoreError::Unavailable {
            reason: RESTORE_REASON_GIT_UNAVAILABLE,
            detail,
        },
        CheckpointError::WorkspaceMissing(detail) => RestoreError::Unavailable {
            reason: RESTORE_REASON_WORKSPACE_UNKNOWN,
            detail,
        },
        other => RestoreError::Failed(other.to_string()),
    }
}

pub(crate) fn normalize_for_message(path: &Path) -> String {
    path.to_string_lossy().replace('\\', "/")
}
