use super::*;

/// Resolve a path for read operations.
/// Two-stage check: lexical ⇒ filesystem (canonicalize).
pub fn resolve_read_path(path: &str, workspace: &str) -> Result<PathBuf> {
    let ws = Path::new(workspace);
    let normalized = lexically_safe(path, ws)?;
    resolve_canonical(&normalized, ws)
}

/// 先定根、再解析: resolve a read path against the DECLARED
/// ROOT boundary. `workspace` must be the declared root's host path (see
/// [`select_root_boundary`]). The two-stage validation is unchanged; the
/// boundary root is always the explicitly selected declaration. `root_id` is
/// validated (blank ids fail closed) and carried as the attribution.
pub fn resolve_read_path_for_root(path: &str, workspace: &str, root_id: &str) -> Result<PathBuf> {
    reject_malformed_root_id(root_id)?;
    let ws = Path::new(workspace);
    let normalized = lexically_safe(path, ws)?;
    resolve_canonical(&normalized, ws)
}

/// Resolve a path for write operations.
/// Since the target file may not exist yet, we canonicalize the first existing
/// ancestor directory instead, then re-check the ancestor lies within workspace.
pub fn resolve_write_path(path: &str, workspace: &str) -> Result<PathBuf> {
    let ws = Path::new(workspace);
    let target = lexically_safe(path, ws)?;
    let mut ancestor = target
        .parent()
        .ok_or_else(|| RuntimeError::InvalidPath("no parent".into()))?;
    while !ancestor.exists() {
        ancestor = ancestor
            .parent()
            .ok_or_else(|| RuntimeError::InvalidPath("no parent".into()))?;
    }
    resolve_canonical(ancestor, ws)?;
    Ok(target)
}

/// 先定根、再解析: write-side variant of
/// [`resolve_read_path_for_root`] — same declared-root boundary semantics.
pub fn resolve_write_path_for_root(path: &str, workspace: &str, root_id: &str) -> Result<PathBuf> {
    reject_malformed_root_id(root_id)?;
    let ws = Path::new(workspace);
    let target = lexically_safe(path, ws)?;

    let mut ancestor = target
        .parent()
        .ok_or_else(|| RuntimeError::InvalidPath("no parent".into()))?;
    while !ancestor.exists() {
        ancestor = ancestor
            .parent()
            .ok_or_else(|| RuntimeError::InvalidPath("no parent".into()))?;
    }

    resolve_canonical(ancestor, ws)?;
    Ok(target)
}

#[cfg(target_os = "linux")]
#[allow(dead_code)]
pub(crate) fn secure_beneath_check(path: &str, workspace: &str) -> Result<()> {
    use std::os::unix::io::AsFd;
    // Lexical already done by caller; now use openat2 to verify no symlink escape
    let ws_file = std::fs::File::open(workspace).map_err(|e| RuntimeError::Io(e))?;
    let ws_fd = ws_file.as_fd();
    // Relative path inside workspace (strip leading / if any, lexical already ensures no absolute)
    let rel = Path::new(path);
    // Try to open with RESOLVE_BENEATH | RESOLVE_NO_SYMLINKS | RESOLVE_NO_MAGICLINKS | RESOLVE_NO_XDEV
    let flags = rustix_fs::OFlags::empty();
    let mode = rustix_fs::Mode::empty();
    let resolve = rustix_fs::ResolveFlags::BENEATH
        | rustix_fs::ResolveFlags::NO_SYMLINKS
        | rustix_fs::ResolveFlags::NO_MAGICLINKS;
    match rustix_fs::openat2(ws_fd, rel, flags, mode, resolve) {
        Ok(_) => Ok(()),
        Err(e) => {
            if e == rustix::io::Errno::NOSYS || e == rustix::io::Errno::INVAL {
                return Err(RuntimeError::InvalidPath(format!(
                    "openat2 not supported: {e} – blocked"
                )));
            }
            // If file doesn't exist, we check parent instead
            if e == rustix::io::Errno::NOENT {
                if let Some(parent) = rel.parent() {
                    if parent.as_os_str().is_empty() {
                        return Ok(());
                    }
                    return secure_beneath_check(parent.to_str().unwrap_or("."), workspace);
                }
                return Ok(());
            }
            // Symlink escape or outside -> map to SymlinkEscape
            Err(RuntimeError::SymlinkEscape {
                path: path.to_string(),
                resolved: format!("openat2 blocked: {e}"),
            })
        }
    }
}

#[cfg(target_os = "linux")]
#[allow(dead_code)]
pub(crate) fn secure_write_beneath(path: &str, workspace: &str) -> Result<PathBuf> {
    let target = lexically_safe(path, Path::new(workspace))?;
    // Verify parent/target stays beneath via openat2
    secure_beneath_check(path, workspace)?;
    // Also verify existing target if exists is not symlink outside
    if target.exists() {
        // Check via openat2 again with NO_SYMLINKS should fail if symlink
        secure_beneath_check(path, workspace)?;
    }
    Ok(target)
}

#[cfg(not(target_os = "linux"))]
#[allow(dead_code)]
pub(crate) fn secure_write_beneath(path: &str, workspace: &str) -> Result<PathBuf> {
    // Fallback to lexical + canonical ancestor check on non-linux (should not happen in container)
    resolve_write_path(path, workspace)
}

pub fn strip_workspace<'a>(full_path: &'a Path, workspace: &str) -> &'a Path {
    if let Ok(relative) = full_path.strip_prefix(workspace) {
        return relative;
    }

    // Windows canonicalize() uses the extended \\?\ prefix. Compare against
    // a canonical workspace as well so callers still receive relative paths.
    #[cfg(windows)]
    if let Ok(canonical_workspace) = Path::new(workspace).canonicalize()
        && let Ok(relative) = full_path.strip_prefix(canonical_workspace)
    {
        return relative;
    }

    full_path
}

pub(crate) fn to_rfc3339(time: std::time::SystemTime) -> String {
    let dt: DateTime<Utc> = time.into();
    dt.to_rfc3339()
}

/// Check if the container file service socket exists for this workspace.
pub(crate) fn file_socket_path(workspace: &str) -> PathBuf {
    Path::new(workspace).join(".xihe-file.sock")
}
