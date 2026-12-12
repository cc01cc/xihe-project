use super::*;

/// CP-facing job start path. Reuses the MCP background-process launcher; the
/// workspace's backend decides whether the job can actually run.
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
    // Non-Docker workspaces start through the process job engine; Docker keeps
    // the container launcher.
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

/// Start a job on a non-Docker workspace through the process job engine.
/// `windows-mxc` stays fail-closed until the MXC policy artifact can be
/// assembled; it never downgrades to bare host execution.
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
        // Probe first; the policy artifact is assembled by the MXC adapter into
        // this job's output directory. A missing or unavailable backend stays
        // fail-closed (never downgrades to bare host execution).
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
    // Unrestricted host plan; the adapter owns the mapping and the "not an
    // isolation boundary" marker. Switching to this mode is the owner/admin
    // decision CP records; the Runtime adds an audit line.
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
        "starting an unrestricted host job (no filesystem isolation)"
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

/// Resolve the root declarations before building the policy. A fetch failure is
/// a policy denial: falling back to a whole-workspace grant would turn an
/// unavailable `scoped` declaration into a writable workspace.
#[allow(clippy::too_many_arguments)]
pub(crate) async fn build_direct_attach_mxc_plan(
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
