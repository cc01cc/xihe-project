//! Safe-coding-loop patch application.
//!
//! task-1269: moved verbatim out of `container_runtime.rs` (pure split, no behaviour change).

use super::*;

// ── Patch (PLAN-275 M2) ────────────────────────────────────────────────

pub(super) const PATCH_DIFF_MAX_BYTES: usize = 256 * 1024;

pub(super) fn is_safe_relative_path(path: &str) -> bool {
    !path.is_empty()
        && !path.starts_with('/')
        && !path.starts_with('\\')
        && !path.contains("..")
        && !path.contains('\0')
}

pub(super) fn sha256_hex(data: &[u8]) -> String {
    xihe_runtime::checkpoint_store::sha256_hex_bytes(data)
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct PatchResult {
    pub(super) changed: Vec<String>,
    pub(super) diff: String,
    pub(super) new_hashes: std::collections::HashMap<String, String>,
}

pub(super) struct PreparedPatch {
    pub(super) relative_path: String,
    pub(super) absolute_path: PathBuf,
    pub(super) original_exists: bool,
    pub(super) original_content: String,
    pub(super) content: String,
}

pub(super) fn apply_patch(patches: &[serde_json::Value]) -> Result<PatchResult, RuntimeError> {
    apply_patch_at(Path::new(WORKSPACE), patches)
}

pub(super) fn apply_patch_at(
    workspace: &Path,
    patches: &[serde_json::Value],
) -> Result<PatchResult, RuntimeError> {
    if patches.is_empty() {
        return Err(RuntimeError::InvalidPath("empty patches array".into()));
    }

    let mut prepared = Vec::with_capacity(patches.len());
    let mut seen_paths = std::collections::HashSet::new();

    // Phase 1: validate and compute all new contents before applying any patch.
    for patch in patches {
        let rel_path = patch
            .get("path")
            .and_then(|v| v.as_str())
            .ok_or_else(|| RuntimeError::InvalidPath("missing path in patch".to_string()))?;
        let expected_hash = patch
            .get("expectedHash")
            .and_then(|v| v.as_str())
            .ok_or_else(|| {
                RuntimeError::InvalidPath("missing expectedHash in patch".to_string())
            })?;

        if !is_safe_relative_path(rel_path) {
            return Err(RuntimeError::PathTraversal {
                path: rel_path.to_string(),
            });
        }
        if !seen_paths.insert(rel_path.to_string()) {
            return Err(RuntimeError::InvalidPath(format!(
                "duplicate patch path: {rel_path}"
            )));
        }

        let abs_path = workspace.join(rel_path);
        let original_exists = abs_path.exists();
        let original_content = if original_exists {
            std::fs::read_to_string(&abs_path).map_err(RuntimeError::Io)?
        } else {
            String::new()
        };
        if original_exists {
            let current_hash = sha256_hex(original_content.as_bytes());
            if current_hash != expected_hash {
                return Err(RuntimeError::InvalidPath(format!(
                    "hash mismatch for {rel_path}: expected {expected_hash}, got {current_hash}"
                )));
            }
        } else if !expected_hash.is_empty() {
            return Err(RuntimeError::FileNotFound(format!(
                "file not found for patch: {rel_path}"
            )));
        }

        let hunks = patch
            .get("hunks")
            .and_then(|v| v.as_array())
            .ok_or_else(|| RuntimeError::InvalidPath("missing hunks in patch".to_string()))?;
        if hunks.is_empty() {
            return Err(RuntimeError::InvalidPath(format!(
                "empty hunks for {rel_path}"
            )));
        }

        let mut content = original_content.clone();
        for hunk in hunks {
            let before = hunk.get("before").and_then(|v| v.as_str()).unwrap_or("");
            let after = hunk.get("after").and_then(|v| v.as_str()).unwrap_or("");

            if before.is_empty() && content.is_empty() {
                // New file creation
                content = after.to_string();
            } else if let Some(pos) = content.find(before) {
                content.replace_range(pos..pos + before.len(), after);
            } else {
                return Err(RuntimeError::InvalidPath(format!(
                    "hunk not found in {rel_path}: {before:?}"
                )));
            }
        }

        prepared.push(PreparedPatch {
            relative_path: rel_path.to_string(),
            absolute_path: abs_path,
            original_exists,
            original_content,
            content,
        });
    }

    // Phase 2: apply all patches and restore already-written files on failure.
    let mut applied = Vec::with_capacity(prepared.len());
    for (index, patch) in prepared.iter().enumerate() {
        applied.push(index);
        let write_result = (|| {
            if let Some(parent) = patch.absolute_path.parent() {
                std::fs::create_dir_all(parent)?;
            }
            std::fs::write(&patch.absolute_path, &patch.content)
        })();
        if let Err(error) = write_result {
            if let Err(rollback_error) = rollback_patches(&prepared, &applied) {
                tracing::error!(
                    error = %error,
                    rollback_error = %rollback_error,
                    "patch application and rollback both failed"
                );
                return Err(RuntimeError::Command(format!(
                    "patch failed and rollback failed: {error}; {rollback_error}"
                )));
            }
            return Err(RuntimeError::Io(error));
        }
    }

    let mut changed = Vec::with_capacity(prepared.len());
    let mut new_hashes = std::collections::HashMap::new();
    let mut diff_lines = Vec::new();
    for patch in &prepared {
        let new_hash = sha256_hex(patch.content.as_bytes());
        new_hashes.insert(patch.relative_path.clone(), new_hash);
        changed.push(patch.relative_path.clone());

        // Build a bounded diff so large file contents are never returned in full.
        diff_lines.push(format!("--- a/{}", patch.relative_path));
        diff_lines.push(format!("+++ b/{}", patch.relative_path));
        diff_lines.push(format!("@@ -0,0 +1,{} @@", patch.content.lines().count()));
        let mut diff_bytes = diff_lines.iter().map(|line| line.len() + 1).sum::<usize>();
        let truncation_marker = format!("[diff truncated at {PATCH_DIFF_MAX_BYTES} bytes]");
        let content_limit = PATCH_DIFF_MAX_BYTES.saturating_sub(truncation_marker.len() + 1);
        for line in patch.content.lines() {
            let rendered = format!("+{line}");
            if diff_bytes + rendered.len() + 1 > content_limit {
                diff_lines.push(truncation_marker.clone());
                break;
            }
            diff_bytes += rendered.len() + 1;
            diff_lines.push(rendered);
        }
    }

    let diff = diff_lines.join("\n");
    info!("patch_applied files={}", changed.len());
    Ok(PatchResult {
        changed,
        diff,
        new_hashes,
    })
}

pub(super) fn rollback_patches(
    changes: &[PreparedPatch],
    applied: &[usize],
) -> Result<(), std::io::Error> {
    for index in applied.iter().rev() {
        let patch = &changes[*index];
        if patch.original_exists {
            std::fs::write(&patch.absolute_path, &patch.original_content)?;
        } else if patch.absolute_path.exists() {
            std::fs::remove_file(&patch.absolute_path)?;
        }
    }
    Ok(())
}
