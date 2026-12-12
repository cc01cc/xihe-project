use super::*;

pub(crate) fn job_not_found_problem(
    ws_id: &str,
    job_id: &str,
) -> (StatusCode, AxumJson<serde_json::Value>) {
    (
        StatusCode::NOT_FOUND,
        AxumJson(serde_json::json!({
            "type": "https://xihe.dev/problems/job-not-found",
            "title": "Job not found",
            "status": 404,
            "code": "JOB_NOT_FOUND",
            "detail": format!("Job {job_id} not found in workspace {ws_id}"),
            "requestId": xihe_runtime::request_id::current(),
        })),
    )
}

pub(crate) fn is_job_not_found(error: &RuntimeError) -> bool {
    matches!(error, RuntimeError::InvalidPath(message) if message.starts_with("job not found"))
}

pub(crate) async fn workspace_job_status_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
    AxumJson(req): AxumJson<JobStatusRequest>,
) -> Result<AxumJson<serde_json::Value>, (StatusCode, AxumJson<serde_json::Value>)> {
    match direct_attach_job_context(&app, &ws_id).await {
        Ok(Some(_context)) => {
            return match app.job_engine.snapshot(&req.job_id) {
                Ok(snapshot) => Ok(AxumJson(job_snapshot_projection(&req.job_id, &snapshot))),
                Err(error) if job_engine_not_found(&error) => {
                    Err(job_not_found_problem(&ws_id, &req.job_id))
                }
                Err(error) => Err(job_engine_problem(error)),
            };
        }
        Ok(None) => {}
        Err(problem) => return Err(problem),
    }
    match app.router.get_background_process(&ws_id, &req.job_id).await {
        Ok(value) => Ok(AxumJson(value)),
        Err(error) if is_job_not_found(&error) => Err(job_not_found_problem(&ws_id, &req.job_id)),
        Err(error) => Err(runtime_problem(error)),
    }
}

pub(crate) async fn workspace_job_output_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
    AxumJson(req): AxumJson<JobOutputRequest>,
) -> Result<AxumJson<serde_json::Value>, (StatusCode, AxumJson<serde_json::Value>)> {
    let stream = req.stream.as_deref().unwrap_or("stdout");
    let offset = req.offset.map(|value| value as usize);
    let limit = req.limit.map(|value| value as usize);
    match direct_attach_job_context(&app, &ws_id).await {
        Ok(Some(_context)) => {
            return match app
                .job_engine
                .read_output(&req.job_id, stream, offset, limit)
            {
                Ok(chunk) => Ok(AxumJson(job_output_projection(&chunk))),
                Err(JobEngineError::NotFound) => Err(job_not_found_problem(&ws_id, &req.job_id)),
                // Reclaimed output is not an error for CP: `available=false`
                // (CP folds it into JOB_OUTPUT_EXPIRED/LOST).
                Err(JobEngineError::OutputMissing(reason)) => Ok(AxumJson(serde_json::json!({
                    "jobId": req.job_id,
                    "stream": stream,
                    "available": false,
                    "reason": reason,
                }))),
                Err(error) => Err(job_engine_problem(error)),
            };
        }
        Ok(None) => {}
        Err(problem) => return Err(problem),
    }
    match app
        .router
        .read_job_output(&ws_id, &req.job_id, stream, offset, limit)
        .await
    {
        Ok(value) => Ok(AxumJson(value)),
        Err(error) => Err(runtime_problem(error)),
    }
}

