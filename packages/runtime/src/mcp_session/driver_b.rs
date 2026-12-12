use super::*;

impl SessionDriver {
    pub(crate) async fn start_host_process(
        &mut self,
    ) -> std::result::Result<(), StartProcessFailure> {
        let mut command = tokio::process::Command::new(&self.spec.command);
        command
            .args(&self.spec.args)
            .current_dir(&self.workspace_path)
            .env_clear()
            .envs(mcp_host_env())
            .stdin(std::process::Stdio::piped())
            .stdout(std::process::Stdio::piped())
            .stderr(std::process::Stdio::piped())
            .kill_on_drop(true);
        #[cfg(unix)]
        command.process_group(0);
        #[cfg(windows)]
        {
            // Same console-hiding rule as the process guard: a console child of a
            // console-less Runtime must not pop a window.
            const CREATE_NO_WINDOW: u32 = 0x0800_0000;
            command.creation_flags(CREATE_NO_WINDOW);
        }
        let mut child = command.spawn().map_err(|error| {
            self.capability_failed(format!("host spawn failed: {error}"));
            if error.kind() == ErrorKind::NotFound {
                StartProcessFailure::ExecutableNotFound {
                    command: self.spec.command.clone(),
                }
            } else {
                StartProcessFailure::Other(format!("host spawn failed: {error}"))
            }
        })?;
        let (stdout, stderr, stdin) = match (|| -> std::result::Result<_, String> {
            let stdout = child
                .stdout
                .take()
                .ok_or_else(|| "host child has no stdout".to_string())?;
            let stderr = child
                .stderr
                .take()
                .ok_or_else(|| "host child has no stderr".to_string())?;
            let stdin = child
                .stdin
                .take()
                .ok_or_else(|| "host child has no stdin".to_string())?;
            Ok((stdout, stderr, stdin))
        })() {
            Ok(pipes) => pipes,
            Err(reason) => {
                reap_host_child(&self.workspace_id, &self.spec.server_id, child).await;
                return Err(StartProcessFailure::Other(reason));
            }
        };
        self.capability_ok().await;
        let (line_tx, line_rx) = mpsc::unbounded_channel();
        tokio::spawn(host_reader_task(stdout, stderr, line_tx));
        self.running = Some(HostRunning {
            child,
            input: stdin,
            line_rx,
            pending_lines: VecDeque::new(),
        });
        info!(
            workspace_id = %self.workspace_id,
            server_id = %self.spec.server_id,
            lane = self.lane.code(),
            command = %self.spec.command,
            "mcp session host process started"
        );
        Ok(())
    }

