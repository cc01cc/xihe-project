use super::*;

/// Per-workspace fail-closed gate. Mutations must not
/// proceed when the Registry/Manager cross-map diverges for this workspace.
pub(crate) async fn ensure_workspace_consistent(
    app: &AppState,
    ws_id: &str,
) -> Result<(), (StatusCode, Json<Value>)> {
    let issues = app.registry.check_workspace_consistency(ws_id).await;
    if issues.is_empty() {
        return Ok(());
    }
    Err(problem(
        StatusCode::CONFLICT,
        "WORKSPACE_STATE_CONFLICT",
        &format!("workspace cross-map inconsistency: {}", issues.join("; ")),
    ))
}

/// 先定根、再解析: resolve the declared-root boundary for one
/// file request and hand it to the executor (which owns the executable-surface
/// policy).
///
/// A request without `rootId` fails closed with `ROOT_ID_REQUIRED`. A
/// `rootId` is resolved against the declared roots and unknown ids fail closed
/// (`400`, via `fs::select_root_boundary`).
/// There is no read/write split at this layer: the mode matrix lives one layer
/// down (`WorkspaceExecutionRouter::declared_root_operation_support`).
/// `windows-host` serves reads and writes from any declared root and
/// `windows-mxc` does too (policy grants every root, worker routes by
/// `rootId`), while `docker` fails closed with `PER_ROOT_READ_UNSUPPORTED` /
/// `PER_ROOT_EXECUTION_UNSUPPORTED` rather than silently being served from
/// the primary root (serving the wrong root would be a boundary lie).
pub(crate) async fn resolve_request_root(
    app: &AppState,
    ws_id: &str,
    root_id: Option<&str>,
) -> Result<fs::RootBoundary, (StatusCode, Json<Value>)> {
    let root_id = root_id
        .map(str::trim)
        .filter(|value| !value.is_empty())
        .ok_or_else(|| {
            problem(
                StatusCode::BAD_REQUEST,
                "ROOT_ID_REQUIRED",
                "rootId is required",
            )
        })?;
    let _instance = app.registry.get(ws_id).await.ok_or_else(|| {
        problem(
            StatusCode::NOT_FOUND,
            "WORKSPACE_NOT_FOUND",
            "workspace is not materialized in this runtime",
        )
    })?;
    let roots = app
        .workspace_ensurer
        .declared_roots(ws_id)
        .await
        .map_err(map_error)?
        .paths();
    fs::select_root_boundary(&roots, root_id).map_err(map_error)
}

/// A routed read hit a mode that cannot address the declared
/// root (docker/MXC container-path mapping). Fail closed with the same 501 shape
/// as the write gate instead of letting it surface as a generic 500.
pub(crate) fn per_root_read_unsupported(
    workspace_id: &str,
    boundary: &fs::RootBoundary,
    error: &RuntimeError,
) -> (StatusCode, Json<Value>) {
    let root_id = boundary.root_id.as_str();
    let reason = match error {
        RuntimeError::Unsupported { reason, .. } => reason.as_str(),
        _ => "PER_ROOT_READ_UNSUPPORTED",
    };
    warn!(
        "declared-root read not routed workspaceId={} rootId={} reason={}",
        workspace_id, root_id, reason
    );
    problem(
        StatusCode::NOT_IMPLEMENTED,
        "PER_ROOT_READ_UNSUPPORTED",
        &format!("declared root {root_id:?} cannot be served in this runtime build: {reason}"),
    )
}

/// A declared-root write reached a mode that cannot address the
/// root (docker/MXC have no per-root mount mapping). Same 501 shape as the
/// read gate, with the wire code the REST consumers already handle.
pub(crate) fn per_root_write_unsupported(
    workspace_id: &str,
    boundary: &fs::RootBoundary,
    error: &RuntimeError,
) -> (StatusCode, Json<Value>) {
    let root_id = boundary.root_id.as_str();
    let reason = match error {
        RuntimeError::Unsupported { reason, .. } => reason.as_str(),
        _ => "PER_ROOT_WRITE_UNSUPPORTED",
    };
    warn!(
        "declared-root write not routed workspaceId={} rootId={} reason={}",
        workspace_id, root_id, reason
    );
    problem(
        StatusCode::NOT_IMPLEMENTED,
        "PER_ROOT_EXECUTION_UNSUPPORTED",
        &format!("declared root {root_id:?} cannot be written in this execution mode: {reason}"),
    )
}

/// 再解析: authoritative two-stage validation of the request
/// path against its declared root boundary, before the executor dispatch.
/// `FileNotFound` is absence, not a guard failure — the executor owns
/// `found:false` / 404 semantics, so preflight lets it through unchanged.
pub(crate) fn preflight_read_path(
    path: &str,
    boundary: &fs::RootBoundary,
) -> Result<(), (StatusCode, Json<Value>)> {
    match fs::resolve_read_path_for_root(
        path,
        &boundary.host_path.to_string_lossy(),
        &boundary.root_id,
    ) {
        Ok(_) | Err(RuntimeError::FileNotFound(_)) => Ok(()),
        Err(error) => Err(map_error(error)),
    }
}

/// Write-side variant of [`preflight_read_path`].
pub(crate) fn preflight_write_path(
    path: &str,
    boundary: &fs::RootBoundary,
) -> Result<(), (StatusCode, Json<Value>)> {
    fs::resolve_write_path_for_root(
        path,
        &boundary.host_path.to_string_lossy(),
        &boundary.root_id,
    )
    .map(|_| ())
    .map_err(map_error)
}
