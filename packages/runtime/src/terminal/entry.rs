use super::*;

pub(crate) fn admit_counts<'a>(
    entries: impl Iterator<Item = (&'a str, &'a str)>,
    reservations: impl Iterator<Item = (&'a str, &'a str)>,
    workspace_id: &str,
    run_id: &str,
    limit: usize,
) -> Result<(), TerminalError> {
    let mut workspace_count = 0usize;
    let mut run_has_sandbox = false;
    for (entry_workspace, entry_run) in entries.chain(reservations) {
        if entry_workspace != workspace_id {
            continue;
        }
        workspace_count += 1;
        if entry_run == run_id {
            run_has_sandbox = true;
        }
    }
    if run_has_sandbox {
        return Err(TerminalError::RunAlreadyHasSandbox);
    }
    if workspace_count >= limit {
        return Err(TerminalError::CapacityExceeded { limit });
    }
    Ok(())
}

#[cfg(test)]
pub(crate) fn admit_entry<'a>(
    entries: impl Iterator<Item = (&'a str, &'a str)>,
    workspace_id: &str,
    run_id: &str,
) -> Result<(), TerminalError> {
    admit_counts(
        entries,
        std::iter::empty(),
        workspace_id,
        run_id,
        MAX_TERMINALS_PER_WORKSPACE,
    )
}

