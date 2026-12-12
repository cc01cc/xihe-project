use super::*;

impl PluginRunner {
    /// spawn + 握手。任何一步失败都会先杀掉已起的进程再返回错误（不留孤儿）。
    pub async fn start(spec: PluginRunnerSpec) -> Result<Self, RunnerError> {
        spec.validate()?;
        let mut command = Command::new(&spec.program);
        command
            .args(&spec.args)
            .env_clear()
            .envs(runner_env(&spec))
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .kill_on_drop(true);
        if let Some(cwd) = &spec.cwd {
            command.current_dir(cwd);
        }
        #[cfg(windows)]
        {
            // 不建控制台窗口：插件没有可共享的控制台句柄，Ctrl+C 也不会串到它。
            const CREATE_NO_WINDOW: u32 = 0x0800_0000;
            command.creation_flags(CREATE_NO_WINDOW);
        }
        #[cfg(unix)]
        {
            // 自成进程组：崩溃回收时能整组杀，不会误伤 Runtime 自己的进程组。
            command.process_group(0);
        }
        let mut child = command.spawn().map_err(RunnerError::Spawn)?;
        let stdin = child
            .stdin
            .take()
            .ok_or_else(|| RunnerError::Io(io::Error::other("plugin runner stdin not captured")))?;
        let stdout = child.stdout.take().ok_or_else(|| {
            RunnerError::Io(io::Error::other("plugin runner stdout not captured"))
        })?;
        let stderr_tail = Arc::new(Mutex::new(VecDeque::new()));
        let stderr_task = child
            .stderr
            .take()
            .map(|stderr| tokio::spawn(drain_stderr(stderr, Arc::clone(&stderr_tail))));
        let mut runner = Self {
            spec,
            child,
            stdin: Some(stdin),
            stdout: BufReader::new(stdout),
            stderr_tail,
            stderr_task,
            state: RunnerState::Starting,
            next_id: 1,
            buf: Vec::new(),
            pending: VecDeque::new(),
        };
        if let Err(error) = runner.handshake().await {
            runner.kill_and_reap().await;
            return Err(error);
        }
        runner.state = RunnerState::Ready;
        Ok(runner)
    }

    #[must_use]
    pub fn spec(&self) -> &PluginRunnerSpec {
        &self.spec
    }

    #[must_use]
    pub fn state(&self) -> &RunnerState {
        &self.state
    }

    /// 子进程 PID（宿主命名空间）；进程已退出时仍返回它的 pid。
    #[must_use]
    pub fn pid(&self) -> Option<u32> {
        self.child.id()
    }

    /// 留存的 stderr 行（最多 [`STDERR_TAIL_LINES`] 行，单行已截断）。
    #[must_use]
    pub fn stderr_tail(&self) -> Vec<String> {
        self.stderr_tail.lock().map_or_else(
            |_| Vec::new(),
            |tail| tail.iter().cloned().collect::<Vec<String>>(),
        )
    }

    /// 已留存行数（健康快照用，避免把整段 stderr 搬进快照）。
    #[must_use]
    pub fn stderr_lines(&self) -> usize {
        self.stderr_tail.lock().map_or(0, |tail| tail.len())
    }

    /// 发一个 JSON-RPC 请求并等**同 id** 的应答（`request_timeout` 预算）。
    pub async fn request(&mut self, method: &str, params: Value) -> Result<Value, RunnerError> {
        let timeout = self.spec.request_timeout;
        self.call(method, params, timeout).await
    }

    /// 发一个通知（无 `id`，不等应答）。
    pub async fn notify(&mut self, method: &str, params: Value) -> Result<(), RunnerError> {
        let frame = json!({"jsonrpc": "2.0", "method": method, "params": params});
        self.write_frame(&frame).await
    }

    /// 优雅停：先关 stdin（MCP stdio 服务端看到 EOF 就该自己退），宽限期内没退再杀进程组。
    /// 幂等：已 `stopped` 再调直接返回 `Ok`。
    pub async fn stop(&mut self) -> Result<(), RunnerError> {
        if matches!(self.state, RunnerState::Stopped) {
            return Ok(());
        }
        self.stdin = None;
        let grace = self.spec.stop_grace;
        let exit_code = match tokio::time::timeout(grace, self.child.wait()).await {
            Ok(Ok(status)) => status.code(),
            Ok(Err(error)) => return Err(RunnerError::Io(error)),
            Err(_) => self.kill_and_reap().await,
        };
        self.state = RunnerState::Stopped;
        if let Some(task) = self.stderr_task.take() {
            task.abort();
        }
        tracing::debug!(
            plugin_id = %self.spec.plugin_id,
            exit_code = ?exit_code,
            "plugin runner stopped"
        );
        Ok(())
    }

    /// 健康快照（`key` 由注册表给，runner 自己不知道注册表键）。
    #[must_use]
    pub fn health(&self, key: &str) -> RunnerHealth {
        RunnerHealth {
            key: key.to_string(),
            plugin_id: self.spec.plugin_id.clone(),
            version: self.spec.version.clone(),
            digest: self.spec.digest.clone(),
            pid: self.child.id(),
            state: self.state.label().to_string(),
            exit_code: match &self.state {
                RunnerState::Crashed { exit_code } => *exit_code,
                _ => None,
            },
            stderr_lines: self.stderr_lines(),
        }
    }

    /// `initialize` + `notifications/initialized`。协议参数与 `remote_mcp` 的 HTTP 路径同源，
    /// 免得 stdio 与 HTTP 两条 connector 对同一个 MCP 服务说两种话。
    async fn handshake(&mut self) -> Result<(), RunnerError> {
        let timeout = self.spec.startup_timeout;
        let result = self
            .call("initialize", initialize_params(), timeout)
            .await?;
        // 协商下来的版本只留证：stdio 侧没有 HTTP 头要带版本，本 runner 不按版本分支。
        let negotiated = result
            .get("protocolVersion")
            .and_then(Value::as_str)
            .unwrap_or_default();
        tracing::debug!(
            plugin_id = %self.spec.plugin_id,
            negotiated,
            "plugin runner initialized"
        );
        self.notify("notifications/initialized", json!({})).await
    }
}
