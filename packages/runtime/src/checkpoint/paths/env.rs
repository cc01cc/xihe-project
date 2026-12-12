use super::*;

pub(crate) fn scratch_index_path(shadow: &Path, token: &str) -> PathBuf {
    shadow.join(format!("index.{token}.capture"))
}

pub(crate) fn scratch_excludes_path(shadow: &Path, token: &str) -> PathBuf {
    shadow.join(format!("exclude.{token}.capture"))
}

pub(crate) fn restore_lock_key(workspace_id: &str) -> String {
    // Workspace ids cannot contain `#` (storage-ref contract), so the key is
    // unambiguous and distinct from the capture lock key.
    format!("{workspace_id}#restore")
}

/// gitignore line that matches exactly one workspace-relative path.
pub(crate) fn gitignore_literal(relative: &str) -> String {
    let mut pattern = String::from("/");
    for c in relative.chars() {
        match c {
            '\\' | '*' | '?' | '[' | ']' | '!' | '#' => {
                pattern.push('\\');
                pattern.push(c);
            }
            _ => pattern.push(c),
        }
    }
    pattern
}

pub(crate) fn platform_env() -> Vec<(String, String)> {
    const KEYS: &[&str] = &[
        "PATH",
        "PATHEXT",
        "SystemRoot",
        "SystemDrive",
        "windir",
        "COMSPEC",
        "TEMP",
        "TMP",
        "HOME",
        "USERPROFILE",
        "HOMEDRIVE",
        "HOMEPATH",
        "LANG",
    ];
    KEYS.iter()
        .filter_map(|key| {
            std::env::var(key)
                .ok()
                .map(|value| (key.to_string(), value))
        })
        .collect()
}

/// Resolve `<workTree>/.git` (directory or `gitdir:` pointer file) for read-only
/// introspection in `git-status` / `git-diff`; `None` when the workspace has no
/// `.git` marker at all.
///
/// Linked worktrees and submodules carry a `.git` *file* whose `gitdir:` line
/// points at the real git directory. A malformed marker is still reported as a
/// repository (the `.git` path itself) so git fails explicitly instead of the
/// workspace silently looking non-Git.
pub(crate) async fn resolve_user_git_dir(work_tree: &Path) -> Option<PathBuf> {
    let dot_git = work_tree.join(".git");
    let metadata = tokio::fs::symlink_metadata(&dot_git).await.ok()?;
    if metadata.is_dir() {
        return Some(dot_git);
    }
    if metadata.is_file() {
        let content = tokio::fs::read_to_string(&dot_git).await.ok()?;
        let target = content
            .lines()
            .next()
            .and_then(|line| line.strip_prefix("gitdir:"))
            .map(str::trim)
            .filter(|target| !target.is_empty());
        return Some(match target {
            Some(target) => {
                let path = Path::new(target);
                if path.is_absolute() {
                    path.to_path_buf()
                } else {
                    work_tree.join(path)
                }
            }
            None => dot_git,
        });
    }
    None
}

pub(crate) fn wall_clock_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| i64::try_from(duration.as_millis()).unwrap_or(i64::MAX))
        .unwrap_or(0)
}

pub(crate) fn rfc3339_ms(epoch_ms: i64) -> String {
    chrono::DateTime::<chrono::Utc>::from_timestamp_millis(epoch_ms)
        .map(|value| value.to_rfc3339_opts(chrono::SecondsFormat::Millis, true))
        .unwrap_or_else(|| format!("epoch-ms:{epoch_ms}"))
}
