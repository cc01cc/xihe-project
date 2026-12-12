use super::*;

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub(crate) struct MxcGrantedRoots {
    pub(crate) readonly: Vec<PathBuf>,
    pub(crate) readwrite: Vec<PathBuf>,
}

/// Split the primary workspace and declared roots by access.
///
/// Path de-duplication is case-insensitive on Windows (the same physical root
/// must not appear in both MXC lists); a write declaration wins over a read
/// declaration for the same path and the promotion is logged.
pub(crate) fn mxc_granted_roots(workspace: &Path, roots: &ResolvedRoots) -> MxcGrantedRoots {
    let mut grants = MxcGrantedRoots::default();
    let workspace_access = if roots.isolation.is_scoped() {
        None
    } else {
        Some(RootAccess::Write)
    };
    if let Some(access) = workspace_access {
        add_grant(&mut grants, workspace.to_path_buf(), access, "workspace");
    }
    for root in &roots.roots {
        let trimmed = root.host_path.trim();
        if trimmed.is_empty() {
            continue;
        }
        let path = PathBuf::from(trimmed);
        if path.is_absolute() {
            add_grant(&mut grants, path, root.access, &root.root_id);
        }
    }
    grants
}

pub(crate) fn add_grant(
    grants: &mut MxcGrantedRoots,
    path: PathBuf,
    access: RootAccess,
    root_id: &str,
) {
    let key = grant_key(&path);
    if grants
        .readwrite
        .iter()
        .any(|existing| grant_key(existing) == key)
    {
        if !grants
            .readonly
            .iter()
            .any(|existing| grant_key(existing) == key)
        {
            tracing::debug!(root_id, path = %path.display(), "MXC write grant already present");
        }
        return;
    }
    if access.is_write() {
        if let Some(index) = grants
            .readonly
            .iter()
            .position(|existing| grant_key(existing) == key)
        {
            grants.readonly.remove(index);
            tracing::warn!(
                root_id,
                path = %path.display(),
                "MXC root declared both read and write; promoting to write"
            );
        }
        grants.readwrite.push(path);
    } else if !grants
        .readonly
        .iter()
        .any(|existing| grant_key(existing) == key)
    {
        grants.readonly.push(path);
    }
}

pub(crate) fn grant_key(path: &Path) -> String {
    path.to_string_lossy()
        .replace('/', "\\")
        .trim_end_matches('\\')
        .to_lowercase()
}

/// Capability snapshot for the MXC backend; `canIsolateFilesystem=true` is
/// the only difference from the host adapter, because capability content is
/// adapter-owned.
pub fn mxc_capability(
    probe: &crate::process_guard::BackendCapabilitySnapshot,
) -> serde_json::Value {
    serde_json::json!({
        "backendKind": probe.backend_kind,
        "backendRevision": probe.backend_revision,
        "maturity": probe.maturity,
        "executionMode": probe.execution_mode,
        "canStart": true,
        "canCancel": true,
        "canStreamOutput": true,
        "canIsolateFilesystem": true,
        "available": probe.available,
        "unavailableReason": probe.reason,
        "reason": probe.reason,
    })
}
