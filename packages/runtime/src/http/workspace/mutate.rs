use super::*;

pub(crate) async fn create_workspace_handler(
    State(app): State<Arc<AppState>>,
    AxumJson(req): AxumJson<CreateWorkspaceRequest>,
) -> Result<AxumJson<CreateWorkspaceResponse>, (StatusCode, AxumJson<serde_json::Value>)> {
    // CP 为 direct_attach 工作区下发 hostPath + roots，Runtime 只登记
    // 「id → hostPath」映射（不建容器、不改 lifecycle），让发现/切片面不必
    // 猜测托管目录。与 storageRef 路径互斥；幂等 = 覆盖。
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
    // The storageRef branch below registers a managed workspace and never
    // materializes host roots, so accepting non-empty roots here would silently
    // drop caller intent. Roots are a direct_attach-only concept and require
    // workspacePath; reject instead of acknowledging with a no-op.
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
        let roots = req
            .roots
            .as_deref()
            .filter(|roots| !roots.is_empty())
            .ok_or_else(|| {
                registration_invalid(&req.ws_id, "roots must contain at least one declared root")
            })?;
        let mut declared_roots: Vec<(String, String)> = Vec::new();
        for (index, root) in roots.iter().enumerate() {
            if root.root_id.trim().is_empty()
                || root.root_id.contains('/')
                || root.root_id.contains('\\')
                || root.root_id.contains("..")
            {
                return Err(registration_invalid(
                    &req.ws_id,
                    format!("roots[{index}].rootId must be an opaque identifier"),
                ));
            }
            if declared_roots.iter().any(|(id, _)| id == &root.root_id) {
                return Err(registration_invalid(
                    &req.ws_id,
                    format!("roots[{index}].rootId is duplicated"),
                ));
            }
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
        let root_count = declared_roots.len();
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
    // destroying 标记后、容器 stop 前枚举仍存活的 job。枚举失败不回滚
    // destroy（fail-closed：CP 侧把该 workspace 全部 running 档案落 orphaned）。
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
        // Cleanup failures must stay distinguishable: leave the destroying
        // window open (state -> failed) so operators can retry the destroy.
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
    // No resident `destroyed` state: unregister + released marker.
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

/// User-triggered release of a Workspace's execution resources. Acquires the
/// shared operation lock (busy → 409 `WORKSPACE_BUSY`), re-checks active Job /
/// `Destroying` under the lock, then reclaims the direct-attach resources: stop
/// the event watcher, terminate the Job process tree, drop MCP sessions, and
/// unregister the in-memory instance. Docker containers are never stopped or
/// deleted. Contract: `spec/workspace/lifecycle.md`.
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
    // Shared operation lock: materialize/delete cannot interleave.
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
    // which only exists for container workspaces.
    if !app
        .job_engine
        .running_job_ids_for_workspace(&ws_id)
        .is_empty()
    {
        return Err(runtime_problem(RuntimeError::WorkspaceBusy {
            workspace_id: ws_id.clone(),
        }));
    }
    // Reclaim the execution-resource set: watcher + Job process tree + MCP
    // sessions + in-memory instance. No container touches.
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