/// CP 取消端点直连的 internal 取消通道（与 `/jobs/status` 同形）。
/// 终止走四阶段（SIGTERM → ≤3s 等待 → SIGKILL → 复核）；`failed` = 复核仍存活
/// （终止未确认），由 CP 折叠为 502 `JOB_CANCEL_UNCONFIRMED`，不臆造成功。
pub(crate) async fn workspace_job_cancel_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
    AxumJson(req): AxumJson<JobStatusRequest>,
) -> Result<AxumJson<serde_json::Value>, (StatusCode, AxumJson<serde_json::Value>)> {
    match direct_attach_job_context(&app, &ws_id).await {
        Ok(Some(_context)) => {
            return match app.job_engine.cancel(&req.job_id) {
                Ok(result) => Ok(AxumJson(serde_json::json!({
                    "jobId": req.job_id,
                    // Wire fold kept for CP (`cancelled`/`failed` only); the
                    // richer outcome travels additively.
                    "status": match result.outcome {
                        CancelOutcome::Cancelled => "cancelled",
                        _ => "failed",
                    },
                    "outcome": result.outcome,
                    "changed": result.changed,
                }))),
                Err(JobEngineError::NotFound) => Err(job_not_found_problem(&ws_id, &req.job_id)),
                Err(error) => Err(job_engine_problem(error)),
            };
        }
        Ok(None) => {}
        Err(problem) => return Err(problem),
    }
    match app
        .router
        .cancel_background_process(&ws_id, &req.job_id)
        .await
    {
        Ok(value) => Ok(AxumJson(job_cancel_response(&req.job_id, &value))),
        Err(error) if is_job_not_found(&error) => Err(job_not_found_problem(&ws_id, &req.job_id)),
        Err(error) => Err(runtime_problem(error)),
    }
}

/// `.../jobs/cleanup` reclaims one engine job: terminate when needed, remove the
/// output, report `processes`; the body uses the `CleanupResult` shape.
pub(crate) async fn workspace_job_cleanup_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
    AxumJson(req): AxumJson<JobStatusRequest>,
) -> Result<AxumJson<serde_json::Value>, (StatusCode, AxumJson<serde_json::Value>)> {
    direct_attach_job_context(&app, &ws_id).await?;
    match app.job_engine.cleanup(&req.job_id) {
        Ok(result) => Ok(AxumJson(serde_json::json!({
            "jobId": req.job_id,
            "outcome": result.outcome,
            "reason": result.reason,
            "processes": result.processes,
        }))),
        Err(JobEngineError::NotFound) => Err(job_not_found_problem(&ws_id, &req.job_id)),
        Err(error) => Err(job_engine_problem(error)),
    }
}

/// Engine capabilities in the `BackendCapability` shape, keeping the probe's
/// `reason` key.
pub(crate) async fn workspace_job_capabilities_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
) -> Result<AxumJson<serde_json::Value>, (StatusCode, AxumJson<serde_json::Value>)> {
    let instance = app
        .ensure_workspace(&ws_id)
        .await
        .map_err(runtime_problem)?;
    if instance.execution_mode == "docker" {
        return Err(job_backend_launch_pending_problem(
            "container jobs are served by the Docker backend",
        ));
    }
    let probe = process_guard::probe_direct_attach(process_guard::DirectAttachProbeRequest {
        storage_mode: "direct_attach".to_string(),
        host_path: instance.workspace_path.clone(),
        execution_mode: instance.execution_mode.clone(),
    })
    .await
    .map_err(runtime_problem)?;
    // Capability content is adapter-owned; the host adapter carries
    // `canIsolateFilesystem=false` as the machine-readable "unrestricted"
    // marker.
    let mut capability = if instance.execution_mode == "windows-mxc" {
        xihe_runtime::job_mxc_adapter::mxc_capability(&probe)
    } else {
        xihe_runtime::job_host_adapter::host_capability(&probe)
    };
    if let Some(object) = capability.as_object_mut() {
        let file_projection =
            xihe_runtime::executor::WorkspaceExecutionRouter::file_operations_capability(
                &instance.execution_mode,
                Some(&probe),
            );
        if let Some(file_operations) = file_projection.get("fileOperations") {
            object.insert("fileOperations".to_string(), file_operations.clone());
        }
        object.insert(
            "terminal".to_string(),
            xihe_runtime::terminal::capability(&instance.execution_mode),
        );
    }
    Ok(AxumJson(capability))
}