/// Opaque terminal handle returned to the caller.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TerminalHandle {
    pub terminal_id: String,
    /// Opaque MXC sandbox id. One ChatRun owns at most one of these.
    pub sandbox_id: String,
    /// Shared staging directory between the calling user and the sandbox agent
    /// user. This is not a per-XH-member file boundary.
    pub ephemeral_workspace_path: String,
    /// Bounded per-workspace sandbox limit in force when the terminal started.
    pub workspace_limit: usize,
    /// The run that owns this state-aware sandbox.
    pub run_id: String,
    pub size: TerminalSize,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TerminalWait {
    pub terminal_id: String,
    pub exit_code: Option<i32>,
    pub timed_out: bool,
    pub eof: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TerminalCloseFailure {
    pub terminal_id: String,
    pub error: TerminalError,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TerminalShutdownReport {
    pub requested: usize,
    pub closed: Vec<String>,
    pub failed: Vec<TerminalCloseFailure>,
}

impl TerminalShutdownReport {
    pub fn is_success(&self) -> bool {
        self.failed.is_empty()
    }
}

impl std::fmt::Display for TerminalShutdownReport {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let failed_ids = self
            .failed
            .iter()
            .map(|failure| failure.terminal_id.as_str())
            .collect::<Vec<_>>()
            .join(",");
        write!(
            formatter,
            "requested={} closed={} failed={} failedIds=[{}]",
            self.requested,
            self.closed.len(),
            self.failed.len(),
            failed_ids
        )
    }
}

pub struct TerminalManager {
    pub(crate) state: Mutex<TerminalState>,
    pub(crate) workspace_limit: usize,
}

pub(crate) trait TerminalBackend: Send + Sync {
    fn write_stdin(&self, bytes: &[u8]) -> Result<(), MxcSdkError>;
    fn read_output(&self, limit: usize, wait_ms: u64) -> Result<MxcTerminalOutput, MxcSdkError>;
    fn resize(&self, size: TerminalSize) -> Result<(), MxcSdkError>;
    fn wait_bounded(&self, timeout_ms: u64) -> Result<MxcSdkOutput, MxcSdkError>;
    fn current_output_state(&self) -> Result<(bool, u64), MxcSdkError>;
    fn kill(&self) -> Result<(), MxcSdkError>;
    fn stop_sandbox(&self) -> Result<(), MxcSdkError>;
    fn deprovision_sandbox(&self) -> Result<(), MxcSdkError>;
}

pub(crate) struct TerminalEntry {
    pub(crate) workspace_id: String,
    pub(crate) run_id: String,
    pub(crate) handle: TerminalHandle,
    pub(crate) backend: Arc<dyn TerminalBackend>,
    pub(crate) stopped: AtomicBool,
    pub(crate) torn_down: AtomicBool,
}

impl TerminalEntry {
    pub(crate) fn handle(&self) -> TerminalHandle {
        self.handle.clone()
    }

    pub(crate) fn teardown(&self, terminal_id: &str) -> Result<(), TerminalError> {
        if let Err(error) = self.backend.kill() {
            tracing::warn!(
                terminal_id = %terminal_id,
                error = %error,
                "terminal PTY kill failed; continuing sandbox teardown"
            );
        }
        if !self.stopped.load(Ordering::Acquire) {
            match self.backend.stop_sandbox() {
                Ok(()) => {
                    self.stopped.store(true, Ordering::Release);
                }
                Err(error) if error.is_teardown_complete() => {
                    self.stopped.store(true, Ordering::Release);
                }
                Err(error) => {
                    return Err(map_sdk_error(error));
                }
            }
        }
        if !self.torn_down.load(Ordering::Acquire) {
            match self.backend.deprovision_sandbox() {
                Ok(()) => {
                    self.torn_down.store(true, Ordering::Release);
                }
                Err(error) if error.is_teardown_complete() => {
                    self.torn_down.store(true, Ordering::Release);
                }
                Err(error) => {
                    return Err(map_sdk_error(error));
                }
            }
        }
        Ok(())
    }

    pub(crate) fn teardown_on_drop(&self) {
        let terminal_id = &self.handle.terminal_id;
        if let Err(error) = self.backend.kill() {
            tracing::warn!(
                terminal_id = %terminal_id,
                error = %error,
                "terminal PTY kill failed during drop"
            );
        }
        if !self.stopped.load(Ordering::Acquire) {
            match self.backend.stop_sandbox() {
                Ok(()) => {
                    self.stopped.store(true, Ordering::Release);
                }
                Err(error) if error.is_teardown_complete() => {
                    self.stopped.store(true, Ordering::Release);
                }
                Err(error) => {
                    tracing::warn!(
                        terminal_id = %terminal_id,
                        error = %error,
                        "terminal sandbox stop failed during drop"
                    );
                }
            }
        }
        if !self.torn_down.load(Ordering::Acquire) {
            match self.backend.deprovision_sandbox() {
                Ok(()) => {
                    self.torn_down.store(true, Ordering::Release);
                }
                Err(error) if error.is_teardown_complete() => {
                    self.torn_down.store(true, Ordering::Release);
                }
                Err(error) => {
                    tracing::error!(
                        terminal_id = %terminal_id,
                        error = %error,
                        "terminal sandbox deprovision failed during drop"
                    );
                }
            }
        }
    }
}

impl Drop for TerminalEntry {
    fn drop(&mut self) {
        if !self.torn_down.load(Ordering::Acquire) {
            self.teardown_on_drop();
        }
    }
}

#[cfg(windows)]
pub(crate) struct MxcTerminalBackend {
    pub(crate) sandbox_id: String,
    pub(crate) terminal: MxcTerminal,
}

#[cfg(windows)]
impl TerminalBackend for MxcTerminalBackend {
    fn write_stdin(&self, bytes: &[u8]) -> Result<(), MxcSdkError> {
        self.terminal.write_stdin(bytes)
    }

    fn read_output(&self, limit: usize, wait_ms: u64) -> Result<MxcTerminalOutput, MxcSdkError> {
        self.terminal.read_output(limit, wait_ms)
    }

    fn resize(&self, size: TerminalSize) -> Result<(), MxcSdkError> {
        self.terminal.resize(mxc_size(size))
    }

    fn wait_bounded(&self, timeout_ms: u64) -> Result<MxcSdkOutput, MxcSdkError> {
        self.terminal.wait_bounded(timeout_ms)
    }

    fn current_output_state(&self) -> Result<(bool, u64), MxcSdkError> {
        self.terminal.current_output_state()
    }

    fn kill(&self) -> Result<(), MxcSdkError> {
        self.terminal.kill()
    }

    fn stop_sandbox(&self) -> Result<(), MxcSdkError> {
        crate::mxc_sdk::stop_isolation_session(&self.sandbox_id)
    }

    fn deprovision_sandbox(&self) -> Result<(), MxcSdkError> {
        crate::mxc_sdk::deprovision_isolation_session(&self.sandbox_id)
    }
}

impl Default for TerminalManager {
    fn default() -> Self {
        Self::new()
    }
}
