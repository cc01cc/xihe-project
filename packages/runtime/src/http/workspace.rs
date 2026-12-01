//! workspace 生命周期路由族（自 `main.rs` 原样搬移，task-1262 刀 6）。
//!
//! 含 create / status / materialize / release / delete / imports（start / status / cancel）、
//! source-directory 列举，以及该族的请求/响应类型。函数体零改动。

use std::sync::Arc;

use axum::Json as AxumJson;
use axum::extract::{Path, State};
use axum::http::StatusCode;
use serde::{Deserialize, Serialize};

use xihe_runtime::backend::SandboxHandle;
use xihe_runtime::error::RuntimeError;
use xihe_runtime::storage;

use crate::AppState;
use crate::C0_RUN_ID;
use crate::import_job::{ImportRequest, list_source_directory};
use crate::runtime_problem;

#[derive(Debug, Deserialize)]
pub(crate) struct CreateWorkspaceRequest {
    #[serde(rename = "workspaceId")]
    pub(crate) ws_id: String,
    #[serde(rename = "workspacePath")]
    pub(crate) workspace_path: Option<String>,
    #[serde(rename = "storageRef")]
    pub(crate) storage_ref: Option<String>,
    #[allow(dead_code)]
    pub(crate) profile: Option<String>,
    /// PLAN-0641 T7.5 (BL-260)：CP 推送的 direct_attach 注册。handler 只接受与路径形态
    /// 一致的模式（宿主路径 ⇒ windows-host / windows-mxc），客户端不能借此绕过托管校验。
    #[serde(rename = "executionMode")]
    pub(crate) execution_mode: Option<String>,
    /// PLAN-0641 T7.5：有序根集合；`roots[0]` 是主根且必须携带 workspaceId。
    #[serde(default)]
    pub(crate) roots: Option<Vec<RegisterRoot>>,
}

/// PLAN-0641 T7.5 (BL-260)：CP 为 direct_attach 工作区推送的一条根记录。
#[derive(Debug, Clone, Deserialize)]
pub(crate) struct RegisterRoot {
    #[serde(rename = "rootId")]
    pub(crate) root_id: String,
    #[serde(rename = "hostPath")]
    pub(crate) host_path: String,
}

#[derive(Debug, Serialize)]
pub(crate) struct CreateWorkspaceResponse {
    pub(crate) status: String,
    #[serde(rename = "workspaceId")]
    pub(crate) ws_id: String,
}

#[derive(Debug, Deserialize)]
pub(crate) struct DeleteWorkspaceRequest {
    #[serde(rename = "workspaceId")]
    pub(crate) ws_id: String,
}

#[derive(Debug, Serialize)]
pub(crate) struct DeleteWorkspaceResponse {
    pub(crate) status: String,
    #[serde(rename = "workspaceId")]
    pub(crate) ws_id: String,
    /// PLAN-0344 T1.3：destroy 窗口内枚举到的存活 jobId（CP 据此把对应
    /// running 档案落 orphaned；枚举失败时为 null，CP 走 fail-closed）。
    #[serde(rename = "jobIds")]
    pub(crate) job_ids: Option<Vec<String>>,
    #[serde(rename = "jobsEnumerationFailed")]
    pub(crate) jobs_enumeration_failed: bool,
}
pub(crate) async fn workspace_status_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
) -> Result<AxumJson<serde_json::Value>, (StatusCode, AxumJson<serde_json::Value>)> {
    match app.registry.status(&ws_id).await {
        Some(status) => Ok(AxumJson(serde_json::to_value(status).map_err(|error| {
            runtime_problem(RuntimeError::WorkspaceMaterializationFailed {
                workspace_id: ws_id.clone(),
                detail: format!("serialize workspace status: {error}"),
            })
        })?)),
        None => Err(runtime_problem(RuntimeError::ExecutionSpecNotFound(ws_id))),
    }
}

