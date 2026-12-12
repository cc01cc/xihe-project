use super::*;

impl WorkspaceExecutionRouter {
    pub(crate) async fn execute_direct_attach_operation(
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
                // 一次性命令也进 Job Object（与 Job 同一归属/终止实现）。
                // 返回契约与一次性命令一致（spec/workspace/sandbox-backend.md）。
                let tool_call_id = payload
                    .get("toolCallId")
                    .or_else(|| payload.get("requestId"))
                    .and_then(Value::as_str)
                    .map(str::to_string)
                    .unwrap_or_else(|| uuid::Uuid::new_v4().to_string());
                let job_id = format!("oneshot-{workspace_path}-{tool_call_id}");
                // 直连命令登记进 in-flight 注册表，取消请求经 token 命中。
                // 带上请求 correlation 的 invocation id，迟到终止才能解析新 target。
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
                            tracing::warn!(job_id = %job_id, error = %error, "cancelled one-shot cleanup failed");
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
                    tracing::warn!(job_id = %job_id, error = %error, "one-shot job cleanup failed");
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
