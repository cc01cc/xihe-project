use super::*;

/// Shared safe-coding-loop patch core used by Docker and the MXC file worker.
pub async fn apply_patch_at(workspace: &str, patches: &[serde_json::Value]) -> Result<PatchResult> {
    const DIFF_LIMIT: usize = 256 * 1024;
    if patches.is_empty() {
        return Err(RuntimeError::InvalidPath("empty patches array".into()));
    }
    let mut prepared = Vec::with_capacity(patches.len());
    let mut seen = std::collections::HashSet::new();
    for patch in patches {
        let relative = patch
            .get("path")
            .and_then(serde_json::Value::as_str)
            .ok_or_else(|| RuntimeError::InvalidPath("missing path in patch".into()))?;
        let expected = patch
            .get("expectedHash")
            .and_then(serde_json::Value::as_str)
            .ok_or_else(|| RuntimeError::InvalidPath("missing expectedHash in patch".into()))?;
        if !seen.insert(relative.to_string()) {
            return Err(RuntimeError::InvalidPath("duplicate patch path".into()));
        }
        let absolute = resolve_write_path(relative, workspace)?;
        let original_exists = absolute.exists();
        let original = if original_exists {
            tokio::fs::read_to_string(&absolute).await?
        } else {
            String::new()
        };
        if (original_exists && sha256_text(&original) != expected)
            || (!original_exists && !expected.is_empty())
        {
            return Err(RuntimeError::InvalidPath("patch hash mismatch".into()));
        }
        let hunks = patch
            .get("hunks")
            .and_then(serde_json::Value::as_array)
            .ok_or_else(|| RuntimeError::InvalidPath("missing hunks in patch".into()))?;
        let mut content = original.clone();
        for hunk in hunks {
            let before = hunk
                .get("before")
                .and_then(serde_json::Value::as_str)
                .unwrap_or("");
            let after = hunk
                .get("after")
                .and_then(serde_json::Value::as_str)
                .unwrap_or("");
            if before.is_empty() && content.is_empty() {
                content = after.to_string();
            } else if let Some(index) = content.find(before) {
                content.replace_range(index..index + before.len(), after);
            } else {
                return Err(RuntimeError::InvalidPath("patch hunk not found".into()));
            }
        }
        prepared.push((
            relative.to_string(),
            absolute,
            original_exists,
            original,
            content,
        ));
    }
    let mut applied = Vec::new();
    for (index, (_, absolute, _, _, content)) in prepared.iter().enumerate() {
        let result = async {
            if let Some(parent) = absolute.parent() {
                tokio::fs::create_dir_all(parent).await?;
            }
            tokio::fs::write(absolute, content).await
        }
        .await;
        if let Err(error) = result {
            let mut rollback_indices = applied.clone();
            rollback_indices.push(index);
            let mut rollback_errors = Vec::new();
            for applied_index in rollback_indices.iter().rev() {
                let (_, previous, existed, original, _) = &prepared[*applied_index];
                if *existed {
                    if let Err(rollback_error) = tokio::fs::write(previous, original).await {
                        rollback_errors.push(rollback_error.to_string());
                    }
                } else {
                    if let Err(rollback_error) = tokio::fs::remove_file(previous).await {
                        rollback_errors.push(rollback_error.to_string());
                    }
                }
            }
            if !rollback_errors.is_empty() {
                return Err(RuntimeError::PartialRollbackFailed {
                    detail: rollback_errors.join("; "),
                });
            }
            return Err(RuntimeError::Io(error));
        }
        applied.push(index);
    }
    let changed = prepared
        .iter()
        .map(|(path, _, _, _, _)| path.clone())
        .collect();
    let new_hashes = prepared
        .iter()
        .map(|(path, _, _, _, content)| (path.clone(), sha256_text(content)))
        .collect();
    let mut diff = String::new();
    for (path, _, _, _, content) in &prepared {
        diff.push_str(&format!("--- a/{path}\n+++ b/{path}\n"));
        for line in content.lines() {
            if diff.len() + line.len() + 2 > DIFF_LIMIT {
                diff.push_str("[diff truncated]\n");
                break;
            }
            diff.push('+');
            diff.push_str(line);
            diff.push('\n');
        }
    }
    Ok(PatchResult {
        changed,
        diff,
        new_hashes,
    })
}

