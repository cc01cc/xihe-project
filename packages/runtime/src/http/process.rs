//! process / job 路由族（自 `main.rs` 原样搬移，task-1262 刀 4）。
//!
//! 含 Workspace job 的 status/output/cancel/cleanup/capabilities/start、直连 job 的启动与
//! 上下文推导、job 快照与输出的 CP 投影，以及该族的请求类型。函数体零改动；仅把顶层项
//! 改为 `pub(crate)` 并补齐 use。

use std::sync::Arc;

use axum::Json as AxumJson;
use axum::extract::{Path, State};
use axum::http::StatusCode;
use serde::Deserialize;

use xihe_runtime::error::RuntimeError;
use xihe_runtime::job_engine::{CancelOutcome, JobEngineError, JobSnapshot, JobStatus};
use xihe_runtime::process_guard;
use xihe_runtime::process_guard::DirectAttachProbeRequest;

use crate::AppState;
use crate::runtime_problem;

/// PLAN-0344 T1.2：CP 续看/对账用的内部 job 读路径（不经 MCP 工具面，
/// 避免向 Agent 暴露字节游标协议）。
#[derive(Debug, Deserialize)]
pub struct JobStatusRequest {
    #[serde(rename = "jobId")]
    pub(crate) job_id: String,
}

#[derive(Debug, Deserialize)]
pub struct JobOutputRequest {
    #[serde(rename = "jobId")]
    pub(crate) job_id: String,
    #[serde(default)]
    pub(crate) stream: Option<String>,
    #[serde(default)]
    pub(crate) offset: Option<u64>,
    #[serde(default)]
    pub(crate) limit: Option<u64>,
}

/// Internal job-start request from CP. `jobId` is the canonical Workspace Job identity.
#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct JobStartRequest {
    /// Canonical Workspace Job identity.
    pub job_id: String,
    pub command: String,
    #[serde(default)]
    pub args: Vec<String>,
    /// `0` means "no timeout", matching the MCP `start_background_process`
    /// contract (container `resolve_job_timeout` maps `Some(0)` to unlimited).
    #[serde(default)]
    pub timeout_secs: u64,
    /// Working directory for the process. Direct-attach host and MXC adapters
    /// consume it; the Docker background-process path cannot carry it and
    /// returns an explicit unsupported result when it is provided.
    #[serde(default)]
    pub cwd: Option<String>,
    /// Environment overrides for the process. Direct-attach host and MXC
    /// adapters consume it after checking `env_allowlist`; the Docker
    /// background-process path cannot carry it and returns an explicit
    /// unsupported result when it is provided.
    #[serde(default)]
    pub env: Option<std::collections::BTreeMap<String, String>>,
    /// CP-authorized env keys. It stays separate from `env` so Runtime never
    /// derives the policy from the values it is asked to inject.
    #[serde(default)]
    pub env_allowlist: Vec<String>,
    /// D-1982: the CP-frozen root set for a `scoped` run. Absent = workspace mode.
    #[serde(default)]
    pub root_grants: Option<Vec<xihe_runtime::run_scope::RootGrant>>,
    /// The Run's frozen working root. Required when `cwd` is omitted; a
    /// relative cwd is resolved against it.
    #[serde(default)]
    pub working_root_id: Option<String>,
}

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

/// PLAN-0366 T1.3：CP 取消端点直连的 internal 取消通道（与 `/jobs/status` 同形）。
/// 复用既有四阶段终止（SIGTERM → ≤3s 等待 → SIGKILL → 复核）；`failed` = 复核仍存活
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
                    // 0390 outcome travels additively.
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

/// PLAN-0393: `.../jobs/cleanup` — reclaims one engine job (terminate when
/// needed, remove output, report `processes`); PLAN-0390 `CleanupResult` shape.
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

/// PLAN-0393 decision #15/#16: engine capabilities in the 0390
/// `BackendCapability` shape, keeping the probe's legacy `reason` key.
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
            "container jobs are served by the Docker backend (PLAN-0392)",
        ));
    }
    let probe = process_guard::probe_direct_attach(process_guard::DirectAttachProbeRequest {
        storage_mode: "direct_attach".to_string(),
        host_path: instance.workspace_path.clone(),
        execution_mode: instance.execution_mode.clone(),
    })
    .await
    .map_err(runtime_problem)?;
    // Capability content is adapter-owned (PLAN-0393 decision #15); the host
    // adapter carries `canIsolateFilesystem=false` as the machine-readable
    // "unrestricted" marker.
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

