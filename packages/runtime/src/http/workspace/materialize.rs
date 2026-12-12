use super::*;

/// Explicit async materialization trigger.
/// Returns 202 immediately with the current materialization state; the caller
/// polls GET .../status for progress. Reuses the idempotent per-workspace
/// ensure path without blocking on Sandbox creation or image pulls.
pub(crate) async fn workspace_materialize_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
) -> Result<(StatusCode, AxumJson<serde_json::Value>), (StatusCode, AxumJson<serde_json::Value>)> {
    if !xihe_runtime::hydrate::is_safe_workspace_id(&ws_id) {
        return Err(runtime_problem(RuntimeError::InvalidExecutionSpec {
            workspace_id: ws_id.clone(),
            detail: "workspaceId contains invalid route characters".to_string(),
        }));
    }
    let operation_guard = match app.lifecycle.operation_lock().try_lock(&ws_id) {
        Ok(guard) => guard,
        Err(error) => {
            if let Some(status) = app.registry.status(&ws_id).await
                && status.state == xihe_runtime::gateway::MaterializationState::Destroying
            {
                return Err(runtime_problem(RuntimeError::WorkspaceDestroying {
                    workspace_id: ws_id.clone(),
                }));
            }
            return Err(runtime_problem(error));
        }
    };
    let status = app.registry.status(&ws_id).await;
    if status.as_ref().is_some_and(|status| {
        status.state == xihe_runtime::gateway::MaterializationState::Destroying
    }) {
        return Err(runtime_problem(RuntimeError::WorkspaceDestroying {
            workspace_id: ws_id.clone(),
        }));
    }
    // Fast path: already materialized and in sync with CP spec.
    if let Some(status) = status.as_ref()
        && status.state == xihe_runtime::gateway::MaterializationState::Ready
    {
        // The C0 baseline is part of a complete materialization. After a
        // checkpoint cleanup the shadow refs are gone while the workspace stays
        // Ready, so this fast path must still bootstrap a fresh C0 slice
        // (best-effort, same as the spawn path).
        app.refresh_checkpoint_work_tree(&ws_id).await;
        capture_c0_roots(&app, &ws_id).await;
        return Ok((
            StatusCode::ACCEPTED,
            AxumJson(serde_json::to_value(status).map_err(|error| {
                runtime_problem(RuntimeError::WorkspaceMaterializationFailed {
                    workspace_id: ws_id.clone(),
                    detail: format!("serialize workspace status: {error}"),
                })
            })?),
        ));
    }
    // Preserve a completed delete marker while the async CP lookup decides
    // whether this Workspace still exists. For all other states, write the
    // progress marker while holding the operation guard so delete cannot race it.
    let released = status.as_ref().is_some_and(|status| {
        status.state == xihe_runtime::gateway::MaterializationState::Released
    });
    if !released {
        app.lifecycle.begin_materialize(&ws_id).await;
    }
    let app_clone = Arc::clone(&app);
    let ws_id_clone = ws_id.clone();
    tokio::spawn(async move {
        match app_clone.ensure_workspace_with_guard(operation_guard).await {
            Ok(_) => {
                tracing::info!("Explicit materialization completed: ws_id={}", ws_id_clone);
                // C0 initial slice, best-effort. A capture failure (host git
                // missing or below the minimum version, git error, ...) only
                // logs and never blocks or fails materialization; the reserved
                // run id `c0` passes the regular run-id validation unchanged.
                app_clone.refresh_checkpoint_work_tree(&ws_id_clone).await;
                capture_c0_roots(&app_clone, &ws_id_clone).await;
            }
            Err(error) => {
                tracing::warn!(
                    "Explicit materialization failed: ws_id={} error={}",
                    ws_id_clone,
                    error
                );
            }
        }
    });
    let status = app.registry.status(&ws_id).await.ok_or_else(|| {
        runtime_problem(RuntimeError::WorkspaceMaterializationFailed {
            workspace_id: ws_id.clone(),
            detail: "materialization trigger accepted but status unavailable".to_string(),
        })
    })?;
    Ok((
        StatusCode::ACCEPTED,
        AxumJson(serde_json::to_value(status).map_err(|error| {
            runtime_problem(RuntimeError::WorkspaceMaterializationFailed {
                workspace_id: ws_id.clone(),
                detail: format!("serialize workspace status: {error}"),
            })
        })?),
    ))
}

pub(crate) async fn capture_c0_roots(app: &Arc<AppState>, workspace_id: &str) {
    for (root_id, _) in app.checkpoints.declared_roots(workspace_id) {
        if root_id.ends_with(":git") {
            continue;
        }
        match app
            .checkpoints
            .capture_for_root(
                workspace_id,
                &root_id,
                C0_RUN_ID,
                "materialize",
                "materialize",
                false,
            )
            .await
        {
            Ok(outcome) => tracing::info!(
                workspace_id = %workspace_id,
                root_id = %root_id,
                no_change = outcome.no_change,
                slice_ref = outcome.slice_ref.as_deref().unwrap_or("none"),
                "C0 checkpoint capture completed"
            ),
            Err(error) => tracing::warn!(
                workspace_id = %workspace_id,
                root_id = %root_id,
                error = ?error,
                "C0 checkpoint capture skipped (materialization unaffected)"
            ),
        }
    }
}

pub(crate) fn registration_invalid(
    workspace_id: &str,
    detail: impl Into<String>,
) -> (StatusCode, AxumJson<serde_json::Value>) {
    runtime_problem(RuntimeError::InvalidPath(format!(
        "workspace {workspace_id}: {}",
        detail.into()
    )))
}
