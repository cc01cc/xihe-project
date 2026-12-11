//! Router construction, materialization, one-shot dispatch and direct attach.
//!
//! task-1269: moved verbatim out of `executor.rs` (pure split, no behaviour change).

use super::*;

impl WorkspaceExecutionRouter {
    pub(super) async fn execute_mxc_file_operation(
        &self,
        workspace_id: &str,
        primary_path: &str,
        root_id: &str,
        operation: &str,
        mut payload: Value,
        binary: Option<&[u8]>,
    ) -> Result<Value> {
        // task-1723: an MXC file-worker launch must always derive its grant
        // from the same spec as the boundary check. Primary-root requests
        // included: skipping the fetch there would leave the plan with no
        // isolation and let the legacy workspace write grant reappear under
        // `scoped`.
        let roots = self.ensurer.declared_roots(workspace_id).await?;
        let root_paths = roots.paths();
        let boundary = fs::select_root_boundary(&root_paths, root_id)?;
        let target_path = boundary.host_path.to_string_lossy().into_owned();
        payload["rootId"] = Value::String(root_id.to_string());
        preflight_file_operation(&target_path, operation, &payload)?;
        let request_id = crate::request_id::current();
        let capability = crate::process_guard::probe_direct_attach(
            crate::process_guard::DirectAttachProbeRequest {
                storage_mode: "direct_attach".to_string(),
                host_path: primary_path.to_string(),
                execution_mode: "windows-mxc".to_string(),
            },
        )
        .await?;
        if !capability.available {
            return Err(RuntimeError::Unsupported {
                capability: "windows-mxc-file-worker".to_string(),
                reason: capability
                    .reason
                    .unwrap_or_else(|| "CAPABILITY_UNAVAILABLE".to_string()),
            });
        }
        let frame = if let Some(data) = binary {
            file_worker::encode_binary_request(
                payload.get("path").and_then(Value::as_str).unwrap_or(""),
                Some(root_id),
                data,
                Some(&request_id),
            )?
        } else {
            let request = OperationRequest {
                operation: operation.to_string(),
                payload,
                request_id: Some(request_id),
            };
            let mut frame = serde_json::to_vec(&request).map_err(|error| {
                RuntimeError::InvalidPath(format!("serialize file worker request: {error}"))
            })?;
            frame.push(b'\n');
            frame
        };
        let worker = std::env::current_exe()
            .map_err(|error| RuntimeError::Command(format!("resolve file worker: {error}")))?;
        let job_id = format!("file-worker-{workspace_id}-{}", uuid::Uuid::new_v4());
        let plan = crate::job_mxc_adapter::build_mxc_job_with_roots(
            crate::job_mxc_adapter::MxcJobRequest {
                workspace_path: primary_path.to_string(),
                command: worker.to_string_lossy().into_owned(),
                args: vec![
                    "--file-worker".to_string(),
                    "--workspace".to_string(),
                    primary_path.to_string(),
                ],
                cwd: Some(target_path),
                env: std::collections::BTreeMap::new(),
                timeout_secs: 30,
                narrowing: crate::call_scope::Narrowing::TargetPath,
            },
            &roots,
            &self.job_engine.output_dir(&job_id),
        )
        .map_err(job_engine_error)?;
        self.job_engine
            .start_in_workspace_with_stdin_capped(
                Some(workspace_id),
                &job_id,
                plan,
                Some(frame),
                FILE_WORKER_CAPTURE_CAP,
            )
            .map_err(job_engine_error)?;

        let deadline = std::time::Instant::now() + Duration::from_secs(35);
        let snapshot = loop {
            let snapshot = self
                .job_engine
                .snapshot(&job_id)
                .map_err(job_engine_error)?;
            if snapshot.status.is_terminal() {
                break snapshot;
            }
            if std::time::Instant::now() >= deadline {
                let _ = self.job_engine.cancel(&job_id);
                let _ = self.job_engine.cleanup(&job_id);
                return Err(RuntimeError::ProcessTimeout {
                    detail: "file worker exceeded 30s".to_string(),
                });
            }
            tokio::time::sleep(Duration::from_millis(20)).await;
        };
        let output = read_file_worker_stdout(&self.job_engine, &job_id)?;
        let cleanup = self.job_engine.cleanup(&job_id).map_err(job_engine_error)?;
        if cleanup.outcome != crate::job_engine::CleanupOutcome::Completed {
            return Err(RuntimeError::Command(
                cleanup
                    .reason
                    .unwrap_or_else(|| "file worker cleanup failed".to_string()),
            ));
        }
        let response: OperationResponse = output
            .lines()
            .rfind(|line| !line.trim().is_empty())
            .ok_or_else(|| RuntimeError::Command("file worker returned no response".to_string()))
            .and_then(|line| {
                serde_json::from_str(line).map_err(|error| {
                    RuntimeError::Command(format!("parse file worker response: {error}"))
                })
            })?;
        if response.ok {
            if snapshot.status == crate::job_engine::JobStatus::Succeeded {
                Ok(response.result)
            } else {
                Err(RuntimeError::Command(format!(
                    "file worker exited with {:?}",
                    snapshot.status
                )))
            }
        } else {
            let code = response
                .error_code
                .unwrap_or_else(|| "EXEC_FAILED".to_string());
            let message = response
                .error
                .map(|error| error.message)
                .unwrap_or_else(|| "file worker failed".to_string());
            Err(Self::map_sandbox_error(&code, message))
        }
    }