pub(crate) async fn workspace_import_start_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
    AxumJson(request): AxumJson<ImportRequest>,
) -> Result<(StatusCode, AxumJson<serde_json::Value>), (StatusCode, AxumJson<serde_json::Value>)> {
    if !xihe_runtime::hydrate::is_safe_workspace_id(&ws_id) {
        return Err(runtime_problem(RuntimeError::InvalidPath(
            "workspaceId contains invalid route characters".to_string(),
        )));
    }
    let host_root = storage::host_root_from_env()
        .map_err(|detail| runtime_problem(RuntimeError::InvalidPath(detail)))?;
    let status = app
        .imports
        .start(ws_id, host_root, request)
        .await
        .map_err(|detail| runtime_problem(RuntimeError::InvalidPath(detail)))?;
    Ok((
        StatusCode::ACCEPTED,
        AxumJson(serde_json::to_value(status).unwrap_or_default()),
    ))
}

#[derive(Debug, Deserialize)]
pub(crate) struct SourceDirectoryRequest {
    pub(crate) path: String,
}

pub(crate) async fn source_directory_handler(
    State(_app): State<Arc<AppState>>,
    AxumJson(request): AxumJson<SourceDirectoryRequest>,
) -> Result<AxumJson<serde_json::Value>, (StatusCode, AxumJson<serde_json::Value>)> {
    let requested_path = request.path;
    let path_for_listing = requested_path.clone();
    let entries = tokio::task::spawn_blocking(move || list_source_directory(&path_for_listing))
        .await
        .map_err(|error| runtime_problem(RuntimeError::InvalidPath(error.to_string())))?
        .map_err(|detail| runtime_problem(RuntimeError::InvalidPath(detail)))?;
    Ok(AxumJson(serde_json::json!({
        "path": requested_path,
        "entries": entries,
    })))
}

pub(crate) async fn workspace_import_status_handler(
    Path((_ws_id, import_id)): Path<(String, String)>,
    State(app): State<Arc<AppState>>,
) -> Result<AxumJson<serde_json::Value>, (StatusCode, AxumJson<serde_json::Value>)> {
    let status = app.imports.get(&import_id).await.ok_or_else(|| {
        runtime_problem(RuntimeError::InvalidPath("import not found".to_string()))
    })?;
    Ok(AxumJson(serde_json::to_value(status).unwrap_or_default()))
}

pub(crate) async fn workspace_import_cancel_handler(
    Path((_ws_id, import_id)): Path<(String, String)>,
    State(app): State<Arc<AppState>>,
) -> Result<AxumJson<serde_json::Value>, (StatusCode, AxumJson<serde_json::Value>)> {
    let status = app.imports.cancel(&import_id).await.ok_or_else(|| {
        runtime_problem(RuntimeError::InvalidPath("import not found".to_string()))
    })?;
    Ok(AxumJson(serde_json::to_value(status).unwrap_or_default()))
}
/// PLAN-262 M4 (decision 12): explicit async materialization trigger.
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
        // PLAN-0365 (root cause D): the C0 baseline is part of a complete
        // materialization. After a checkpoint cleanup the shadow refs are gone
        // while the workspace stays Ready, so this fast path must still
        // bootstrap a fresh C0 slice (best-effort, same as the spawn path).
        app.refresh_checkpoint_work_tree(&ws_id).await;
        match app
            .checkpoints
            .capture(&ws_id, C0_RUN_ID, "materialize", "materialize", false)
            .await
        {
            Ok(outcome) => tracing::info!(
                workspace_id = %ws_id,
                no_change = outcome.no_change,
                slice_ref = outcome.slice_ref.as_deref().unwrap_or("none"),
                "C0 checkpoint capture completed on fast path"
            ),
            Err(error) => tracing::warn!(
                workspace_id = %ws_id,
                error = ?error,
                "C0 checkpoint capture skipped on fast path (materialization unaffected)"
            ),
        }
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
                // PLAN-0338 T0.5 ⑧: C0 initial slice, best-effort. A capture
                // failure (host git missing or below the minimum version, git
                // error, ...) only logs and never blocks or fails
                // materialization; the reserved run id `c0` passes the regular
                // run-id validation unchanged.
                app_clone.refresh_checkpoint_work_tree(&ws_id_clone).await;
                match app_clone
                    .checkpoints
                    .capture(&ws_id_clone, C0_RUN_ID, "materialize", "materialize", false)
                    .await
                {
                    Ok(outcome) => tracing::info!(
                        "C0 checkpoint capture completed: ws_id={} noChange={} sliceRef={}",
                        ws_id_clone,
                        outcome.no_change,
                        outcome.slice_ref.as_deref().unwrap_or("none")
                    ),
                    Err(error) => tracing::warn!(
                        "C0 checkpoint capture skipped (materialization unaffected): ws_id={} error={:?}",
                        ws_id_clone,
                        error
                    ),
                }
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

