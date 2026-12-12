//! Declared-root selection: pick the root a path operation resolves inside before
//! resolving the path itself.

use std::path::{Path, PathBuf};

use crate::error::{Result, RuntimeError};

/// Declared root selected for one path operation: the root is chosen first and
/// only then is the path resolved inside it. `host_path` is that root's host
/// path and becomes the resolution boundary for both validation stages.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RootBoundary {
    /// Selected declared root id. Root routing is always explicit.
    pub root_id: String,
    /// Host path of the selected root — pass this as the `workspace` argument
    /// of `resolve_read_path_for_root` / `resolve_write_path_for_root`.
    pub host_path: PathBuf,
}

/// Select the declared root boundary for one path operation.
///
/// * `roots` — the declared `(root_id, host_path)` set. Order is not authority.
/// * `root_id` — the declared root with that id; its hostPath becomes the
///   boundary. Unknown ids, blank ids, and empty/relative hostPaths all fail
///   closed (`InvalidPath`).
///
/// A relative path declared in root A must never resolve into root B: the
/// returned boundary is the single source of truth handed to the two-stage
/// resolution.
pub fn select_root_boundary(roots: &[(String, String)], root_id: &str) -> Result<RootBoundary> {
    if root_id.trim().is_empty() {
        return Err(RuntimeError::InvalidPath("ROOT_ID_REQUIRED".into()));
    }
    if root_id != root_id.trim()
        || root_id.contains('/')
        || root_id.contains('\\')
        || root_id.contains("..")
    {
        return Err(RuntimeError::InvalidPath(
            "rootId must be an opaque root identifier".into(),
        ));
    }
    let (_, host_path) = roots
        .iter()
        .find(|(id, _)| id == root_id)
        .ok_or_else(|| RuntimeError::InvalidPath(format!("unknown rootId {root_id:?}")))?;
    if host_path.trim().is_empty() {
        return Err(RuntimeError::InvalidPath(format!(
            "declared root {root_id:?} has an empty hostPath"
        )));
    }
    let raw = Path::new(host_path.trim());
    let text = raw.to_string_lossy().replace('\\', "/");
    if text.starts_with("//") || text.split('/').any(|part| part == "..") {
        return Err(RuntimeError::InvalidPath(format!(
            "declared root {root_id:?} hostPath is ambiguous: {host_path:?}"
        )));
    }
    let path = PathBuf::from(host_path.trim());
    if !path.is_absolute() {
        return Err(RuntimeError::InvalidPath(format!(
            "declared root {root_id:?} hostPath is not absolute: {host_path:?}"
        )));
    }
    let canonical = path.canonicalize().map_err(|_| {
        RuntimeError::WorkspaceNotFound(format!(
            "declared root {root_id:?} is unavailable: {host_path:?}"
        ))
    })?;
    if !canonical.is_dir() {
        return Err(RuntimeError::InvalidPath(format!(
            "declared root {root_id:?} is not a directory: {host_path:?}"
        )));
    }
    Ok(RootBoundary {
        root_id: root_id.to_string(),
        host_path: canonical,
    })
}

/// Reject malformed root ids before resolution so a bad id fails closed.
pub(crate) fn reject_malformed_root_id(root_id: &str) -> Result<()> {
    if root_id.trim().is_empty() {
        return Err(RuntimeError::InvalidPath("ROOT_ID_REQUIRED".into()));
    }
    if root_id != root_id.trim()
        || root_id.contains('/')
        || root_id.contains('\\')
        || root_id.contains("..")
    {
        return Err(RuntimeError::InvalidPath(
            "rootId must be an opaque root identifier".into(),
        ));
    }
    Ok(())
}