/// `timed_out` is the engine/0390 word; the wire keeps `timeout` for CP.
pub(crate) fn job_wire_status(status: JobStatus) -> &'static str {
    match status {
        JobStatus::TimedOut => "timeout",
        other => other.as_str(),
    }
}

/// PLAN-0390/0393 §路由投影表: keep the keys CP already reads (`jobId`,
/// `status`, `exitCode`, `createdAt`) and add the 0390 keys additively.
/// Transport details (pid, policy path, tier) are never projected.
pub(crate) fn job_snapshot_projection(job_id: &str, snapshot: &JobSnapshot) -> serde_json::Value {
    serde_json::json!({
        "jobId": job_id,
        "status": job_wire_status(snapshot.status),
        "exitCode": snapshot.exit_code,
        "createdAt": snapshot.started_at,
        "startedAt": snapshot.started_at,
        "finishedAt": snapshot.finished_at,
        "stdoutBytes": snapshot.stdout_bytes,
        "stderrBytes": snapshot.stderr_bytes,
        "truncated": snapshot.truncated,
        "cleanupStatus": snapshot.cleanup_status,
    })
}

pub(crate) fn job_output_projection(
    chunk: &xihe_runtime::job_engine::OutputChunk,
) -> serde_json::Value {
    serde_json::json!({
        "available": true,
        "stream": chunk.stream,
        "offset": chunk.offset,
        "nextOffset": chunk.next_offset,
        "sizeBytes": chunk.size_bytes,
        "truncated": chunk.truncated,
        "data": chunk.data,
    })
}

pub(crate) fn job_engine_problem(
    error: JobEngineError,
) -> (StatusCode, AxumJson<serde_json::Value>) {
    let status = match error {
        JobEngineError::LaunchPending(_) => StatusCode::NOT_IMPLEMENTED,
        JobEngineError::NotFound => StatusCode::NOT_FOUND,
        JobEngineError::Unavailable(_)
        | JobEngineError::InvalidPath(_)
        | JobEngineError::OutputMissing(_)
        | JobEngineError::Unsupported(_) => StatusCode::BAD_GATEWAY,
        // task-204: a policy refusal is a deliberate "not allowed with this artifact",
        // not a broken backend, so it must not read as 502 RUNTIME_UNAVAILABLE.
        JobEngineError::PolicyDenied(_) => StatusCode::CONFLICT,
    };
    (
        status,
        AxumJson(serde_json::json!({
            "type": "https://xihe.dev/problems/job-engine",
            "title": status.canonical_reason().unwrap_or("Job Engine Error"),
            "status": status.as_u16(),
            "code": error.code(),
            "detail": error.reason(),
            "requestId": xihe_runtime::request_id::current(),
        })),
    )
}

/// 取消结果折叠：容器侧返回 `{"status":"cancelled"|"failed"}`；
/// 缺失/未知状态一律按 `failed`（终止未确认）上报。
pub(crate) fn job_cancel_response(job_id: &str, value: &serde_json::Value) -> serde_json::Value {
    let status = match value.get("status").and_then(|value| value.as_str()) {
        Some("cancelled") => "cancelled",
        _ => "failed",
    };
    serde_json::json!({"jobId": job_id, "status": status})
}

/// PLAN-0390: normalize the `start_background_process` result into the opaque
/// job id string. The executor currently returns a bare `String`, but the
/// contract allows a future object payload, so accept a string `Value`, an
/// object with `jobId`, or an object with snake_case `job_id`; anything else
/// falls back to the raw `Value` rendering.
pub(crate) fn normalize_job_id(value: &serde_json::Value) -> String {
    if let Some(id) = value.as_str() {
        return id.to_string();
    }
    if let Some(id) = value
        .get("jobId")
        .or_else(|| value.get("job_id"))
        .and_then(|inner| inner.as_str())
    {
        return id.to_string();
    }
    value.to_string()
}