pub(crate) fn registration_invalid(
    workspace_id: &str,
    detail: impl Into<String>,
) -> (StatusCode, AxumJson<serde_json::Value>) {
    runtime_problem(RuntimeError::InvalidPath(format!(
        "workspace {workspace_id}: {}",
        detail.into()
    )))
}

pub(crate) async fn create_workspace_handler(
    State(app): State<Arc<AppState>>,
    AxumJson(req): AxumJson<CreateWorkspaceRequest>,
) -> Result<AxumJson<CreateWorkspaceResponse>, (StatusCode, AxumJson<serde_json::Value>)> {
    // PLAN-0641 T7.5 (BL-260) 方向 (a)：CP 为 direct_attach 工作区下发 hostPath + roots，
    // Runtime 只登记「id → hostPath」映射（不建容器、不改 lifecycle），使发现/切片面不再
    // 猜测托管目录。与既有 storageRef 路径互斥；幂等 = 覆盖。
    let workspace_path = req
        .workspace_path
        .as_deref()
        .map(str::trim)
        .filter(|path| !path.is_empty());
    if req.storage_ref.is_some() && workspace_path.is_some() {
        return Err(registration_invalid(
            &req.ws_id,
            "storageRef and workspacePath are mutually exclusive",
        ));
    }
    // task-791: the storageRef branch below registers a managed workspace and
    // never materializes host roots, so accepting non-empty roots here would
    // silently drop caller intent. Roots are a direct_attach-only concept and
    // require workspacePath; reject instead of acknowledging with a no-op.
    if req.storage_ref.is_some() && req.roots.as_deref().is_some_and(|roots| !roots.is_empty()) {
        return Err(registration_invalid(
            &req.ws_id,
            "roots requires workspacePath",
        ));
    }
    if let Some(workspace_path) = workspace_path {
        let execution_mode = req
            .execution_mode
            .as_deref()
            .map(str::trim)
            .filter(|mode| !mode.is_empty())
            .unwrap_or("windows-host")
            .to_ascii_lowercase();
        if !matches!(execution_mode.as_str(), "windows-host" | "windows-mxc") {
            return Err(registration_invalid(
                &req.ws_id,
                "executionMode must be windows-host or windows-mxc for a direct_attach registration",
            ));
        }
        let primary = std::path::Path::new(workspace_path);
        if !primary.is_absolute() {
            return Err(registration_invalid(
                &req.ws_id,
                "workspacePath must be an absolute host path",
            ));
        }
        if !primary.is_dir() {
            return Err(registration_invalid(
                &req.ws_id,
                "workspacePath must be an existing directory",
            ));
        }
        let mut declared_roots: Vec<(String, String)> = Vec::new();
        if let Some(roots) = req.roots.as_deref() {
            if roots.is_empty() {
                return Err(registration_invalid(
                    &req.ws_id,
                    "roots must contain the primary root when provided",
                ));
            }
            if roots[0].root_id != req.ws_id {
                return Err(registration_invalid(
                    &req.ws_id,
                    "roots[0].rootId must equal workspaceId (primary root invariant)",
                ));
            }
            let normalized_primary = workspace_path.replace('\\', "/").to_ascii_lowercase();
            let normalized_root = roots[0]
                .host_path
                .trim()
                .replace('\\', "/")
                .to_ascii_lowercase();
            if normalized_primary != normalized_root {
                return Err(registration_invalid(
                    &req.ws_id,
                    "roots[0].hostPath must equal workspacePath",
                ));
            }
            for (index, root) in roots.iter().enumerate().skip(1) {
                let path = std::path::Path::new(root.host_path.trim());
                if !path.is_absolute() {
                    return Err(registration_invalid(
                        &req.ws_id,
                        format!("roots[{index}].hostPath must be an absolute host path"),
                    ));
                }
                if !path.is_dir() {
                    return Err(registration_invalid(
                        &req.ws_id,
                        format!("roots[{index}].hostPath must be an existing directory"),
                    ));
                }
                declared_roots.push((root.root_id.clone(), root.host_path.trim().to_string()));
            }
        }
        let root_count = 1 + declared_roots.len();
        app.registry
            .register_external(&req.ws_id, workspace_path, &execution_mode)
            .await;
        app.checkpoints
            .set_work_tree(&req.ws_id, primary.to_path_buf());
        app.checkpoints
            .set_declared_roots(&req.ws_id, declared_roots);
        tracing::info!(
            workspace_id = %req.ws_id,
            execution_mode = %execution_mode,
            roots = root_count,
            "direct_attach workspace registered by control plane"
        );
        return Ok(AxumJson(CreateWorkspaceResponse {
            status: "ok".to_string(),
            ws_id: req.ws_id,
        }));
    }
    let storage_ref = req.storage_ref.as_deref().ok_or_else(|| {
        runtime_problem(RuntimeError::InvalidExecutionSpec {
            workspace_id: req.ws_id.clone(),
            detail: "storageRef or workspacePath is required".to_string(),
        })
    })?;
    let host_root = storage::host_root_from_env().map_err(|detail| {
        runtime_problem(RuntimeError::WorkspaceMaterializationFailed {
            workspace_id: req.ws_id.clone(),
            detail,
        })
    })?;
    storage::resolve_host_path(&host_root.to_string_lossy(), storage_ref, &req.ws_id)
        .await
        .map_err(runtime_problem)?;
    tracing::info!(
        "Workspace logical create acknowledged without Sandbox materialization: ws_id={} storageRef={}",
        req.ws_id,
        storage_ref
    );
    Ok(AxumJson(CreateWorkspaceResponse {
        status: "ok".to_string(),
        ws_id: req.ws_id,
    }))
}
pub(crate) async fn delete_workspace_handler(
    State(app): State<Arc<AppState>>,
    AxumJson(req): AxumJson<DeleteWorkspaceRequest>,
) -> Result<AxumJson<DeleteWorkspaceResponse>, (StatusCode, AxumJson<serde_json::Value>)> {
    let ws_id = &req.ws_id;
    let _operation_guard = app
        .lifecycle
        .operation_lock()
        .try_lock(ws_id)
        .map_err(runtime_problem)?;
    // Mark destroying after acquiring the shared operation lock. The materialize
    // handler rejects new requests with 409; already-started ensure work cannot
    // race the destroy and rechecks CP after the lock is released.
    app.lifecycle
        .transition(
            ws_id,
            xihe_runtime::lifecycle::LifecycleState::Destroying,
            None,
        )
        .await
        .map_err(runtime_problem)?;
    // PLAN-0344 T1.3（round-1 P1-2）：destroying 标记后、容器 stop 前枚举
    // 仍存活的 job。枚举失败不回滚 destroy（fail-closed：CP 侧把该 workspace
    // 全部 running 档案落 orphaned）。
    let (job_ids, jobs_enumeration_failed) = match app.router.list_running_job_ids(ws_id).await {
        Ok(ids) => (Some(ids), false),
        Err(error) => {
            tracing::warn!(
                "job enumeration failed during destroy: ws_id={} error={error}",
                ws_id
            );
            (None, true)
        }
    };
    app.mcp_sessions.cleanup_workspace(ws_id).await;
    let cleanup_result = match app
        .sandbox_backend
        .destroy(&SandboxHandle {
            workspace_id: ws_id.to_string(),
        })
        .await
    {
        // Idle eviction or a concurrent cleanup may have already removed the
        // ephemeral entity; logical Workspace deletion remains idempotent.
        Err(RuntimeError::SandboxNotFound(_)) => Ok(()),
        result => result,
    };
    if let Err(error) = cleanup_result {
        // 0329 §4: distinguishable cleanup failure; leave destroying window open
        // (state -> failed) so operators can retry the destroy.
        app.lifecycle
            .transition(
                ws_id,
                xihe_runtime::lifecycle::LifecycleState::Failed,
                Some(&error.to_string()),
            )
            .await
            .map_err(runtime_problem)?;
        return Err(runtime_problem(error));
    }
    app.workspace_event_watchers.stop_workspace(ws_id).await;
    // F2: no resident `destroyed` state — unregister + released marker.
    app.lifecycle.complete_destroy(ws_id).await;
    tracing::info!(
        "Sandbox deleted: ws_id={}, temporary execution resources cleaned; WorkspaceStorage preserved",
        ws_id
    );
    Ok(AxumJson(DeleteWorkspaceResponse {
        status: "ok".to_string(),
        ws_id: ws_id.clone(),
        job_ids,
        jobs_enumeration_failed,
    }))
}