pub(crate) fn sha256_text(value: &str) -> String {
    crate::checkpoint_store::sha256_hex_bytes(value)
}

/// Stage 1: Lexical validation — no filesystem access.
/// Rejects absolute paths, resolves `.` and `..` lexically,
/// and ensures the normalized path stays within the workspace root.
pub(crate) fn lexically_safe(path: &str, workspace: &Path) -> Result<PathBuf> {
    if Path::new(path).is_absolute() {
        return Err(RuntimeError::PathTraversal {
            path: path.to_string(),
        });
    }

    let joined = workspace.join(path);

    let normalized: PathBuf = joined.components().fold(PathBuf::new(), |mut acc, c| {
        match c {
            Component::ParentDir => {
                acc.pop();
            }
            Component::CurDir => {}
            other => acc.push(other.as_os_str()),
        }
        acc
    });

    if !normalized.starts_with(workspace) {
        return Err(RuntimeError::PathTraversal {
            path: path.to_string(),
        });
    }

    Ok(normalized)
}

/// The file-worker identifies itself through its argv, not through an
/// environment marker. An env marker would have to be injected into the MXC
/// policy, which made every file operation carry the Runtime's environment.
pub(crate) fn running_as_file_worker() -> bool {
    std::env::args().any(|argument| argument == "--file-worker")
}

/// Stage 2: Filesystem validation — canonicalize resolves symlinks,
/// then check the real path still lies within the workspace root.
pub(crate) fn resolve_canonical(path: &Path, workspace: &Path) -> Result<PathBuf> {
    if running_as_file_worker() {
        // The outer Runtime has already performed path preflight and assembled
        // the MXC filesystem policy. The data-plane worker must not resolve
        // host ancestors or discover paths outside its authorized root.
        return Ok(path.to_path_buf());
    }
    let canonical = match path.canonicalize() {
        Ok(canonical) => canonical,
        // ENOENT is absence, not a traversal. Classifying the
        // missing file (or missing parent) as FileNotFound lets REST answer
        // `200 {found:false}` and keeps ELOOP/EACCES/other canonicalize
        // failures as PathTraversal (403). Security boundaries (lexical,
        // in-bounds, openat2) are unchanged.
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => {
            return Err(RuntimeError::FileNotFound(
                path.to_string_lossy().to_string(),
            ));
        }
        Err(_) => {
            return Err(RuntimeError::PathTraversal {
                path: path.to_string_lossy().to_string(),
            });
        }
    };

    let ws_canonical = match workspace.canonicalize() {
        Ok(canonical) => canonical,
        Err(_) => {
            return Err(RuntimeError::WorkspaceNotFound(
                workspace.to_string_lossy().to_string(),
            ));
        }
    };

    if !windows_path_within(&canonical, &ws_canonical) {
        return Err(RuntimeError::SymlinkEscape {
            path: path.to_string_lossy().to_string(),
            resolved: canonical.to_string_lossy().to_string(),
        });
    }

    Ok(canonical)
}

pub(crate) fn windows_path_within(path: &Path, root: &Path) -> bool {
    #[cfg(windows)]
    {
        let normalize = |value: &Path| {
            value
                .to_string_lossy()
                .replace('\\', "/")
                .trim_start_matches("//?/")
                .trim_end_matches('/')
                .to_ascii_lowercase()
        };
        let path = normalize(path);
        let root = normalize(root);
        path == root || path.starts_with(&(root + "/"))
    }
    #[cfg(not(windows))]
    {
        path.starts_with(root)
    }
}