    pub(crate) async fn roundtrip(&mut self, frame: &[u8], deadline: Instant) -> Result<Value> {
        let request_id = serde_json::from_slice::<Value>(frame)
            .ok()
            .and_then(|value| value.get("id").cloned());
        let Some(running) = self.running.as_mut() else {
            return Err(RuntimeError::McpSessionUnavailable {
                workspace_id: self.workspace_id.clone(),
                server_id: self.spec.server_id.clone(),
                detail: "session process not running".to_string(),
            });
        };
        let mut bytes = frame.to_vec();
        if bytes.last() != Some(&b'\n') {
            bytes.push(b'\n');
        }
        running
            .input
            .write_all(&bytes)
            .await
            .map_err(|error| RuntimeError::McpSessionFailed {
                workspace_id: self.workspace_id.clone(),
                server_id: self.spec.server_id.clone(),
                reason: format!("write failed: {error}"),
            })?;
        running
            .input
            .flush()
            .await
            .map_err(|error| RuntimeError::McpSessionFailed {
                workspace_id: self.workspace_id.clone(),
                server_id: self.spec.server_id.clone(),
                reason: format!("flush failed: {error}"),
            })?;
        let cancel = self.cancel.clone();

        loop {
            let remaining = deadline.saturating_duration_since(Instant::now());
            if remaining.is_zero() {
                return Err(RuntimeError::McpSessionBusy {
                    workspace_id: self.workspace_id.clone(),
                    server_id: self.spec.server_id.clone(),
                    detail: "response wait exceeded deadline".to_string(),
                });
            }
            while let Some(line) = running.pending_lines.pop_front() {
                if let Some(value) = match_response(&line, request_id.as_ref()) {
                    return Ok(value);
                }
            }
            let event = tokio::select! {
                _ = cancel.cancelled() => {
                    return Err(RuntimeError::McpSessionFailed {
                        workspace_id: self.workspace_id.clone(),
                        server_id: self.spec.server_id.clone(),
                        reason: "request cancelled".to_string(),
                    });
                }
                result = tokio::time::timeout(remaining, running.line_rx.recv()) => result,
            };
            match event {
                Err(_) => {
                    return Err(RuntimeError::McpSessionBusy {
                        workspace_id: self.workspace_id.clone(),
                        server_id: self.spec.server_id.clone(),
                        detail: "response timeout".to_string(),
                    });
                }
                Ok(None) => {
                    return Err(RuntimeError::McpSessionFailed {
                        workspace_id: self.workspace_id.clone(),
                        server_id: self.spec.server_id.clone(),
                        reason: "session stream closed".to_string(),
                    });
                }
                Ok(Some(LineEvent::Closed(reason))) => {
                    return Err(RuntimeError::McpSessionFailed {
                        workspace_id: self.workspace_id.clone(),
                        server_id: self.spec.server_id.clone(),
                        reason: reason.unwrap_or_else(|| "session stream closed".to_string()),
                    });
                }
                Ok(Some(LineEvent::Line(line))) => {
                    if let Some(value) = match_response(&line, request_id.as_ref()) {
                        return Ok(value);
                    }
                    // 无 id 通知 / 非匹配响应：旁路记录，不计入响应。
                    warn!(
                        workspace_id = %self.workspace_id,
                        server_id = %self.spec.server_id,
                        frame = %String::from_utf8_lossy(&line),
                        "mcp session unsolicited frame ignored"
                    );
                }
            }
        }
    }

    /// 终止进程：先关 stdin 等待自然退出，超时后按宿主 PID 杀整棵进程树。
    pub(crate) async fn terminate(&mut self) {
        let Some(mut running) = self.running.take() else {
            return;
        };
        let _ = running.input.shutdown().await;
        if tokio::time::timeout(Duration::from_secs(3), running.child.wait())
            .await
            .is_ok()
        {
            return;
        }
        #[cfg(windows)]
        if let Some(pid) = running.child.id()
            && let Err(error) = crate::process_guard::terminate_process_tree(pid).await
        {
            warn!(
                workspace_id = %self.workspace_id,
                server_id = %self.spec.server_id,
                error = %error,
                "mcp session tree kill failed"
            );
        }
        let _ = running.child.start_kill();
        let _ = tokio::time::timeout(Duration::from_secs(3), running.child.wait()).await;
    }

    pub(crate) async fn capability_ok(&mut self) {
        *self.capability.write().await = Capability::probed_ok();
    }

    pub(crate) fn capability_failed(&self, reason: String) {
        if let Ok(mut capability) = self.capability.try_write() {
            *capability = Capability {
                declared: true,
                probed: Some(false),
                reason: Some(reason),
            };
        }
    }

    pub(crate) async fn set_state(&mut self, state: SessionStateKind, error: Option<String>) {
        let mut snapshot = self.snapshot.write().await;
        if snapshot.state != state || error.is_some() {
            info!(
                workspace_id = %self.workspace_id,
                server_id = %snapshot.server_id,
                from = ?snapshot.state,
                to = ?state,
                reason = error.as_deref().unwrap_or(""),
                "mcp_session_transition"
            );
        }
        snapshot.state = state;
        if let Some(error) = error {
            snapshot.last_error = Some(error);
        } else if state == SessionStateKind::Ready {
            snapshot.last_error = None;
        }
        snapshot.attempt = self.policy.attempt();
        snapshot.since_ms = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_millis() as u64)
            .unwrap_or(snapshot.since_ms);
    }
}