    pub fn new(
        ensurer: Arc<WorkspaceEnsurer>,
        manager: Arc<Mutex<WorkspaceManager>>,
        registry: Arc<WorkspaceRegistry>,
        job_engine: Arc<crate::job_engine::JobEngine>,
    ) -> Self {
        let docker = Docker::connect_with_local_defaults()
            .unwrap_or_else(|e| panic!("failed to connect Docker for executor router: {e}"));
        Self {
            ensurer,
            manager,
            registry,
            in_flight: Arc::new(InFlightExecutions::new()),
            docker,
            job_engine,
            mode_by_workspace: Arc::new(StdMutex::new(HashMap::new())),
        }
    }

    /// In-flight execution registry (PLAN-0317 T2.1); cancel requests (T2.3)
    /// address executions through their canonical `toolCallId`.
    pub fn in_flight(&self) -> Arc<InFlightExecutions> {
        self.in_flight.clone()
    }

    /// PLAN-0382 T1.1: last materialized execution mode of this workspace
    /// in this Runtime lifetime (`None` = never materialized here → facts
    /// report `null` fields and CP maps them to `env_status=unknown`).
    pub fn execution_mode(&self, workspace_id: &str) -> Option<String> {
        self.mode_by_workspace
            .lock()
            .expect("mode map poisoned")
            .get(workspace_id)
            .cloned()
    }

    /// Materialize the workspace and return its current execution mode.
    ///
    /// `execution_mode` is intentionally a last-materialized fact; tools that
    /// need a live backend decision (the PTY face) must use this instead so the
    /// first tool call does not report a false `UNSUPPORTED`.
    pub async fn materialized_execution_mode(&self, workspace_id: &str) -> Result<String> {
        Ok(self.ensure(workspace_id).await?.execution_mode)
    }

    /// PLAN-0317 T2.9：追偿未确认终止；返回需要回调 CP 的迟到终止列表。
    pub async fn retry_unconfirmed_terminations(&self) -> Vec<LateTermination> {
        self.in_flight.retry_unconfirmed(&self.docker).await
    }

    pub(crate) async fn ensure(
        &self,
        workspace_id: &str,
    ) -> Result<crate::gateway::XiheRuntimeInstance> {
        // PLAN-0344 T1.3（决策 #3）：若本次 ensure 会激活一个暂停容器
        // （M-2 unpause 路径），恢复后把暂停时长计入 job 计时，避免
        // 「解冻即 timeout」的误杀。paused 判定为内存态，不产生额外 exec。
        let was_paused = self.ensurer.workspace_is_paused(workspace_id).await;
        let instance = self
            .ensurer
            .ensure_workspace_materialized(workspace_id)
            .await?;
        if was_paused {
            match self
                .exec_oneshot_existing(workspace_id, "resume_jobs_paused", Value::Null)
                .await
            {
                Ok(value) => {
                    let resumed = value.get("resumed").and_then(|v| v.as_u64()).unwrap_or(0);
                    if resumed > 0 {
                        tracing::info!(
                            workspace_id,
                            resumed,
                            "job pause clock folded back into runtime budget"
                        );
                    }
                }
                Err(error) => {
                    tracing::warn!(
                        workspace_id,
                        error = %error,
                        "job pause clock resume failed; timeout budget keeps wall clock"
                    );
                }
            }
        }
        // PLAN-0379 T3.5：CP 切换执行模式会推进 generation，本次物化因此拿到
        // 新模式；旧模式遗留的 Job 与一次性执行必须在这里终止，避免旧句柄、
        // 旧进程跨越模式存活（CP 侧另有 WORKSPACE_BUSY 兜底 durable job）。
        let current_mode = instance.execution_mode.clone();
        let previous_mode = self
            .mode_by_workspace
            .lock()
            .expect("mode map poisoned")
            .insert(workspace_id.to_string(), current_mode.clone());
        if let Some(previous_mode) = previous_mode.filter(|mode| mode != &current_mode) {
            let jobs = self.job_engine.terminate_workspace(workspace_id);
            let inflight = self.in_flight.cancel_workspace(workspace_id);
            tracing::info!(
                workspace_id,
                previous_mode,
                current_mode,
                jobs,
                inflight,
                "execution mode switch terminated previous executions"
            );
        }
        Ok(instance)
    }

