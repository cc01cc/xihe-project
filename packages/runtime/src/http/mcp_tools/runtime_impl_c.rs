use super::*;

#[tool_router(router = tools_c, vis = "pub(crate)")]
impl XiheRuntime {
    #[tool(
        description = "Click a ref from the latest browser_snapshot (e.g. r3) or a CSS selector. Refs are invalidated by navigation; re-run browser_snapshot after a navigation."
    )]
    pub(crate) async fn browser_click(
        &self,
        Parameters(BrowserClickRequest { target }): Parameters<BrowserClickRequest>,
    ) -> Result<Json<browser_tools::ClickOutcome>, String> {
        self.browser
            .click(&target)
            .await
            .map(Json)
            .map_err(|error| error.render())
    }

    #[tool(
        description = "Capture a PNG screenshot of the current viewport. The full image is written under the workspace artifact directory and returned by reference; only a small JPEG preview is inlined."
    )]
    pub(crate) async fn browser_take_screenshot(
        &self,
    ) -> Result<Json<browser_tools::ScreenshotOutcome>, String> {
        self.browser
            .screenshot()
            .await
            .map(Json)
            .map_err(|error| error.render())
    }

    #[tool(
        description = "Execute a long-running command in the background and return a jobId; timeout is in seconds and is clamped to the configured maximum — an omitted timeout uses the configured default, an explicit 0 is clamped to the maximum, and a maximum of 0 means no limit. Output is not returned here: read it page-wise with read_command_output (each stream is retained up to 1 MiB, and truncated=true marks that cap)."
    )]
    pub(crate) async fn start_background_process(
        &self,
        Parameters(StartBackgroundProcessRequest {
            command,
            args,
            timeout,
            cwd,
            root_id,
        }): Parameters<StartBackgroundProcessRequest>,
    ) -> Result<String, String> {
        let root_id = self.tool_root_id(root_id.as_deref())?;
        let boundary = self.root_boundary_for(&root_id).await?;
        let cwd = execution_cwd(&boundary, cwd.as_deref())?;
        self.router
            .start_background_process_in_root(&self.ws_id, &boundary, &cwd, &command, args, timeout)
            .await
            .map_err(|e| e.to_string())
    }

    #[tool(description = "List all background processes for this workspace")]
    pub(crate) async fn list_background_processes(
        &self,
    ) -> Result<Json<Vec<sandbox::BackgroundProcess>>, String> {
        let val = self
            .router
            .list_background_processes(&self.ws_id)
            .await
            .map_err(|e| e.to_string())?;
        let jobs: Vec<sandbox::BackgroundProcess> =
            serde_json::from_value(val.get("jobs").cloned().unwrap_or(val))
                .map_err(|e| e.to_string())?;
        Ok(Json(jobs))
    }

    #[tool(description = "Get status of a background process by jobId")]
    pub(crate) async fn get_background_process(
        &self,
        Parameters(JobIdRequest { job_id }): Parameters<JobIdRequest>,
    ) -> Result<Json<sandbox::BackgroundProcess>, String> {
        let val = self
            .router
            .get_background_process(&self.ws_id, &job_id)
            .await
            .map_err(|e| e.to_string())?;
        let proc: sandbox::BackgroundProcess =
            serde_json::from_value(val).map_err(|e| e.to_string())?;
        Ok(Json(proc))
    }

    #[tool(description = "Cancel a background process by jobId")]
    pub(crate) async fn cancel_background_process(
        &self,
        Parameters(JobIdRequest { job_id }): Parameters<JobIdRequest>,
    ) -> Result<String, String> {
        let val = self
            .router
            .cancel_background_process(&self.ws_id, &job_id)
            .await
            .map_err(|e| e.to_string())?;
        Ok(val
            .get("status")
            .and_then(|v| v.as_str())
            .unwrap_or("cancelled")
            .to_string())
    }

    #[tool(
        description = "Start an interactive terminal (real MXC PTY on IsolationSession; never a one-shot command). The process runs under an independent Windows agent user that is NOT mapped to any XH member and has no filesystem policy. Returns a terminalId for terminal_write / terminal_read / terminal_resize / terminal_close. Requires the windows-mxc execution mode on Windows (isolation_session is compiled into every Windows build)."
    )]
    pub(crate) async fn terminal_start(
        &self,
        Parameters(TerminalStartRequest {
            command,
            args,
            run_id,
            rows,
            cols,
        }): Parameters<TerminalStartRequest>,
    ) -> Result<Json<serde_json::Value>, String> {
        #[cfg(not(windows))]
        {
            let _ = (command, args, run_id, rows, cols);
            return Err("UNSUPPORTED: terminal requires Windows MXC SDK".to_string());
        }
        #[cfg(windows)]
        {
            let correlation = tool_timeout::current_correlation();
            let run_id = terminal_run_id_with(&correlation, run_id.as_deref())?;
            let size = xihe_runtime::terminal::TerminalSize {
                rows: rows.unwrap_or(xihe_runtime::terminal::DEFAULT_TERMINAL_ROWS),
                cols: cols.unwrap_or(xihe_runtime::terminal::DEFAULT_TERMINAL_COLS),
                ..Default::default()
            };
            let mode = self
                .router
                .materialized_execution_mode(&self.ws_id)
                .await
                .map_err(|error| {
                    format!(
                        "TERMINAL_WORKSPACE_UNAVAILABLE: workspace materialization failed: {error}"
                    )
                })?;
            if mode != "windows-mxc" {
                return Err(format!(
                    "UNSUPPORTED: terminal requires windows-mxc, got {mode}"
                ));
            }
            let command_line = std::iter::once(command)
                .chain(args)
                .map(|part| xihe_runtime::process_guard::quote_windows_argument(&part))
                .collect::<Vec<_>>()
                .join(" ");
            let execution = xihe_runtime::mxc_sdk::IsolationSessionExecution {
                command_line,
                // The IsolationSession agent account cannot see the caller's
                // workspace path. Leave cwd unset so MXC uses the sandbox's
                // own session default; stage files through the shared
                // `ephemeralWorkspacePath` returned by terminal_start.
                cwd: None,
                timeout_ms: None,
            };
            let handle = self
                .terminals
                .start(&self.ws_id, &run_id, &execution, size)
                .map_err(|error| error.to_string())?;
            tracing::info!(
                workspace_id = %self.ws_id,
                terminal_id = %handle.terminal_id,
                run_id = %handle.run_id,
                invocation_id = correlation.invocation_id.as_deref().unwrap_or("-"),
                "terminal started under the CP-issued run identity"
            );
            Ok(Json(serde_json::json!({
                "terminalId": handle.terminal_id,
                "runId": handle.run_id,
                "sandboxId": handle.sandbox_id,
                "ephemeralWorkspacePath": handle.ephemeral_workspace_path,
                "workspaceLimit": handle.workspace_limit,
                "size": handle.size,
            })))
        }
    }

    #[tool(
        description = "Write stdin bytes to an existing terminal; data is passed through byte-for-byte (send a trailing newline explicitly when the program expects Enter)"
    )]
    pub(crate) async fn terminal_write(
        &self,
        Parameters(TerminalWriteRequest { terminal_id, data }): Parameters<TerminalWriteRequest>,
    ) -> Result<String, String> {
        let run_id = trusted_terminal_run_id()?;
        self.terminals
            .write(&self.ws_id, &run_id, &terminal_id, data.as_bytes())
            .map_err(|error| error.to_string())?;
        Ok("written".to_string())
    }

    #[tool(
        description = "Read pending merged terminal output with a bounded wait (default 500 ms); an empty result means no output arrived in the window"
    )]
    pub(crate) async fn terminal_read(
        &self,
        Parameters(TerminalReadRequest {
            terminal_id,
            limit,
            wait_ms,
        }): Parameters<TerminalReadRequest>,
    ) -> Result<Json<serde_json::Value>, String> {
        let run_id = trusted_terminal_run_id()?;
        let output = self
            .terminals
            .read(
                &self.ws_id,
                &run_id,
                &terminal_id,
                limit.unwrap_or(xihe_runtime::terminal::TERMINAL_OUTPUT_LIMIT_BYTES),
                wait_ms
                    .unwrap_or(xihe_runtime::terminal::DEFAULT_TERMINAL_READ_WAIT_MS)
                    .min(xihe_runtime::terminal::TERMINAL_READ_MAX_WAIT_MS),
            )
            .map_err(|error| error.to_string())?;
        Ok(Json(serde_json::json!({
            "terminalId": terminal_id,
            "output": String::from_utf8_lossy(&output.data),
            "bytes": output.data.len(),
            "eof": output.eof,
            "droppedBytes": output.dropped_bytes,
            "pendingBytes": output.pending_bytes,
        })))
    }

    #[tool(description = "Resize an existing terminal")]
    pub(crate) async fn terminal_resize(
        &self,
        Parameters(TerminalResizeRequest {
            terminal_id,
            rows,
            cols,
        }): Parameters<TerminalResizeRequest>,
    ) -> Result<Json<serde_json::Value>, String> {
        let run_id = trusted_terminal_run_id()?;
        let handle = self
            .terminals
            .resize(
                &self.ws_id,
                &run_id,
                &terminal_id,
                xihe_runtime::terminal::TerminalSize {
                    rows,
                    cols,
                    ..Default::default()
                },
            )
            .map_err(|error| error.to_string())?;
        Ok(Json(
            serde_json::json!({ "terminalId": handle.terminal_id, "size": handle.size }),
        ))
    }

    #[tool(description = "Close an existing terminal")]
    pub(crate) async fn terminal_close(
        &self,
        Parameters(TerminalCloseRequest { terminal_id }): Parameters<TerminalCloseRequest>,
    ) -> Result<String, String> {
        let run_id = trusted_terminal_run_id()?;
        let handle = self
            .terminals
            .close(&self.ws_id, &run_id, &terminal_id)
            .map_err(|error| error.to_string())?;
        Ok(format!("closed {}", handle.terminal_id))
    }

    #[tool(
        description = "Wait up to timeoutMs for an existing terminal to exit; returns exitCode/timedOut/eof. The terminal remains owned by terminal_close."
    )]
    pub(crate) async fn terminal_wait(
        &self,
        Parameters(TerminalWaitRequest {
            terminal_id,
            timeout_ms,
        }): Parameters<TerminalWaitRequest>,
    ) -> Result<Json<serde_json::Value>, String> {
        let run_id = trusted_terminal_run_id()?;
        let wait = self
            .terminals
            .wait(
                &self.ws_id,
                &run_id,
                &terminal_id,
                timeout_ms
                    .unwrap_or(xihe_runtime::terminal::DEFAULT_TERMINAL_READ_WAIT_MS)
                    .min(xihe_runtime::terminal::TERMINAL_READ_MAX_WAIT_MS),
            )
            .map_err(|error| error.to_string())?;
        Ok(Json(serde_json::json!({
            "terminalId": wait.terminal_id,
            "exitCode": wait.exit_code,
            "timedOut": wait.timed_out,
            "eof": wait.eof,
        })))
    }
}