/// PLAN-0390: `PROCESS_BACKEND_LAUNCH_PENDING` is not a client error — the
/// direct-attach backend adapter is not implemented yet. Map it to 501 with the
/// same Problem-Details shape as `runtime_problem`, carrying the reason as the
/// `detail` message.
pub(crate) fn job_backend_launch_pending_problem(
    reason: &str,
) -> (StatusCode, AxumJson<serde_json::Value>) {
    let status = StatusCode::NOT_IMPLEMENTED;
    (
        status,
        AxumJson(serde_json::json!({
            "type": "https://xihe.dev/problems/job-backend-launch-pending",
            "title": status.canonical_reason().unwrap_or("Not Implemented"),
            "status": status.as_u16(),
            "code": "JOB_BACKEND_LAUNCH_PENDING",
            "detail": reason,
            "requestId": xihe_runtime::request_id::current(),
        })),
    )
}

/// PLAN-0390: CP-facing job start path. Reuses the MCP background-process
/// launcher; the workspace's backend decides whether the job can actually run.
pub(crate) async fn workspace_job_start_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
    AxumJson(req): AxumJson<JobStartRequest>,
) -> Result<(StatusCode, AxumJson<serde_json::Value>), (StatusCode, AxumJson<serde_json::Value>)> {
    let JobStartRequest {
        job_id,
        command,
        args,
        timeout_secs,
        cwd,
        env,
        env_allowlist,
        root_grants,
        working_root_id,
    } = req;
    // PLAN-0393 T1.8: non-Docker workspaces start through the process job
    // engine; Docker keeps the container launcher.
    if let Some(context) = direct_attach_job_context(&app, &ws_id).await? {
        // Workspace-scoped jobs have no Run snapshot to resolve; they keep the
        // established workspace-path cwd. Run-scoped jobs must name the frozen
        // working root instead of falling back to a first/primary root.
        if working_root_id.is_none() && root_grants.is_none() {
            return start_direct_attach_job(
                &app,
                &ws_id,
                &context.mode,
                &context.workspace_path,
                &job_id,
                &command,
                args,
                cwd,
                env,
                env_allowlist,
                timeout_secs,
            )
            .await;
        }
        let working_root_for_start = working_root_id.clone();
        let working_root_for_scope = working_root_id.clone();
        let root_grants_for_scope = root_grants.clone();
        let app_for_start = app.clone();
        let start = async move {
            let roots = app_for_start
                .workspace_ensurer
                .declared_roots(&ws_id)
                .await
                .map_err(runtime_problem)?;
            let marker = working_root_for_start.as_deref().ok_or_else(|| {
                runtime_problem(RuntimeError::InvalidPath("ROOT_ID_REQUIRED".into()))
            })?;
            let boundary = xihe_runtime::fs::select_root_boundary(&roots.paths(), marker)
                .map_err(runtime_problem)?;
            let cwd = match cwd {
                Some(value) if value.trim().is_empty() => {
                    boundary.host_path.to_string_lossy().into_owned()
                }
                Some(value) if std::path::Path::new(&value).is_absolute() => value,
                Some(value) => {
                    if value.split(['/', '\\']).any(|part| part == "..") {
                        return Err(runtime_problem(RuntimeError::InvalidPath(
                            "CWD_INVALID".into(),
                        )));
                    }
                    boundary
                        .host_path
                        .join(value)
                        .to_string_lossy()
                        .into_owned()
                }
                None => boundary.host_path.to_string_lossy().into_owned(),
            };
            let scope = xihe_runtime::call_scope::narrow_to_cwd(&roots, &cwd).map_err(|error| {
                runtime_problem(RuntimeError::InvalidPath(format!("call scope {error}")))
            })?;
            let cwd_root = scope.roots.roots.first().ok_or_else(|| {
                runtime_problem(RuntimeError::InvalidPath("CWD_ROOT_REQUIRED".into()))
            })?;
            if cwd_root.root_id != boundary.root_id {
                return Err(runtime_problem(RuntimeError::InvalidPath(format!(
                    "CWD_ROOT_MISMATCH: cwd selects rootId={} but the working root is {}",
                    cwd_root.root_id, boundary.root_id
                ))));
            }
            let canonical_cwd = std::path::Path::new(&cwd).canonicalize().map_err(|error| {
                runtime_problem(RuntimeError::InvalidPath(format!(
                    "CWD_INVALID: {}",
                    error.kind()
                )))
            })?;
            if !canonical_cwd.is_dir() {
                return Err(runtime_problem(RuntimeError::InvalidPath(
                    "CWD_INVALID: cwd is not a directory".into(),
                )));
            }
            let canonical_text = canonical_cwd.to_string_lossy();
            let boundary_text = boundary.host_path.to_string_lossy();
            let normalized_cwd = xihe_runtime::call_scope::normalize_path(&canonical_text)
                .map_err(|error| runtime_problem(RuntimeError::InvalidPath(error.to_string())))?;
            let normalized_root = xihe_runtime::call_scope::normalize_path(&boundary_text)
                .map_err(|error| runtime_problem(RuntimeError::InvalidPath(error.to_string())))?;
            if !xihe_runtime::call_scope::path_within(&normalized_cwd, &normalized_root) {
                return Err(runtime_problem(RuntimeError::InvalidPath(format!(
                    "CWD_OUTSIDE_ROOT: cwd must remain inside rootId={}",
                    boundary.root_id
                ))));
            }
            let cwd = canonical_cwd.to_string_lossy().into_owned();
            start_direct_attach_job(
                &app_for_start,
                &ws_id,
                &context.mode,
                &context.workspace_path,
                &job_id,
                &command,
                args,
                Some(cwd),
                env,
                env_allowlist,
                timeout_secs,
            )
            .await
        };
        let scoped = async move {
            match root_grants_for_scope {
                Some(grants) => xihe_runtime::run_scope::scope_root_grants(grants, start).await,
                None => start.await,
            }
        };
        return match working_root_for_scope {
            Some(root_id) => xihe_runtime::run_scope::scope_working_root(root_id, scoped).await,
            None => scoped.await,
        };
    }
    if root_grants.is_some() {
        return Err(job_backend_launch_pending_problem(
            "scoped root grants require a direct-attach backend",
        ));
    }
    // `timeout_secs == 0` stays `Some(0)` so the container treats it as
    // unlimited (matching the MCP tool contract).
    match app
        .router
        .start_background_process(&ws_id, &command, args, Some(timeout_secs))
        .await
    {
        Ok(runtime_job_id) => {
            let runtime_job_id = normalize_job_id(&serde_json::Value::String(runtime_job_id));
            Ok((
                StatusCode::ACCEPTED,
                AxumJson(serde_json::json!({
                    "jobId": job_id,
                    "runtimeJobId": runtime_job_id,
                    "status": "running",
                    "bootId": app.boot_id,
                })),
            ))
        }
        Err(RuntimeError::Unsupported { reason, .. })
            if reason == "PROCESS_BACKEND_LAUNCH_PENDING" =>
        {
            Err(job_backend_launch_pending_problem(&reason))
        }
        Err(error) => Err(runtime_problem(error)),
    }
}