    /// PLAN-0533: delegate to the single implementation in `workspace.rs` so the
    /// stack prefix cannot drift between the two call sites.
    pub(crate) fn container_name(workspace_id: &str) -> String {
        crate::workspace::container_name(workspace_id)
    }

    pub(super) async fn exec_oneshot(
        &self,
        workspace_id: &str,
        operation: &str,
        payload: Value,
    ) -> Result<Value> {
        validate_file_operation_payload(operation, &payload)?;
        let instance = self.ensure(workspace_id).await?;
        // The mode travels with the materialized instance: re-fetching the spec
        // here would let a concurrent mode switch route a stale instance.
        if instance.execution_mode != "docker" {
            let execution_mode = instance.execution_mode.clone();
            return self
                .execute_direct_attach_operation(
                    workspace_id,
                    &instance.workspace_path,
                    None,
                    &execution_mode,
                    operation,
                    payload,
                )
                .await;
        }
        self.exec_oneshot_inner(workspace_id, operation, payload)
            .await
    }

    /// task-2089: route one file operation to its explicitly selected declared
    /// root. The operation resolves against that root's own host path; there is
    /// no first-root fallback (serving another root would be a boundary lie).
    ///
    /// task-958 (R50/R54/R55): there is no primary/secondary privilege split.
    /// `declared_root_operation_support` decides by `(execution mode, access)`;
    /// `windows-host` resolves each root on the host, `windows-mxc` grants every
    /// declared root in the policy and routes the file worker by `rootId`, and
    /// `docker` still fails closed with an explicit per-root code because it has
    /// no per-root mount mapping.
    pub(super) async fn exec_oneshot_in_root(
        &self,
        workspace_id: &str,
        boundary: &fs::RootBoundary,
        operation: &str,
        payload: Value,
    ) -> Result<Value> {
        let root_id = boundary.root_id.as_str();
        validate_file_operation_payload(operation, &payload)?;
        let instance = self.ensure(workspace_id).await?;
        declared_root_operation_support(&instance.execution_mode, operation).map_err(|reason| {
            RuntimeError::Unsupported {
                capability: format!("file-operation:{operation}:root:{root_id}"),
                reason,
            }
        })?;
        let root_path = boundary.host_path.to_string_lossy().into_owned();
        if matches!(operation, "execute_command" | "start_background_process") {
            return self
                .execute_direct_attach_operation(
                    workspace_id,
                    &root_path,
                    Some(root_id),
                    &instance.execution_mode,
                    operation,
                    payload,
                )
                .await;
        }
        if instance.execution_mode == "windows-mxc" {
            return self
                .execute_mxc_file_operation(
                    workspace_id,
                    &instance.workspace_path,
                    root_id,
                    operation,
                    payload,
                    None,
                )
                .await;
        }
        self.execute_direct_attach_operation(
            workspace_id,
            &root_path,
            Some(root_id),
            &instance.execution_mode,
            operation,
            payload,
        )
        .await
    }

