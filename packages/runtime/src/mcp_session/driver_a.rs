use super::*;

impl SessionDriver {
    pub(crate) async fn run(mut self) {
        loop {
            tokio::select! {
                _ = self.cancel.cancelled() => {
                    self.terminate().await;
                    self.set_state(SessionStateKind::Stopped, None).await;
                    break;
                }
                command = self.cmd_rx.recv() => {
                    match command {
                        None => break,
                        Some(Command::Shutdown) => {
                            self.terminate().await;
                            self.set_state(SessionStateKind::Stopped, None).await;
                            break;
                        }
                        Some(Command::Request {
                            frame,
                            deadline,
                            respond,
                        }) => {
                            if Instant::now() >= deadline {
                                let _ = respond.send(Err(RuntimeError::McpSessionBusy {
                                    workspace_id: self.workspace_id.clone(),
                                    server_id: self.spec.server_id.clone(),
                                    detail: "request expired while queued".to_string(),
                                }));
                                continue;
                            }
                            if let Err(error) = self.ensure_ready().await {
                                let _ = respond.send(Err(error));
                                continue;
                            }
                            let result = self.roundtrip(&frame, deadline).await;
                            match result {
                                Ok(value) => {
                                    self.policy.on_success();
                                    let _ = respond.send(Ok(value));
                                }
                                Err(error) => {
                                    self.record_failure(&error.to_string()).await;
                                    let _ = respond.send(Err(error));
                                }
                            }
                        }
                    }
                }
            }
        }
        let _ = self.done.send(true);
    }

    /// 就绪保障：无进程则按预算重启；Failed 且冷却结束则半开重试一轮。
    pub(crate) async fn ensure_ready(&mut self) -> Result<()> {
        if let Some((line_rx, pending_lines)) = self
            .running
            .as_mut()
            .map(|running| (&mut running.line_rx, &mut running.pending_lines))
        {
            if !line_rx.is_closed() || !pending_lines.is_empty() {
                return Ok(());
            }
            // 读通道已关闭：进程已退出。
            self.record_failure("mcp server process exited").await;
        }
        let failed_without_cooldown = self.snapshot.read().await.state == SessionStateKind::Failed
            && !self.policy.cooldown_elapsed();
        if failed_without_cooldown {
            let reason = self.last_error().await;
            return Err(RuntimeError::McpSessionFailed {
                workspace_id: self.workspace_id.clone(),
                server_id: self.spec.server_id.clone(),
                reason,
            });
        }
        if self.policy.cooldown_elapsed() && self.policy.attempt() > RESTART_BUDGET {
            self.policy.reset_for_half_open();
        }
        if let Some(reason) = self.lane.unsupported_reason() {
            self.set_state(SessionStateKind::Failed, Some(reason.clone()))
                .await;
            return Err(RuntimeError::Unsupported {
                capability: "mcp.stdio.lane".to_string(),
                reason,
            });
        }
        // 预算内立即重试（退避 1/5/15s）。spawn 成功不等于协议成功，
        // 因此 budget 只在首个完整 round-trip 成功后清零。
        loop {
            if self.cancel.is_cancelled() {
                return Err(RuntimeError::McpSessionUnavailable {
                    workspace_id: self.workspace_id.clone(),
                    server_id: self.spec.server_id.clone(),
                    detail: "session cancelled while starting".to_string(),
                });
            }
            match self.start_process().await {
                Ok(()) => {
                    self.set_state(SessionStateKind::Ready, None).await;
                    return Ok(());
                }
                Err(StartProcessFailure::ExecutableNotFound { command }) => {
                    self.terminate().await;
                    let error = RuntimeError::McpExecutableNotFound {
                        workspace_id: self.workspace_id.clone(),
                        server_id: self.spec.server_id.clone(),
                        command,
                    };
                    self.set_state(SessionStateKind::Failed, Some(error.to_string()))
                        .await;
                    return Err(error);
                }
                Err(StartProcessFailure::Other(reason)) => match self.policy.on_failure() {
                    PolicyOutcome::RetryIn(delay) => {
                        self.set_state(SessionStateKind::Restarting, Some(reason.clone()))
                            .await;
                        tokio::select! {
                            _ = self.cancel.cancelled() => {
                                return Err(RuntimeError::McpSessionUnavailable {
                                    workspace_id: self.workspace_id.clone(),
                                    server_id: self.spec.server_id.clone(),
                                    detail: "session cancelled during restart backoff".to_string(),
                                });
                            }
                            _ = tokio::time::sleep(delay) => {}
                        }
                    }
                    PolicyOutcome::Exhausted => {
                        self.terminate().await;
                        self.set_state(SessionStateKind::Failed, Some(reason.clone()))
                            .await;
                        return Err(RuntimeError::McpSessionFailed {
                            workspace_id: self.workspace_id.clone(),
                            server_id: self.spec.server_id.clone(),
                            reason,
                        });
                    }
                },
            }
        }
    }

    pub(crate) async fn last_error(&self) -> String {
        self.snapshot
            .read()
            .await
            .last_error
            .clone()
            .unwrap_or_else(|| "mcp session failed".to_string())
    }

    pub(crate) async fn record_failure(&mut self, reason: &str) {
        self.terminate().await;
        match self.policy.on_failure() {
            PolicyOutcome::RetryIn(_) => {
                self.set_state(SessionStateKind::Restarting, Some(reason.to_string()))
                    .await;
            }
            PolicyOutcome::Exhausted => {
                self.set_state(SessionStateKind::Failed, Some(reason.to_string()))
                    .await;
            }
        }
    }

    pub(crate) async fn start_process(&mut self) -> std::result::Result<(), StartProcessFailure> {
        match self.lane.process_carrier() {
            Some("windows-host") => self.start_host_process().await,
            _ => Err(StartProcessFailure::Other(
                self.lane
                    .unsupported_reason()
                    .unwrap_or_else(|| "MCP session has no process carrier".to_string()),
            )),
        }
    }
}