/// PLAN-0393 T1.8: start a job on a non-Docker workspace through the process
/// job engine. `windows-mxc` stays fail-closed until PLAN-0394 assembles the
/// MXC policy artifact; it never downgrades to bare host execution.
#[allow(clippy::too_many_arguments)]
pub(crate) async fn start_direct_attach_job(
    app: &Arc<AppState>,
    ws_id: &str,
    mode: &str,
    workspace_path: &str,
    job_id: &str,
    command: &str,
    args: Vec<String>,
    cwd: Option<String>,
    env: Option<std::collections::BTreeMap<String, String>>,
    env_allowlist: Vec<String>,
    timeout_secs: u64,
) -> Result<(StatusCode, AxumJson<serde_json::Value>), (StatusCode, AxumJson<serde_json::Value>)> {
    if mode == "windows-mxc" {
        // PLAN-0394: probe first; the policy artifact is assembled by the MXC
        // adapter into this job's output directory. A missing or unavailable
        // backend stays fail-closed (never downgrades to bare host execution).
        let probe = process_guard::probe_direct_attach(DirectAttachProbeRequest {
            storage_mode: "direct_attach".to_string(),
            host_path: workspace_path.to_string(),
            execution_mode: mode.to_string(),
        })
        .await
        .map_err(runtime_problem)?;
        if !probe.available {
            return Err(job_backend_launch_pending_problem(
                probe
                    .reason
                    .as_deref()
                    .unwrap_or("MXC backend is not available"),
            ));
        }
        let plan = build_direct_attach_mxc_plan(
            app,
            ws_id,
            workspace_path,
            job_id,
            command,
            args,
            cwd,
            env.unwrap_or_default(),
            timeout_secs,
        )
        .await
        .map_err(job_engine_problem)?;
        return match app.job_engine.start_in_workspace(Some(ws_id), job_id, plan) {
            Ok(_handle) => Ok((
                StatusCode::ACCEPTED,
                AxumJson(serde_json::json!({
                    "jobId": job_id,
                    "runtimeJobId": job_id,
                    "status": "running",
                    "bootId": app.boot_id,
                })),
            )),
            Err(error) => Err(job_engine_problem(error)),
        };
    }
    // PLAN-0395: unrestricted host plan; the adapter owns the mapping and the
    // "not an isolation boundary" marker. Switching to this mode is the
    // owner/admin decision CP records; the Runtime adds an audit line.
    let plan = xihe_runtime::job_host_adapter::build_host_job(
        xihe_runtime::job_host_adapter::HostJobRequest {
            workspace_path: workspace_path.to_string(),
            command: command.to_string(),
            args,
            cwd,
            env: env.unwrap_or_default(),
            env_allowlist,
            timeout_secs,
        },
        &app.job_engine.output_dir(job_id),
    )
    .map_err(job_engine_problem)?;
    tracing::warn!(
        workspace_id = %workspace_path,
        job_id = %job_id,
        backend_kind = plan.backend_kind,
        policy_artifact = ?plan.policy_artifact,
        "PLAN-0395: starting an unrestricted host job (no filesystem isolation)"
    );
    match app.job_engine.start_in_workspace(Some(ws_id), job_id, plan) {
        Ok(_handle) => Ok((
            StatusCode::ACCEPTED,
            AxumJson(serde_json::json!({
                "jobId": job_id,
                "runtimeJobId": job_id,
                "status": "running",
                "bootId": app.boot_id,
            })),
        )),
        Err(error) => Err(job_engine_problem(error)),
    }
}

