use super::*;

impl PluginRunner {
    pub(crate) async fn call(
        &mut self,
        method: &str,
        params: Value,
        timeout: Duration,
    ) -> Result<Value, RunnerError> {
        if !self.state.is_running() {
            return Err(RunnerError::NotRunning {
                state: self.state.label(),
            });
        }
        let id = self.next_id;
        self.next_id += 1;
        let frame = json!({"jsonrpc": "2.0", "id": id, "method": method, "params": params});
        self.write_frame(&frame).await?;
        let deadline = Instant::now() + timeout;
        let request_id = json!(id);
        loop {
            match tokio::time::timeout_at(deadline, self.read_frame()).await {
                Err(_) => {
                    let exit_code = self.kill_and_reap().await;
                    self.state = RunnerState::Crashed { exit_code };
                    return Err(RunnerError::Timeout {
                        method: method.to_string(),
                        timeout,
                    });
                }
                Ok(Err(error)) => {
                    let exit_code = self.observe_exit();
                    self.state = RunnerState::Crashed { exit_code };
                    return Err(error);
                }
                Ok(Ok(None)) => {
                    // stdout 关了 ⇒ 进程正在退出。给一小段有界时间让状态码落地，
                    // 否则 `try_wait` 可能抢在退出之前，把真实退出码报成 `None`。
                    let exit_code = self.reap_exit_code(Duration::from_millis(500)).await;
                    self.state = RunnerState::Crashed { exit_code };
                    return Err(RunnerError::Closed { exit_code });
                }
                Ok(Ok(Some(line))) => {
                    let Some(response) = match_response(&line, Some(&request_id)) else {
                        continue;
                    };
                    if let Some(error) = response.get("error") {
                        return Err(RunnerError::Protocol {
                            method: method.to_string(),
                            detail: error.to_string(),
                        });
                    }
                    return Ok(response.get("result").cloned().unwrap_or(Value::Null));
                }
            }
        }
    }

    pub(crate) async fn write_frame(&mut self, frame: &Value) -> Result<(), RunnerError> {
        let mut line =
            serde_json::to_vec(frame).map_err(|error| RunnerError::Io(io::Error::other(error)))?;
        line.push(b'\n');
        if line.len() > self.spec.max_frame_bytes {
            return Err(RunnerError::FrameTooLarge {
                limit: self.spec.max_frame_bytes,
            });
        }
        let state = self.state.label();
        let Some(stdin) = self.stdin.as_mut() else {
            return Err(RunnerError::NotRunning { state });
        };
        stdin.write_all(&line).await.map_err(RunnerError::Io)?;
        stdin.flush().await.map_err(RunnerError::Io)
    }

    /// 读下一帧（`Ok(None)` = stdout 关了，进程大概率已退出）。
    async fn read_frame(&mut self) -> Result<Option<Vec<u8>>, RunnerError> {
        loop {
            if let Some(line) = self.pending.pop_front() {
                if line.is_empty() {
                    continue;
                }
                return Ok(Some(line));
            }
            let read = self
                .stdout
                .read_until(b'\n', &mut self.buf)
                .await
                .map_err(RunnerError::Io)?;
            if read == 0 {
                return Ok(None);
            }
            if self.buf.len() > self.spec.max_frame_bytes {
                // 半帧就超限：先判死再返回，避免后续读到被截断的 JSON 拼出假应答。
                return Err(RunnerError::FrameTooLarge {
                    limit: self.spec.max_frame_bytes,
                });
            }
            self.pending.extend(split_complete_lines(&mut self.buf));
        }
    }

    /// 非阻塞看退出码（不 `wait`，避免在请求路径上无限挂住）。
    fn observe_exit(&mut self) -> Option<i32> {
        match self.child.try_wait() {
            Ok(Some(status)) => status.code(),
            _ => None,
        }
    }

    /// 已知进程正在退出时，用有界等待换到真实退出码（`None` = 超时内没退或没有状态码）。
    async fn reap_exit_code(&mut self, grace: Duration) -> Option<i32> {
        if let Some(code) = self.observe_exit() {
            return Some(code);
        }
        match tokio::time::timeout(grace, self.child.wait()).await {
            Ok(Ok(status)) => status.code(),
            _ => None,
        }
    }

    /// 杀进程组（Windows 走 `process_guard` 的 `taskkill /T /F` 口径，Unix 按进程组发 SIGKILL），
    /// 然后 `wait` 回收，返回退出码。
    pub(crate) async fn kill_and_reap(&mut self) -> Option<i32> {
        self.stdin = None;
        self.kill_child_tree().await;
        match self.child.wait().await {
            Ok(status) => status.code(),
            Err(_) => None,
        }
    }

    pub(crate) async fn kill_child_tree(&mut self) {
        let Some(pid) = self.child.id() else {
            return;
        };
        #[cfg(windows)]
        {
            if let Err(error) = crate::process_guard::terminate_process_tree(pid).await {
                tracing::warn!(pid, error = %error, "plugin runner tree kill failed");
            }
        }
        #[cfg(unix)]
        {
            // 子进程已 `process_group(0)` 自成进程组，按组发 SIGKILL。
            // `unsafe_code = "deny"`（crate lints）⇒ 不直接调 libc，走 `kill` 工具。
            let group = format!("-{pid}");
            let _ = Command::new("kill")
                .args(["-9", &group])
                .stdout(Stdio::null())
                .stderr(Stdio::null())
                .status()
                .await;
        }
        let _ = self.child.kill().await;
    }
}