    pub(super) async fn execute_direct_attach_operation(
        &self,
        workspace_id: &str,
        workspace_path: &str,
        root_id: Option<&str>,
        execution_mode: &str,
        operation: &str,
        payload: Value,
    ) -> Result<Value> {
        validate_file_operation_payload(operation, &payload)?;
        if !matches!(operation, "execute_command" | "start_background_process") && root_id.is_none()
        {
            return Err(RuntimeError::InvalidPath("ROOT_ID_REQUIRED".into()));
        }
        if matches!(operation, "watch_directory" | "extract_pdf_text") {
            return Err(RuntimeError::Unsupported {
                capability: format!("file-operation:{operation}"),
                reason: "UNSUPPORTED".into(),
            });
        }
        if execution_mode == "windows-mxc"
            && !matches!(operation, "execute_command" | "start_background_process")
        {
            let root_id =
                root_id.ok_or_else(|| RuntimeError::InvalidPath("ROOT_ID_REQUIRED".into()))?;
            return self
                .execute_mxc_file_operation(
                    workspace_id,
                    workspace_path,
                    root_id,
                    operation,
                    payload,
                    None,
                )
                .await;
        }
        let path = || payload.get("path").and_then(Value::as_str).unwrap_or("");
        match operation {
            "read_file" => Ok(serde_json::json!({
                "content": fs::read_file(path(), workspace_path).await?
            })),
            "read_file_range" => {
                let result = fs::read_file_range(
                    path(),
                    payload
                        .get("offset")
                        .and_then(Value::as_u64)
                        .map(|v| v as usize),
                    payload
                        .get("limit")
                        .and_then(Value::as_u64)
                        .map(|v| v as usize),
                    workspace_path,
                )
                .await?;
                serde_json::to_value(result).map_err(|error| {
                    RuntimeError::Command(format!("serialize read result: {error}"))
                })
            }
            "list_directory" => {
                let directory_path = path().to_string();
                let workspace_root = workspace_path.to_string();
                let entries = tokio::task::spawn_blocking(move || {
                    fs::list_directory(&directory_path, &workspace_root)
                })
                .await
                .map_err(|error| RuntimeError::Command(format!("list directory task: {error}")))?
                .map_err(|error| RuntimeError::Command(format!("list directory: {error}")))?;
                serde_json::to_value(entries)
                    .map(|entries| serde_json::json!({"entries": entries}))
                    .map_err(|error| RuntimeError::Command(format!("serialize directory: {error}")))
            }
            "glob" => {
                let matches = fs::glob_files(
                    payload
                        .get("pattern")
                        .and_then(Value::as_str)
                        .unwrap_or("*"),
                    path(),
                    workspace_path,
                )?;
                serde_json::to_value(matches).map_err(|error| {
                    RuntimeError::Command(format!("serialize glob result: {error}"))
                })
            }
            "grep" => {
                let matches = fs::grep_files(
                    payload.get("pattern").and_then(Value::as_str).unwrap_or(""),
                    path(),
                    workspace_path,
                )?;
                serde_json::to_value(matches).map_err(|error| {
                    RuntimeError::Command(format!("serialize grep result: {error}"))
                })
            }
            "get_file_info" => serde_json::to_value(fs::get_file_info(path(), workspace_path)?)
                .map_err(|error| RuntimeError::Command(format!("serialize file info: {error}"))),
            "edit_file" => {
                let result = fs::edit_file_checked(
                    // The expected hash is optional; absent means unconditional.
                    payload
                        .get("filePath")
                        .or_else(|| payload.get("file_path"))
                        .and_then(Value::as_str)
                        .unwrap_or(""),
                    payload
                        .get("oldString")
                        .or_else(|| payload.get("old_string"))
                        .and_then(Value::as_str)
                        .unwrap_or(""),
                    payload
                        .get("newString")
                        .or_else(|| payload.get("new_string"))
                        .and_then(Value::as_str)
                        .unwrap_or(""),
                    payload
                        .get("replaceAll")
                        .or_else(|| payload.get("replace_all"))
                        .and_then(Value::as_bool)
                        .unwrap_or(false),
                    workspace_path,
                    payload
                        .get("expectedSha256")
                        .or_else(|| payload.get("expected_sha256"))
                        .and_then(Value::as_str),
                )
                .await?;
                serde_json::to_value(result).map_err(|error| {
                    RuntimeError::Command(format!("serialize edit result: {error}"))
                })
            }
            "execute_command" => {
                let command = payload
                    .get("command")
                    .and_then(Value::as_str)
                    .ok_or_else(|| RuntimeError::InvalidPath("command is required".to_string()))?;
                let args = payload
                    .get("args")
                    .and_then(Value::as_array)
                    .map(|values| {
                        values
                            .iter()
                            .filter_map(Value::as_str)
                            .map(str::to_string)
                            .collect::<Vec<_>>()
                    })
                    .unwrap_or_default();
                let timeout_ms = payload
                    .get("timeout")
                    .and_then(Value::as_u64)
                    .unwrap_or(30_000)
                    .saturating_mul(1_000);
                let cwd = payload
                    .get("cwd")
                    .and_then(Value::as_str)
                    .filter(|value| !value.trim().is_empty())
                    .map(std::path::PathBuf::from)
                    .or_else(|| Some(std::path::PathBuf::from(workspace_path)));
                let env = payload
                    .get("env")
                    .and_then(Value::as_object)
                    .map(|values| {
                        values
                            .iter()
                            .filter_map(|(key, value)| {
                                value.as_str().map(|value| (key.clone(), value.to_string()))
                            })
                            .collect::<std::collections::BTreeMap<_, _>>()
                    })
                    .unwrap_or_default();
                let output_limit = crate::tool_timeout::output_limit_guard(
                    crate::tool_timeout::current_output_limit(),
                    payload
                        .get("truncateLimit")
                        .or_else(|| payload.get("truncate_limit"))
                        .and_then(Value::as_u64),
                );
                // PLAN-0397：一次性命令也进 Job Object（与 Job 同一归属/终止实现）。
                // 返回契约与改造前逐字一致（spec/oneshot-job-contract.md §1）。
                let tool_call_id = payload
                    .get("toolCallId")
                    .or_else(|| payload.get("requestId"))
                    .and_then(Value::as_str)
                    .map(str::to_string)
                    .unwrap_or_else(|| uuid::Uuid::new_v4().to_string());
                let job_id = format!("oneshot-{workspace_path}-{tool_call_id}");
                // PLAN-0397：直连命令登记进 in-flight 注册表，取消请求经 token 命中。
                // PLAN-0463：带上请求 correlation 的 invocation id，迟到终止才能解析新 target。
                let registration = self.in_flight.register_with_invocation(
                    workspace_id,
                    &tool_call_id,
                    crate::tool_timeout::current_correlation().invocation_id,
                );
                let _in_flight_guard = InFlightGuard {
                    registry: self.in_flight.clone(),
                    tool_call_id: tool_call_id.clone(),
                };
                let cancel_token = registration.token.clone();
                let shell = payload
                    .get("shell")
                    .and_then(Value::as_bool)
                    .unwrap_or(false);
                let plan = if execution_mode == "windows-mxc" {
                    let declared_roots = self.ensurer.declared_roots(workspace_id).await?;
                    let narrowing = cwd
                        .as_ref()
                        .filter(|path| path.is_absolute())
                        .map(|_| crate::call_scope::Narrowing::TargetPath)
                        .unwrap_or(crate::call_scope::Narrowing::RunDefault);
                    crate::job_mxc_adapter::build_mxc_job_with_roots(
                        crate::job_mxc_adapter::MxcJobRequest {
                            workspace_path: workspace_path.to_string(),
                            command: command.to_string(),
                            args,
                            cwd: cwd.map(|path| path.to_string_lossy().into_owned()),
                            env,
                            timeout_secs: timeout_ms.div_ceil(1_000),
                            narrowing,
                        },
                        &declared_roots,
                        &self.job_engine.output_dir(&job_id),
                    )
                    .map_err(job_engine_error)?
                } else {
                    crate::job_host_adapter::build_host_job(
                        crate::job_host_adapter::HostJobRequest {
                            workspace_path: workspace_path.to_string(),
                            command: command.to_string(),
                            args,
                            cwd: cwd.map(|path| path.to_string_lossy().into_owned()),
                            env,
                            // The one-shot face has no CP-issued allowlist. Keep
                            // env fail-closed instead of treating request keys as
                            // authorization; CP Job start is the supported injector.
                            env_allowlist: Vec::new(),
                            timeout_secs: timeout_ms.div_ceil(1_000),
                        },
                        &self.job_engine.output_dir(&job_id),
                    )
                    .map_err(job_engine_error)?
                };
                let plan = crate::job_engine::LaunchPlan { shell, ..plan };
                self.job_engine
                    .start_in_workspace(Some(workspace_id), &job_id, plan)
                    .map_err(job_engine_error)?;
                let deadline = std::time::Instant::now()
                    + Duration::from_millis(timeout_ms.saturating_add(5_000));
                let snapshot = loop {
                    let snapshot = self
                        .job_engine
                        .snapshot(&job_id)
                        .map_err(job_engine_error)?;
                    if snapshot.status.is_terminal() {
                        break snapshot;
                    }
                    if cancel_token.is_cancelled() {
                        let cancel = self.job_engine.cancel(&job_id);
                        let confirmed = matches!(
                            cancel,
                            Ok(ref result)
                                if result.outcome
                                    == crate::job_engine::CancelOutcome::Cancelled
                        );
                        if let Err(error) = self.job_engine.cleanup(&job_id) {
                            tracing::warn!(job_id = %job_id, error = %error, "PLAN-0397: cancelled one-shot cleanup failed");
                        }
                        return Err(RuntimeError::Cancelled {
                            detail: format!("one-shot job {job_id} cancelled by request"),
                            confirmed,
                        });
                    }
                    if std::time::Instant::now() >= deadline {
                        let _ = self.job_engine.cancel(&job_id);
                        let _ = self.job_engine.cleanup(&job_id);
                        return Err(RuntimeError::ProcessTimeout {
                            detail: format!(
                                "one-shot job did not reach a terminal state within {timeout_ms}ms"
                            ),
                        });
                    }
                    tokio::time::sleep(Duration::from_millis(20)).await;
                };
                let read = |stream: &str| -> (String, bool) {
                    match self.job_engine.read_output(
                        &job_id,
                        stream,
                        Some(0),
                        output_limit.map(|value| value as usize),
                    ) {
                        Ok(chunk) => (chunk.data, chunk.truncated),
                        Err(_) => (String::new(), false),
                    }
                };
                let (stdout, stdout_truncated) = read("stdout");
                let (stderr, stderr_truncated) = read("stderr");
                if let Err(error) = self.job_engine.cleanup(&job_id) {
                    tracing::warn!(job_id = %job_id, error = %error, "PLAN-0397: one-shot job cleanup failed");
                }
                match snapshot.status {
                    crate::job_engine::JobStatus::TimedOut => Err(RuntimeError::ProcessTimeout {
                        detail: format!("process exceeded {timeout_ms}ms"),
                    }),
                    crate::job_engine::JobStatus::Cancelled => Err(RuntimeError::Cancelled {
                        detail: format!("one-shot job {job_id} was cancelled"),
                        confirmed: true,
                    }),
                    _ => Ok(serde_json::json!({
                        "stdout": stdout,
                        "stderr": stderr,
                        "exit_code": snapshot.exit_code.unwrap_or(-1),
                        "success": snapshot.exit_code == Some(0),
                        "stdout_truncated": stdout_truncated,
                        "stderr_truncated": stderr_truncated,
                    })),
                }
            }
            "write_file" => Ok(serde_json::json!({
                "message": fs::write_file_checked(
                    path(),
                    payload.get("content").and_then(Value::as_str).unwrap_or(""),
                    workspace_path,
                    payload
                        .get("expectedSha256")
                        .or_else(|| payload.get("expected_sha256"))
                        .and_then(Value::as_str),
                )
                .await?,
            })),
            "delete_directory" => Ok(serde_json::json!({
                "message": fs::delete_directory(
                    path(),
                    payload.get("recursive").and_then(Value::as_bool).unwrap_or(false),
                    workspace_path,
                )
                .await?
            })),
            "extract_pdf_text" => Ok(serde_json::json!({
                "content": fs::extract_pdf_text(path(), workspace_path).await?
            })),
            "delete_file" => Ok(serde_json::json!({
                "message": fs::delete_file(path(), workspace_path).await?
            })),
            "mkdir" => Ok(serde_json::json!({
                "message": fs::mkdir(path(), workspace_path).await?
            })),
            "move_file" => Ok(serde_json::json!({
                "message": fs::move_file(
                    payload.get("from").and_then(Value::as_str).unwrap_or(""),
                    payload.get("to").and_then(Value::as_str).unwrap_or(""),
                    workspace_path,
                )
                .await?,
            })),
            "copy_file" => Ok(serde_json::json!({
                "message": fs::copy_file(
                    payload.get("from").and_then(Value::as_str).unwrap_or(""),
                    payload.get("to").and_then(Value::as_str).unwrap_or(""),
                    workspace_path,
                )
                .await?,
            })),
            _ => Err(RuntimeError::Unsupported {
                capability: format!("direct-attach operation {operation}"),
                reason: "PROCESS_BACKEND_LAUNCH_PENDING".to_string(),
            }),
        }
    }
}