/// PLAN-0391: body of the internal release request. `releaseOperationId` is the
/// CP durable operation id (echoed for correlation; Runtime owns no CP state).
#[derive(Debug, Deserialize)]
pub(crate) struct WorkspaceReleaseRequest {
    #[serde(rename = "releaseOperationId")]
    #[allow(dead_code)]
    pub(crate) release_operation_id: Option<String>,
}

#[derive(Debug, Serialize)]
pub(crate) struct WorkspaceReleaseResponse {
    pub(crate) released: bool,
    pub(crate) cleaned: bool,
    #[serde(rename = "cleanupFailed")]
    pub(crate) cleanup_failed: bool,
    #[serde(rename = "reason")]
    pub(crate) reason: String,
}

/// PLAN-0391 (decisions #28/#30/#31): user-triggered release of a Workspace's
/// execution resources. Acquires the shared operation lock (busy → 409
/// `WORKSPACE_BUSY`), re-checks active Job / `Destroying` under the lock,
/// then reclaims the direct-attach resources: stop the event watcher, terminate
/// the Job process tree, drop MCP sessions, and unregister the in-memory
/// instance. Docker containers are never stopped or deleted (decision #22).
pub(crate) async fn workspace_release_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
    AxumJson(_req): AxumJson<WorkspaceReleaseRequest>,
) -> Result<(StatusCode, AxumJson<serde_json::Value>), (StatusCode, AxumJson<serde_json::Value>)> {
    if !xihe_runtime::hydrate::is_safe_workspace_id(&ws_id) {
        return Err(runtime_problem(RuntimeError::InvalidExecutionSpec {
            workspace_id: ws_id.clone(),
            detail: "workspaceId contains invalid route characters".to_string(),
        }));
    }
    // Shared operation lock (decision #30): materialize/delete cannot interleave.
    let _operation_guard = match app.lifecycle.operation_lock().try_lock(&ws_id) {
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
    // Re-check under the lock (the CP-side gate is a cross-process check-then-act).
    if let Some(status) = app.registry.status(&ws_id).await
        && status.state == xihe_runtime::gateway::MaterializationState::Destroying
    {
        return Err(runtime_problem(RuntimeError::WorkspaceDestroying {
            workspace_id: ws_id.clone(),
        }));
    }
    // Backend-agnostic active-Job probe: the Job engine records the owning
    // workspace for every backend (host/MXC), unlike the Docker `exec` path
    // which only exists for container workspaces (PLAN-0391 wave-3 fix).
    if !app
        .job_engine
        .running_job_ids_for_workspace(&ws_id)
        .is_empty()
    {
        return Err(runtime_problem(RuntimeError::WorkspaceBusy {
            workspace_id: ws_id.clone(),
        }));
    }
    // Reclaim the execution-resource set (decision #28): watcher + Job process
    // tree + MCP sessions + in-memory instance. No container touches (decision #22).
    app.workspace_event_watchers.stop_workspace(&ws_id).await;
    let terminated = app.job_engine.terminate_workspace(&ws_id);
    app.mcp_sessions.cleanup_workspace(&ws_id).await;
    let terminals = app.terminals.close_workspace(&ws_id);
    app.lifecycle.release(&ws_id, "USER_RELEASED").await;
    tracing::info!(
        "Workspace runtime released: ws_id={} terminatedJobs={} terminals={} (WorkspaceStorage preserved, no container touched)",
        ws_id,
        terminated,
        terminals
    );
    Ok((
        StatusCode::OK,
        AxumJson(
            serde_json::to_value(WorkspaceReleaseResponse {
                released: true,
                cleaned: true,
                cleanup_failed: false,
                reason: "USER_RELEASED".to_string(),
            })
            .map_err(|error| {
                runtime_problem(RuntimeError::WorkspaceMaterializationFailed {
                    workspace_id: ws_id.clone(),
                    detail: format!("serialize release response: {error}"),
                })
            })?,
        ),
    ))
}