/// Resolve the root declarations before building the policy. A fetch failure
/// is a policy denial: falling back to the legacy whole-workspace grant would
/// turn an unavailable `scoped` declaration into a writable workspace.
#[allow(clippy::too_many_arguments)]
async fn build_direct_attach_mxc_plan(
    app: &Arc<AppState>,
    ws_id: &str,
    workspace_path: &str,
    job_id: &str,
    command: &str,
    args: Vec<String>,
    cwd: Option<String>,
    env: std::collections::BTreeMap<String, String>,
    timeout_secs: u64,
) -> Result<xihe_runtime::job_engine::LaunchPlan, xihe_runtime::job_engine::JobEngineError> {
    let roots = app
        .workspace_ensurer
        .declared_roots(ws_id)
        .await
        .map_err(|error| {
            xihe_runtime::job_engine::JobEngineError::PolicyDenied(format!(
                "declared roots unavailable: {error}"
            ))
        })?;
    xihe_runtime::job_mxc_adapter::build_mxc_job_with_roots(
        xihe_runtime::job_mxc_adapter::MxcJobRequest {
            workspace_path: workspace_path.to_string(),
            command: command.to_string(),
            args,
            narrowing: cwd
                .as_ref()
                .filter(|path| path.trim().starts_with('/') || path.contains(":/"))
                .map(|_| xihe_runtime::call_scope::Narrowing::TargetPath)
                .unwrap_or(xihe_runtime::call_scope::Narrowing::RunDefault),
            cwd,
            env,
            timeout_secs,
        },
        &roots,
        &app.job_engine.output_dir(job_id),
    )
}
