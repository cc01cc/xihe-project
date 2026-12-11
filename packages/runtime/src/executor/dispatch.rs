//! Generic dispatch entry, existing-container exec, and sandbox error mapping.
//!
//! task-1269: moved verbatim out of `executor.rs` (pure split, no behaviour change).

use super::*;

impl WorkspaceExecutionRouter {
    /// PLAN-0347 T1.1：`SandboxBackend::execute` 的通用入口（operation + payload）。
    /// 沿用既有 per-request exec 语义（ensure → 容器内单帧操作）。
    pub async fn execute_op(
        &self,
        workspace_id: &str,
        operation: &str,
        payload: Value,
    ) -> Result<Value> {
        self.exec_oneshot(workspace_id, operation, payload).await
    }

    /// Executes against the already-materialized container **without**
    /// re-materializing the workspace or refreshing its activity timestamp.
    /// Used by the periodic job cleanup so an idle workspace is neither
    /// started nor kept alive by maintenance traffic.
    pub(super) async fn exec_oneshot_existing(
        &self,
        workspace_id: &str,
        operation: &str,
        payload: Value,
    ) -> Result<Value> {
        self.exec_oneshot_inner(workspace_id, operation, payload)
            .await
    }

    pub(super) async fn exec_oneshot_inner(
        &self,
        workspace_id: &str,
        operation: &str,
        payload: Value,
    ) -> Result<Value> {
        let container_name = Self::container_name(workspace_id);
        let request_id = crate::request_id::current();
        // Register under the canonical CP-provided `toolCallId` so a
        // cancel request can address this exact run. The guard removes the
        // entry on every exit path.
        let correlation = tool_timeout::current_correlation();
        let in_flight_state = correlation.tool_call_id.as_deref().map(|tool_call_id| {
            let registration = self.in_flight.register_with_invocation(
                workspace_id,
                tool_call_id,
                correlation.invocation_id.clone(),
            );
            InFlightState {
                tool_call_id: tool_call_id.to_string(),
                token: registration.token.clone(),
                outcome: registration.outcome.clone(),
            }
        });
        let _in_flight_guard = in_flight_state.as_ref().map(|state| InFlightGuard {
            registry: self.in_flight.clone(),
            tool_call_id: state.tool_call_id.clone(),
        });
        let cancel_token = in_flight_state.as_ref().map(|state| state.token.clone());
        let op = OperationRequest {
            operation: operation.to_string(),
            payload,
            request_id: Some(request_id.clone()),
        };
        let op_json = serde_json::to_string(&op)
            .map_err(|e| RuntimeError::InvalidPath(format!("serialize op: {e}")))?;
        let exec = self
            .docker
            .create_exec(
                &container_name,
                CreateExecOptions {
                    attach_stdin: Some(true),
                    attach_stdout: Some(true),
                    attach_stderr: Some(true),
                    tty: Some(false),
                    cmd: Some(vec![
                        "xihe-container-runtime".to_string(),
                        "--oneshot".to_string(),
                    ]),
                    ..Default::default()
                },
            )
            .await
            .map_err(|e| RuntimeError::Docker(format!("create_exec {container_name}: {e}")))?;
        let start = self
            .docker
            .start_exec(
                &exec.id,
                Some(StartExecOptions {
                    detach: false,
                    tty: false,
                    output_capacity: Some(8 * 1024),
                }),
            )
            .await
            .map_err(|e| RuntimeError::Docker(format!("start_exec {container_name}: {e}")))?;
        let (mut output, mut input) = match start {
            StartExecResults::Attached { output, input } => (output, input),
            StartExecResults::Detached => {
                return Err(RuntimeError::Docker(
                    "exec unexpectedly detached".to_string(),
                ));
            }
        };
        // PLAN-0317 T2.9：登记 exec 句柄，供追偿循环检查原执行是否仍在运行。
        if let Some(state) = &in_flight_state {
            self.in_flight
                .attach_exec(&state.tool_call_id, &container_name, &exec.id);
        }
        let mut op_bytes = op_json.into_bytes();
        op_bytes.push(b'\n');
        input
            .write_all(&op_bytes)
            .await
            .map_err(|e| RuntimeError::Docker(format!("write stdin: {e}")))?;
        input
            .flush()
            .await
            .map_err(|e| RuntimeError::Docker(format!("flush stdin: {e}")))?;
        // PLAN-0317 T2.2（决策 #13）：stdin 保持打开，超时/取消时写入中止帧；
        // 仅在确认失败时以关闭写端（EOF）兜底。
        let collector = tokio::spawn(async move {
            let mut stdout_buf: Vec<u8> = Vec::new();
            let mut stderr_buf: Vec<u8> = Vec::new();
            let mut stream_err: Option<String> = None;
            while let Some(item) = output.next().await {
                match item {
                    Ok(bollard::container::LogOutput::StdOut { message }) => {
                        stdout_buf.extend_from_slice(&message);
                        // xihe-container-runtime --oneshot keeps stdin open so the host can
                        // send an abort frame while the operation is running. A successful
                        // response is nevertheless a single JSON line; waiting for Docker
                        // exec EOF here deadlocks normal operations until the 30s guard fires.
                        // Stop at the first protocol frame and close stdin below.
                        if message.contains(&b'\n') {
                            break;
                        }
                    }
                    Ok(bollard::container::LogOutput::StdErr { message }) => {
                        stderr_buf.extend_from_slice(&message)
                    }
                    Ok(bollard::container::LogOutput::Console { message }) => {
                        stdout_buf.extend_from_slice(&message);
                        if message.contains(&b'\n') {
                            break;
                        }
                    }
                    Ok(bollard::container::LogOutput::StdIn { .. }) => {}
                    Err(e) => {
                        stream_err = Some(format!("stream error: {e}"));
                        break;
                    }
                }
            }
            (stdout_buf, stderr_buf, stream_err)
        });
        let effective = tool_timeout::current_or_resolve();
        tracing::info!(
            target: "timeout",
            operation = %operation,
            workspace_id = %workspace_id,
            "tool exec wait: {}{}",
            effective.signature(),
            correlation.render()
        );
        enum WaitOutcome {
            Finished(CollectJoin),
            Aborted(&'static str),
        }
        let mut collector = collector;
        let cancel_arm = {
            let token = cancel_token.clone();
            async move {
                match token {
                    Some(token) => token.cancelled_owned().await,
                    None => std::future::pending::<()>().await,
                }
            }
        };
        let outcome = tokio::select! {
            biased;
            res = &mut collector => WaitOutcome::Finished(res),
            _ = cancel_arm => WaitOutcome::Aborted("cancel"),
            _ = tokio::time::sleep(Duration::from_secs(effective.seconds)) => WaitOutcome::Aborted("timeout"),
        };
        let (stdout_buf, stderr_buf, stream_err) = match outcome {
            WaitOutcome::Finished(joined) => match joined {
                Ok(collected) => {
                    // The response frame is complete, but the container-side abort monitor
                    // intentionally still owns stdin. Closing the write side lets the
                    // oneshot process exit instead of leaking an attached exec session.
                    let _ = input.shutdown().await;
                    collected
                }
                Err(join_err) => {
                    return Err(RuntimeError::Docker(format!(
                        "collect task failed: {join_err}"
                    )));
                }
            },
            WaitOutcome::Aborted(reason) => {
                tracing::warn!(
                    target: "timeout",
                    operation = %operation,
                    workspace_id = %workspace_id,
                    reason,
                    "tool exec abort: {}{}",
                    effective.timeout_signature(),
                    correlation.render()
                );
                let abort_frame = b"{\"abort\":true}\n";
                let sent =
                    input.write_all(abort_frame).await.is_ok() && input.flush().await.is_ok();
                let mut reply = if sent {
                    tokio::time::timeout(ABORT_CONFIRM_WAIT, &mut collector)
                        .await
                        .ok()
                } else {
                    None
                };
                if reply.is_none() {
                    // EOF 兜底：关闭写端同样触发容器侧监听。
                    let _ = input.shutdown().await;
                    reply = tokio::time::timeout(ABORT_EOF_WAIT, &mut collector)
                        .await
                        .ok();
                }
                let confirmed = reply.is_some();
                if let Some(state) = &in_flight_state {
                    let _ = state
                        .outcome
                        .send(Some(ExecutionEnd::Cancelled { confirmed }));
                    if !confirmed {
                        // PLAN-0317 T2.9（决策 #14）：未确认终止保留条目供追偿。
                        self.in_flight.retain_for_retry(&state.tool_call_id);
                    }
                }
                if reason == "timeout" {
                    return Err(RuntimeError::Timeout {
                        detail: format!(
                            "{}{}",
                            effective.timeout_signature(),
                            correlation.render()
                        ),
                    });
                }
                return Err(RuntimeError::Cancelled {
                    detail: format!("confirmed={confirmed}{}", correlation.render()),
                    confirmed,
                });
            }
        };
        if let Some(state) = &in_flight_state {
            let _ = state.outcome.send(Some(ExecutionEnd::Completed));
        }
        if let Some(e) = stream_err {
            return Err(RuntimeError::Docker(e));
        }
        let stdout_str = String::from_utf8_lossy(&stdout_buf).trim().to_string();
        if stdout_str.is_empty() {
            return Err(RuntimeError::Docker(format!(
                "empty response for {operation}, stderr: {}",
                String::from_utf8_lossy(&stderr_buf)
            )));
        }
        let json_line = stdout_str
            .lines()
            .rfind(|l| !l.trim().is_empty())
            .unwrap_or(&stdout_str);
        let resp: OperationResponse = serde_json::from_str(json_line).map_err(|e| {
            RuntimeError::Docker(format!("parse exec response: {e}, raw: {json_line}"))
        })?;
        if resp.ok {
            Ok(resp.result)
        } else {
            let code = resp
                .error_code
                .clone()
                .unwrap_or_else(|| "EXEC_FAILED".to_string());
            let msg = resp
                .error
                .map(|e| e.message)
                .unwrap_or_else(|| "unknown".to_string());
            Err(Self::map_sandbox_error(&code, msg))
        }
    }

    /// 沙盒错误码 → 错误类型（PLAN-0308 T3.4：`TIMEOUT` 必须保持超时语义，
    /// 并由 host 补全来源 / valueOrigin / toolCallId；此前落到 Docker 错误会丢掉归因）。
    pub(super) fn map_sandbox_error(code: &str, msg: String) -> RuntimeError {
        match code {
            "PATH_TRAVERSAL" => RuntimeError::PathTraversal { path: msg },
            "BOUNDARY_DENIED" => RuntimeError::PathTraversal { path: msg },
            "SYMLINK_ESCAPE" => RuntimeError::SymlinkEscape {
                path: msg.clone(),
                resolved: msg,
            },
            "INVALID_PATH" => RuntimeError::InvalidPath(msg),
            "FILE_NOT_FOUND" => RuntimeError::FileNotFound(msg),
            "FILE_CONFLICT" => RuntimeError::FileConflict { path: msg },
            "WORKSPACE_NOT_FOUND" => RuntimeError::WorkspaceNotFound(msg),
            "PAYLOAD_TOO_LARGE" => RuntimeError::PayloadTooLarge {
                actual: FILE_OPERATION_MAX_PAYLOAD_BYTES.saturating_add(1),
                limit: FILE_OPERATION_MAX_PAYLOAD_BYTES,
            },
            "UNSUPPORTED" => RuntimeError::Unsupported {
                capability: "file-operation".to_string(),
                reason: msg,
            },
            "TIMEOUT" => RuntimeError::Timeout {
                detail: format!(
                    "{}{} mechanism=guard",
                    tool_timeout::current_or_resolve().timeout_signature(),
                    tool_timeout::current_correlation().render()
                ),
            },
            // PLAN-0317 T2.2（决策 #13）：容器确认终止时回 CANCELLED 帧。
            "CANCELLED" => RuntimeError::Cancelled {
                detail: msg,
                confirmed: true,
            },
            _ => RuntimeError::Docker(format!("{code}: {msg}")),
        }
    }
}
