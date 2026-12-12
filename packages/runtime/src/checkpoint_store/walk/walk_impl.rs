use super::*;

pub(crate) fn walk_workspace_with_hook<H>(root: &Path, hook: H) -> Result<WalkOutcome, WalkError>
where
    H: Fn(&Path) + Send + Sync + 'static,
{
    let root = fs::canonicalize(root).map_err(|source| {
        if source.kind() == std::io::ErrorKind::NotFound {
            WalkError::RootMissing {
                path: root.to_path_buf(),
            }
        } else {
            WalkError::RootIo {
                path: root.to_path_buf(),
                source,
            }
        }
    })?;
    if !root.is_dir() {
        return Err(WalkError::RootNotDir { path: root });
    }

    let matcher = Arc::new(static_exclude_matcher(&root)?);
    let entries = Arc::new(Mutex::new(Vec::new()));
    let issues = Arc::new(Mutex::new(Vec::new()));

    let root_for_filter = root.clone();
    let entries_for_filter = Arc::clone(&entries);
    let issues_for_filter = Arc::clone(&issues);
    let matcher_for_filter = Arc::clone(&matcher);
    let hook = Arc::new(hook);
    let hook_for_filter = Arc::clone(&hook);
    let mut builder = WalkBuilder::new(&root);
    builder
        .hidden(false)
        .follow_links(false)
        .parents(false)
        .git_ignore(true)
        .git_global(false)
        .git_exclude(false)
        .ignore(false)
        .require_git(false);
    builder.filter_entry(move |entry| {
        // Test hook: lets the mid-walk-deletion test remove a sibling
        // after the first entry is observed. Production passes a no-op.
        hook_for_filter(entry.path());
        if entry.depth() == 0 {
            return true;
        }
        if entry.file_name() == OsStr::new(".git") {
            return false;
        }
        let is_dir = entry.file_type().map(|kind| kind.is_dir()).unwrap_or(false);
        let Ok(relative) = entry.path().strip_prefix(&root_for_filter) else {
            return false;
        };
        if matcher_for_filter
            .matched_path_or_any_parents(relative, is_dir)
            .is_ignore()
        {
            return false;
        }
        if is_reparse_point(entry.path())
            || entry
                .file_type()
                .map(|kind| kind.is_symlink())
                .unwrap_or(false)
        {
            match symlink_entry(entry.path(), &root_for_filter) {
                Ok(entry) => entries_for_filter
                    .lock()
                    .expect("walker entries mutex")
                    .push(entry),
                Err(issue) => issues_for_filter
                    .lock()
                    .expect("walker issues mutex")
                    .push(issue),
            }
            return false;
        }
        true
    });

    for result in builder.build() {
        let entry = match result {
            Ok(entry) => entry,
            Err(error) => {
                issues
                    .lock()
                    .expect("walker issues mutex")
                    .push(ignore_error_issue(&error, &root));
                continue;
            }
        };
        if entry.depth() == 0 {
            continue;
        }
        let file_type = match entry.file_type() {
            Some(file_type) => file_type,
            None => continue,
        };
        if file_type.is_dir() {
            continue;
        }
        let path = entry.path();
        let relative = match relative_utf8(path, &root) {
            Ok(relative) => relative,
            Err(issue) => {
                issues.lock().expect("walker issues mutex").push(issue);
                continue;
            }
        };
        let metadata = match fs::symlink_metadata(path) {
            Ok(metadata) => metadata,
            Err(source) => {
                let mut issue = issue_for_io(Some(path), &source);
                issue.path = Some(relative.clone());
                issues.lock().expect("walker issues mutex").push(issue);
                continue;
            }
        };
        if metadata.file_type().is_symlink() || is_reparse_point(path) {
            match symlink_entry(path, &root) {
                Ok(entry) => entries.lock().expect("walker entries mutex").push(entry),
                Err(issue) => issues.lock().expect("walker issues mutex").push(issue),
            }
            continue;
        }
        if !metadata.is_file() {
            continue;
        }
        if metadata.len() > MAX_BLOB_RAW_BYTES {
            issues.lock().expect("walker issues mutex").push(WalkIssue {
                path: Some(relative),
                kind: WalkIssueKind::TooLarge,
                message: format!(
                    "file is {} bytes, above the {} byte blob limit",
                    metadata.len(),
                    MAX_BLOB_RAW_BYTES
                ),
            });
            continue;
        }
        entries
            .lock()
            .expect("walker entries mutex")
            .push(WalkEntry {
                path: relative,
                absolute_path: path.to_path_buf(),
                kind: WalkEntryKind::File,
                mode: file_mode(&metadata),
                size: metadata.len(),
                mtime_ns: metadata
                    .modified()
                    .ok()
                    .and_then(|time| time.duration_since(std::time::UNIX_EPOCH).ok())
                    .map(|duration| duration.as_nanos() as u64)
                    .unwrap_or(0),
                symlink_target: None,
            });
    }

    let mut result = WalkOutcome {
        entries: entries.lock().expect("walker entries mutex").clone(),
        issues: issues.lock().expect("walker issues mutex").clone(),
    };
    result
        .entries
        .sort_by(|left, right| left.path.as_bytes().cmp(right.path.as_bytes()));
    result
        .issues
        .sort_by(|left, right| left.path.cmp(&right.path));
    Ok(result)
}
