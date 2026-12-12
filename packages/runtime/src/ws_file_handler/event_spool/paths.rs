use super::*;

/// The declared root that owns `target`, i.e. the **deepest**
/// root whose normalized path strictly contains it. `None` when no declared root
/// matches (the caller then falls back to the watcher's own root).
///
/// Pure (no IO, no async) so the attribution rule is unit-testable without a
/// watcher, a workspace or a CP stub.
pub(crate) fn deepest_declared_root(
    spec_roots: &[(String, PathBuf)],
    target: &str,
) -> Option<(String, String)> {
    let mut best: Option<(String, String, usize)> = None;
    for (root_id, root_path) in spec_roots {
        let root = normalized_host_path(root_path);
        let Some(relative) = path_relative_to(&root, target) else {
            continue;
        };
        let depth = root.len();
        if best
            .as_ref()
            .map(|(_, _, current)| depth > *current)
            .unwrap_or(true)
        {
            best = Some((root_id.clone(), relative, depth));
        }
    }
    best.map(|(root_id, relative, _)| (root_id, relative))
}

/// Host path → normalized POSIX form used only for comparisons and for the
/// workspace-relative `path` field (Windows canonicalize emits `\\?\`; the
/// contract never carries host paths).
pub(crate) fn normalized_host_path(path: &FsPath) -> String {
    let raw = path.to_string_lossy();
    let stripped = raw.strip_prefix(r"\\?\").unwrap_or(&raw);
    stripped.replace('\\', "/")
}

/// `target` relative to `root`, or `None` when `target` is not strictly inside
/// `root`. Comparison is case-insensitive (Windows); the returned slice keeps the
/// original casing/separators of `target`.
pub(crate) fn path_relative_to(root: &str, target: &str) -> Option<String> {
    if root.is_empty() || target.len() <= root.len() {
        return None;
    }
    let root_lower = root.to_ascii_lowercase();
    let target_lower = target.to_ascii_lowercase();
    if !target_lower.starts_with(&root_lower) {
        return None;
    }
    let rest = &target[root.len()..];
    let rest = rest.strip_prefix('/')?;
    if rest.is_empty() {
        None
    } else {
        Some(rest.to_string())
    }
}

pub(crate) fn snapshot_required_payload() -> serde_json::Value {
    serde_json::json!({
        "kind": SNAPSHOT_REQUIRED.key,
        "source": "runtime",
        "reason": "overflow",
    })
}
