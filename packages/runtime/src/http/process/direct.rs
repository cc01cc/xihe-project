use super::*;

/// Resolved context for a non-Docker workspace's job routes: the execution
/// mode and the materialized workspace path must come from the same locked
/// materialization (a concurrent mode switch must not route a stale path).
pub(crate) struct DirectAttachJobContext {
    pub(crate) mode: String,
    pub(crate) workspace_path: String,
}

/// Resolves the workspace job context; `Ok(None)` means the Docker path.
/// Materialization errors are preserved so callers fail closed.
pub(crate) async fn direct_attach_job_context(
    app: &Arc<AppState>,
    ws_id: &str,
) -> Result<Option<DirectAttachJobContext>, (StatusCode, AxumJson<serde_json::Value>)> {
    let instance = app.ensure_workspace(ws_id).await.map_err(runtime_problem)?;
    if instance.execution_mode == "docker" {
        Ok(None)
    } else {
        Ok(Some(DirectAttachJobContext {
            mode: instance.execution_mode,
            workspace_path: instance.workspace_path,
        }))
    }
}

pub(crate) fn job_engine_not_found(error: &JobEngineError) -> bool {
    matches!(error, JobEngineError::NotFound)
}
