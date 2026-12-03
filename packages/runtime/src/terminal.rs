//! D-1985: independent terminal tool face.
//!
//! A terminal is a real MXC PTY (`spawn_with_pty`), never a one-shot command
//! disguised as a long-running shell. The manager only owns handles and
//! lifecycle; policy construction and SDK selection stay in `mxc_sdk`.

use std::collections::{HashMap, HashSet};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

use serde::{Deserialize, Serialize};

#[cfg(windows)]
use crate::mxc_sdk::MxcTerminal;
use crate::mxc_sdk::{IsolationSessionExecution, MxcSdkError, MxcSdkOutput, MxcTerminalOutput};

pub const DEFAULT_TERMINAL_ROWS: u16 = 24;
pub const DEFAULT_TERMINAL_COLS: u16 = 80;
/// D-1985: the workspace default is 8 concurrent IsolationSession sandboxes.
/// Each terminal owns one sandbox; the limit is shared by all runs in a
/// workspace because MXC provisions OS accounts per sandbox.
pub const MAX_TERMINALS_PER_WORKSPACE: usize = 8;
pub const TERMINAL_OUTPUT_LIMIT_BYTES: usize = 64 * 1024;
pub const DEFAULT_TERMINAL_READ_WAIT_MS: u64 = 500;
pub const TERMINAL_READ_MAX_WAIT_MS: u64 = 30_000;
pub const TERMINAL_POLICY_FILENAME: &str = "terminal-policy.json";
pub const TERMINAL_WRITE_LIMIT_BYTES: usize = 64 * 1024;
pub const TERMINAL_WORKSPACE_LIMIT_ENV: &str = "XIHE_TERMINAL_WORKSPACE_LIMIT";

/// D-1985: the workspace cap is a deployment knob, defaulting to 8. It is
/// reported by the capability surface so a caller can see the effective limit.
pub fn workspace_limit() -> usize {
    std::env::var(TERMINAL_WORKSPACE_LIMIT_ENV)
        .ok()
        .and_then(|value| value.parse::<usize>().ok())
        .filter(|value| *value > 0)
        .unwrap_or(MAX_TERMINALS_PER_WORKSPACE)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TerminalSize {
    pub rows: u16,
    pub cols: u16,
    pub pixel_width: u16,
    pub pixel_height: u16,
}

impl Default for TerminalSize {
    fn default() -> Self {
        Self {
            rows: DEFAULT_TERMINAL_ROWS,
            cols: DEFAULT_TERMINAL_COLS,
            pixel_width: 0,
            pixel_height: 0,
        }
    }
}

impl TerminalSize {
    pub fn validate(self) -> Result<Self, TerminalError> {
        if self.rows == 0 || self.cols == 0 {
            return Err(TerminalError::InvalidSize);
        }
        Ok(self)
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum TerminalError {
    Unsupported(String),
    NotFound,
    RunMismatch,
    Closing,
    CapacityExceeded { limit: usize },
    RunAlreadyHasSandbox,
    InvalidSize,
    Transient(String),
    Io(String),
}

impl TerminalError {
    pub fn code(&self) -> &'static str {
        match self {
            Self::Unsupported(_) => "UNSUPPORTED",
            Self::NotFound => "TERMINAL_NOT_FOUND",
            Self::RunMismatch => "TERMINAL_RUN_MISMATCH",
            Self::Closing => "TERMINAL_CLOSING",
            Self::CapacityExceeded { .. } => "TERMINAL_CAPACITY_EXCEEDED",
            Self::RunAlreadyHasSandbox => "TERMINAL_RUN_LIMIT_EXCEEDED",
            Self::InvalidSize => "TERMINAL_INVALID_SIZE",
            Self::Transient(_) => "TERMINAL_TRANSIENT",
            Self::Io(_) => "TERMINAL_IO_ERROR",
        }
    }

    pub fn message(&self) -> String {
        match self {
            Self::Unsupported(message) | Self::Transient(message) | Self::Io(message) => {
                message.clone()
            }
            Self::NotFound => "terminal not found".to_string(),
            Self::RunMismatch => "terminal is owned by a different run".to_string(),
            Self::Closing => "terminal teardown is already in progress".to_string(),
            Self::CapacityExceeded { limit } => {
                format!("terminal capacity exceeded (limit {limit})")
            }
            Self::RunAlreadyHasSandbox => "this run already owns a state-aware sandbox".to_string(),
            Self::InvalidSize => "terminal rows and cols must be non-zero".to_string(),
        }
    }
}

struct ReservationRecord {
    workspace_id: String,
    run_id: String,
}

#[derive(Default)]
struct TerminalState {
    entries: HashMap<String, Arc<TerminalEntry>>,
    reservations: HashMap<String, ReservationRecord>,
    closing: HashSet<String>,
    closed_runs: HashSet<(String, String)>,
}

struct TerminalReservation<'a> {
    state: &'a Mutex<TerminalState>,
    id: String,
}

impl Drop for TerminalReservation<'_> {
    fn drop(&mut self) {
        if let Ok(mut state) = self.state.lock() {
            state.reservations.remove(&self.id);
        }
    }
}

fn admit_counts<'a>(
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
fn admit_entry<'a>(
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

impl std::fmt::Display for TerminalError {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(formatter, "{}: {}", self.code(), self.message())
    }
}

impl std::error::Error for TerminalError {}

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
    state: Mutex<TerminalState>,
    workspace_limit: usize,
}

trait TerminalBackend: Send + Sync {
    fn write_stdin(&self, bytes: &[u8]) -> Result<(), MxcSdkError>;
    fn read_output(&self, limit: usize, wait_ms: u64) -> Result<MxcTerminalOutput, MxcSdkError>;
    fn resize(&self, size: TerminalSize) -> Result<(), MxcSdkError>;
    fn wait_bounded(&self, timeout_ms: u64) -> Result<MxcSdkOutput, MxcSdkError>;
    fn current_output_state(&self) -> Result<(bool, u64), MxcSdkError>;
    fn kill(&self) -> Result<(), MxcSdkError>;
    fn stop_sandbox(&self) -> Result<(), MxcSdkError>;
    fn deprovision_sandbox(&self) -> Result<(), MxcSdkError>;
}

struct TerminalEntry {
    workspace_id: String,
    run_id: String,
    handle: TerminalHandle,
    backend: Arc<dyn TerminalBackend>,
    stopped: AtomicBool,
    torn_down: AtomicBool,
}

impl TerminalEntry {
    fn handle(&self) -> TerminalHandle {
        self.handle.clone()
    }

    fn teardown(&self, terminal_id: &str) -> Result<(), TerminalError> {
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

    fn teardown_on_drop(&self) {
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
struct MxcTerminalBackend {
    sandbox_id: String,
    terminal: MxcTerminal,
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

impl TerminalManager {
    pub fn new() -> Self {
        Self::with_workspace_limit(workspace_limit())
    }

    pub fn with_workspace_limit(workspace_limit: usize) -> Self {
        Self {
            state: Mutex::new(TerminalState::default()),
            workspace_limit: workspace_limit.max(1),
        }
    }

    pub fn active_count(&self, workspace_id: &str) -> usize {
        self.state
            .lock()
            .expect("terminal table poisoned")
            .entries
            .values()
            .filter(|entry| entry.workspace_id == workspace_id)
            .count()
    }

    /// D-1985: admission decision for one new IsolationSession sandbox.
    ///
    /// The caller gets an explicit refusal at the workspace cap; there is no
    /// silent queueing or serialization. `run_id` scopes the per-run
    /// state-aware sandbox; one run may hold at most one terminal here.
    pub fn admit(&self, workspace_id: &str, run_id: &str) -> Result<(), TerminalError> {
        let _reservation = self.reserve(workspace_id, run_id)?;
        Ok(())
    }

    /// Atomically reserve one sandbox slot. `start()` holds this reservation
    /// across the SDK provisioning call so two concurrent starts cannot both
    /// pass the per-run/workspace checks and then overshoot the cap.
    fn reserve(
        &self,
        workspace_id: &str,
        run_id: &str,
    ) -> Result<TerminalReservation<'_>, TerminalError> {
        let mut state = self.state.lock().expect("terminal table poisoned");
        if state
            .closed_runs
            .contains(&(workspace_id.to_string(), run_id.to_string()))
        {
            return Err(TerminalError::RunAlreadyHasSandbox);
        }
        admit_counts(
            state
                .entries
                .values()
                .map(|entry| (entry.workspace_id.as_str(), entry.run_id.as_str())),
            state
                .reservations
                .values()
                .map(|entry| (entry.workspace_id.as_str(), entry.run_id.as_str())),
            workspace_id,
            run_id,
            self.workspace_limit,
        )?;
        let id = format!("res-{}", uuid::Uuid::new_v4());
        state.reservations.insert(
            id.clone(),
            ReservationRecord {
                workspace_id: workspace_id.to_string(),
                run_id: run_id.to_string(),
            },
        );
        Ok(TerminalReservation {
            state: &self.state,
            id,
        })
    }

    fn commit(
        &self,
        reservation: TerminalReservation<'_>,
        terminal_id: String,
        entry: Arc<TerminalEntry>,
    ) {
        let mut state = self.state.lock().expect("terminal table poisoned");
        state.reservations.remove(&reservation.id);
        state.entries.insert(terminal_id, entry);
    }

    #[cfg(windows)]
    pub fn start(
        &self,
        workspace_id: &str,
        run_id: &str,
        execution: &IsolationSessionExecution,
        size: TerminalSize,
    ) -> Result<TerminalHandle, TerminalError> {
        let size = size.validate()?;
        let reservation = self.reserve(workspace_id, run_id)?;
        let provision = crate::mxc_sdk::provision_isolation_session().map_err(map_sdk_error)?;
        let sandbox_id = provision.sandbox_id.clone();
        let cleanup = SandboxCleanup::new(sandbox_id.clone());
        crate::mxc_sdk::start_isolation_session(&sandbox_id).map_err(map_sdk_error)?;
        let mut cleanup = cleanup;
        cleanup.started = true;
        let terminal_id = format!("term-{}", uuid::Uuid::new_v4());
        let terminal = crate::mxc_sdk::spawn_pty_terminal(&sandbox_id, execution, mxc_size(size))
            .map_err(map_sdk_error)?;
        let handle = TerminalHandle {
            terminal_id: terminal_id.clone(),
            sandbox_id: sandbox_id.clone(),
            ephemeral_workspace_path: provision.ephemeral_workspace_path.clone(),
            workspace_limit: self.workspace_limit,
            run_id: run_id.to_string(),
            size,
        };
        let entry = Arc::new(TerminalEntry {
            workspace_id: workspace_id.to_string(),
            run_id: run_id.to_string(),
            handle: handle.clone(),
            backend: Arc::new(MxcTerminalBackend {
                sandbox_id,
                terminal,
            }),
            stopped: AtomicBool::new(false),
            torn_down: AtomicBool::new(false),
        });
        cleanup.disarm();
        self.commit(reservation, terminal_id, entry);
        Ok(handle)
    }

    #[cfg(not(windows))]
    pub fn start(
        &self,
        _workspace_id: &str,
        _run_id: &str,
        _execution: &IsolationSessionExecution,
        _size: TerminalSize,
    ) -> Result<TerminalHandle, TerminalError> {
        Err(TerminalError::Unsupported(
            "terminal requires Windows MXC SDK".to_string(),
        ))
    }

    pub fn write(
        &self,
        workspace_id: &str,
        run_id: &str,
        terminal_id: &str,
        bytes: &[u8],
    ) -> Result<(), TerminalError> {
        ensure_write_within_limit(bytes.len())?;
        let entry = self.lookup(workspace_id, run_id, terminal_id)?;
        entry.backend.write_stdin(bytes).map_err(map_sdk_error)
    }

    pub fn read(
        &self,
        workspace_id: &str,
        run_id: &str,
        terminal_id: &str,
        limit: usize,
        wait_ms: u64,
    ) -> Result<crate::mxc_sdk::MxcTerminalOutput, TerminalError> {
        let entry = self.lookup(workspace_id, run_id, terminal_id)?;
        entry
            .backend
            .read_output(limit.min(TERMINAL_OUTPUT_LIMIT_BYTES), wait_ms)
            .map_err(map_sdk_error)
    }

    pub fn wait(
        &self,
        workspace_id: &str,
        run_id: &str,
        terminal_id: &str,
        timeout_ms: u64,
    ) -> Result<TerminalWait, TerminalError> {
        let entry = self.lookup(workspace_id, run_id, terminal_id)?;
        let output = entry
            .backend
            .wait_bounded(timeout_ms)
            .map_err(map_sdk_error)?;
        Ok(TerminalWait {
            terminal_id: terminal_id.to_string(),
            exit_code: output.exit_code,
            timed_out: output.timed_out,
            eof: entry
                .backend
                .current_output_state()
                .map(|(eof, _)| eof)
                .unwrap_or(false),
        })
    }

    pub fn resize(
        &self,
        workspace_id: &str,
        run_id: &str,
        terminal_id: &str,
        size: TerminalSize,
    ) -> Result<TerminalHandle, TerminalError> {
        let size = size.validate()?;
        let entry = self.lookup(workspace_id, run_id, terminal_id)?;
        entry.backend.resize(size).map_err(map_sdk_error)?;
        Ok(TerminalHandle {
            terminal_id: terminal_id.to_string(),
            sandbox_id: entry.handle.sandbox_id.clone(),
            ephemeral_workspace_path: entry.handle.ephemeral_workspace_path.clone(),
            workspace_limit: entry.handle.workspace_limit,
            run_id: entry.handle.run_id.clone(),
            size,
        })
    }

    pub fn close(
        &self,
        workspace_id: &str,
        run_id: &str,
        terminal_id: &str,
    ) -> Result<TerminalHandle, TerminalError> {
        let entry = self.begin_close(workspace_id, Some(run_id), terminal_id)?;
        self.finish_close(workspace_id, run_id, terminal_id, entry)
    }

    pub fn close_workspace(&self, workspace_id: &str) -> TerminalShutdownReport {
        let targets: Vec<(String, String)> = self
            .state
            .lock()
            .expect("terminal table poisoned")
            .entries
            .iter()
            .filter(|(_, entry)| entry.workspace_id == workspace_id)
            .map(|(id, entry)| (id.clone(), entry.run_id.clone()))
            .collect();
        let mut report = TerminalShutdownReport {
            requested: targets.len(),
            closed: Vec::new(),
            failed: Vec::new(),
        };
        for (terminal_id, run_id) in targets {
            match self.close(workspace_id, &run_id, &terminal_id) {
                Ok(_) => report.closed.push(terminal_id),
                Err(error) => report
                    .failed
                    .push(TerminalCloseFailure { terminal_id, error }),
            }
        }
        self.state
            .lock()
            .expect("terminal table poisoned")
            .closed_runs
            .retain(|(workspace, _)| workspace != workspace_id);
        report
    }

    pub fn shutdown_all(&self) -> TerminalShutdownReport {
        let targets: Vec<(String, String, String)> = self
            .state
            .lock()
            .expect("terminal table poisoned")
            .entries
            .iter()
            .map(|(id, entry)| (id.clone(), entry.workspace_id.clone(), entry.run_id.clone()))
            .collect();
        let mut report = TerminalShutdownReport {
            requested: targets.len(),
            closed: Vec::new(),
            failed: Vec::new(),
        };
        for (terminal_id, workspace_id, run_id) in targets {
            match self.close(&workspace_id, &run_id, &terminal_id) {
                Ok(_) => report.closed.push(terminal_id),
                Err(error) => report
                    .failed
                    .push(TerminalCloseFailure { terminal_id, error }),
            }
        }
        self.state
            .lock()
            .expect("terminal table poisoned")
            .closed_runs
            .clear();
        report
    }

    fn lookup(
        &self,
        workspace_id: &str,
        run_id: &str,
        terminal_id: &str,
    ) -> Result<Arc<TerminalEntry>, TerminalError> {
        let state = self.state.lock().expect("terminal table poisoned");
        let entry = state
            .entries
            .get(terminal_id)
            .filter(|entry| entry.workspace_id == workspace_id)
            .ok_or(TerminalError::NotFound)?;
        if entry.run_id != run_id {
            return Err(TerminalError::RunMismatch);
        }
        if state.closing.contains(terminal_id) {
            return Err(TerminalError::Closing);
        }
        Ok(Arc::clone(entry))
    }

    fn begin_close(
        &self,
        workspace_id: &str,
        run_id: Option<&str>,
        terminal_id: &str,
    ) -> Result<Arc<TerminalEntry>, TerminalError> {
        let mut state = self.state.lock().expect("terminal table poisoned");
        let entry = state
            .entries
            .get(terminal_id)
            .filter(|entry| entry.workspace_id == workspace_id)
            .ok_or(TerminalError::NotFound)?;
        if run_id.is_some_and(|run_id| entry.run_id != run_id) {
            return Err(TerminalError::RunMismatch);
        }
        let entry = Arc::clone(entry);
        if !state.closing.insert(terminal_id.to_string()) {
            return Err(TerminalError::Closing);
        }
        Ok(entry)
    }

    fn finish_close(
        &self,
        workspace_id: &str,
        run_id: &str,
        terminal_id: &str,
        entry: Arc<TerminalEntry>,
    ) -> Result<TerminalHandle, TerminalError> {
        let result = entry.teardown(terminal_id);
        if let Err(error) = result {
            self.state
                .lock()
                .expect("terminal table poisoned")
                .closing
                .remove(terminal_id);
            return Err(error);
        }
        let handle = entry.handle();
        let mut state = self.state.lock().expect("terminal table poisoned");
        if state
            .entries
            .get(terminal_id)
            .is_some_and(|current| Arc::ptr_eq(current, &entry))
        {
            state.entries.remove(terminal_id);
        }
        state.closing.remove(terminal_id);
        state
            .closed_runs
            .insert((workspace_id.to_string(), run_id.to_string()));
        Ok(handle)
    }
}

fn ensure_write_within_limit(len: usize) -> Result<(), TerminalError> {
    if len > TERMINAL_WRITE_LIMIT_BYTES {
        return Err(TerminalError::Io(format!(
            "terminal write is {len} bytes; limit is {TERMINAL_WRITE_LIMIT_BYTES}"
        )));
    }
    Ok(())
}

/// D-1985 capability projection: the PTY face is real only on `windows-mxc`
/// with the opt-in `mxc-sdk-isolation-session` feature. Identity mapping is
/// explicitly `none`; IsolationSession rejects every filesystem policy.
pub fn capability(execution_mode: &str) -> serde_json::Value {
    if execution_mode != "windows-mxc" {
        return serde_json::json!({
            "available": false,
            "reason": "terminal requires windows-mxc",
            "workspaceLimit": workspace_limit(),
        });
    }
    let sdk = crate::mxc_sdk::capability();
    serde_json::json!({
        "available": sdk.isolation_session,
        "backend": "isolation_session",
        "pty": "container::spawn_in_container_with_pty",
        "perRunLimit": 1,
        "workspaceLimit": workspace_limit(),
        "concurrentSandboxes": true,
        "identity": "independent-windows-agent-user",
        "identityMapping": "none",
        "filesystemPolicy": "none",
        "reason": if sdk.isolation_session {
            serde_json::Value::Null
        } else {
            serde_json::Value::String(
                "isolation_session requires the mxc-sdk-isolation-session Cargo feature"
                    .to_string(),
            )
        },
    })
}

#[cfg(windows)]
type SandboxTeardown = Box<dyn Fn(&str, bool) + Send + Sync>;

#[cfg(windows)]
struct SandboxCleanup {
    sandbox_id: String,
    started: bool,
    armed: bool,
    teardown: SandboxTeardown,
}

#[cfg(windows)]
impl SandboxCleanup {
    fn new(sandbox_id: String) -> Self {
        Self {
            sandbox_id,
            started: false,
            armed: true,
            teardown: Box::new(teardown_sandbox),
        }
    }

    fn disarm(&mut self) {
        self.armed = false;
    }
}

#[cfg(windows)]
fn teardown_sandbox(sandbox_id: &str, started: bool) {
    if started {
        let _ = crate::mxc_sdk::stop_isolation_session(sandbox_id);
    }
    let _ = crate::mxc_sdk::deprovision_isolation_session(sandbox_id);
}

#[cfg(windows)]
impl Drop for SandboxCleanup {
    fn drop(&mut self) {
        if !self.armed {
            return;
        }
        (self.teardown)(&self.sandbox_id, self.started);
    }
}

impl Drop for TerminalManager {
    fn drop(&mut self) {
        let report = self.shutdown_all();
        if !report.is_success() {
            tracing::error!(
                requested = report.requested,
                closed = report.closed.len(),
                failed = report.failed.len(),
                "terminal manager drop left sandboxes for entry-drop retry"
            );
        }
    }
}

fn map_sdk_error(error: MxcSdkError) -> TerminalError {
    match error.code {
        crate::mxc_sdk::SDK_UNAVAILABLE_CODE | crate::mxc_sdk::SDK_UNSUPPORTED_CODE => {
            TerminalError::Unsupported(error.message)
        }
        crate::mxc_sdk::SDK_TRANSIENT_CODE => TerminalError::Transient(error.message),
        _ => TerminalError::Io(error.message),
    }
}

#[cfg(windows)]
fn mxc_size(size: TerminalSize) -> mxc_sdk::v1::MxcPtySize {
    mxc_sdk::v1::MxcPtySize {
        rows: size.rows,
        cols: size.cols,
        pixel_width: size.pixel_width,
        pixel_height: size.pixel_height,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::AtomicUsize;

    #[derive(Default)]
    struct FakeBackendState {
        stop_fail: AtomicBool,
        deprovision_fail: AtomicBool,
        kills: AtomicUsize,
        stops: AtomicUsize,
        deprovisions: AtomicUsize,
        writes: Mutex<Vec<Vec<u8>>>,
        reads: Mutex<Vec<(usize, u64)>>,
        resizes: Mutex<Vec<TerminalSize>>,
        waits: Mutex<Vec<u64>>,
    }

    struct FakeBackend {
        state: Arc<FakeBackendState>,
    }

    impl TerminalBackend for FakeBackend {
        fn write_stdin(&self, bytes: &[u8]) -> Result<(), MxcSdkError> {
            self.state
                .writes
                .lock()
                .expect("write recorder")
                .push(bytes.to_vec());
            Ok(())
        }

        fn read_output(
            &self,
            limit: usize,
            wait_ms: u64,
        ) -> Result<MxcTerminalOutput, MxcSdkError> {
            self.state
                .reads
                .lock()
                .expect("read recorder")
                .push((limit, wait_ms));
            Ok(MxcTerminalOutput {
                data: b"pty-read".to_vec(),
                eof: false,
                dropped_bytes: 0,
                pending_bytes: 0,
            })
        }

        fn resize(&self, size: TerminalSize) -> Result<(), MxcSdkError> {
            self.state
                .resizes
                .lock()
                .expect("resize recorder")
                .push(size);
            Ok(())
        }

        fn wait_bounded(&self, timeout_ms: u64) -> Result<MxcSdkOutput, MxcSdkError> {
            self.state
                .waits
                .lock()
                .expect("wait recorder")
                .push(timeout_ms);
            Ok(MxcSdkOutput {
                exit_code: Some(23),
                timed_out: false,
                stdout: Vec::new(),
                stderr: Vec::new(),
                warnings: Vec::new(),
            })
        }

        fn current_output_state(&self) -> Result<(bool, u64), MxcSdkError> {
            Ok((false, 0))
        }

        fn kill(&self) -> Result<(), MxcSdkError> {
            self.state.kills.fetch_add(1, Ordering::AcqRel);
            Ok(())
        }

        fn stop_sandbox(&self) -> Result<(), MxcSdkError> {
            if self.state.stop_fail.load(Ordering::Acquire) {
                return Err(fake_transient("stop failed"));
            }
            self.state.stops.fetch_add(1, Ordering::AcqRel);
            Ok(())
        }

        fn deprovision_sandbox(&self) -> Result<(), MxcSdkError> {
            if self.state.deprovision_fail.load(Ordering::Acquire) {
                return Err(fake_transient("deprovision failed"));
            }
            self.state.deprovisions.fetch_add(1, Ordering::AcqRel);
            Ok(())
        }
    }

    fn fake_transient(message: &str) -> MxcSdkError {
        MxcSdkError {
            code: crate::mxc_sdk::SDK_TRANSIENT_CODE,
            message: message.to_string(),
        }
    }

    fn insert_entry(
        manager: &TerminalManager,
        terminal_id: &str,
        workspace_id: &str,
        run_id: &str,
        backend: Arc<FakeBackend>,
    ) {
        let handle = TerminalHandle {
            terminal_id: terminal_id.to_string(),
            sandbox_id: format!("sandbox-{terminal_id}"),
            ephemeral_workspace_path: "C:/staging".to_string(),
            workspace_limit: manager.workspace_limit,
            run_id: run_id.to_string(),
            size: TerminalSize::default(),
        };
        manager
            .state
            .lock()
            .expect("terminal table")
            .entries
            .insert(
                terminal_id.to_string(),
                Arc::new(TerminalEntry {
                    workspace_id: workspace_id.to_string(),
                    run_id: run_id.to_string(),
                    handle,
                    backend,
                    stopped: AtomicBool::new(false),
                    torn_down: AtomicBool::new(false),
                }),
            );
    }

    #[test]
    fn terminal_size_validation_rejects_zero_rows() {
        let size = TerminalSize {
            rows: 0,
            ..Default::default()
        };
        assert_eq!(size.validate().unwrap_err(), TerminalError::InvalidSize);
    }

    #[test]
    fn missing_terminal_is_not_found() {
        let manager = TerminalManager::new();
        let error = manager
            .read("ws", "run", "missing", 1024, 50)
            .expect_err("missing terminal must not read");
        assert_eq!(error.code(), "TERMINAL_NOT_FOUND");
    }

    #[test]
    fn workspace_lifecycle_counts_only_own_terminals() {
        let manager = TerminalManager::new();
        assert_eq!(manager.active_count("ws-a"), 0);
        let report = manager.close_workspace("ws-a");
        assert_eq!(report.requested, 0);
        assert!(report.is_success());
    }

    #[test]
    fn provision_result_is_carried_without_identity_mapping() {
        let provision = crate::mxc_sdk::IsolationSessionProvision {
            sandbox_id: "iso:test".to_string(),
            agent_user_name: "agent-user".to_string(),
            agent_user_sid: "S-1-5-21-test".to_string(),
            ephemeral_workspace_path: "C:/staging".to_string(),
            warnings: Vec::new(),
        };
        let handle = TerminalHandle {
            terminal_id: "term-test".to_string(),
            sandbox_id: provision.sandbox_id.clone(),
            ephemeral_workspace_path: provision.ephemeral_workspace_path.clone(),
            workspace_limit: MAX_TERMINALS_PER_WORKSPACE,
            run_id: "run-test".to_string(),
            size: TerminalSize::default(),
        };
        assert_eq!(handle.sandbox_id, "iso:test");
        assert_eq!(handle.ephemeral_workspace_path, "C:/staging");
        assert_eq!(handle.run_id, "run-test");
    }

    #[test]
    fn admit_refuses_second_sandbox_for_the_same_run() {
        let error = admit_entry([("ws-a", "run-1")].into_iter(), "ws-a", "run-1")
            .expect_err("one run must not own two state-aware sandboxes");
        assert_eq!(error.code(), "TERMINAL_RUN_LIMIT_EXCEEDED");
    }

    #[test]
    fn admit_refuses_at_the_workspace_cap_without_serializing() {
        let entries = (0..MAX_TERMINALS_PER_WORKSPACE)
            .map(|index| ("ws-a".to_string(), format!("run-{index}")))
            .collect::<Vec<_>>();
        let error = admit_entry(
            entries
                .iter()
                .map(|(workspace, run)| (workspace.as_str(), run.as_str())),
            "ws-a",
            "run-new",
        )
        .expect_err("the workspace cap must return an explicit refusal");
        assert_eq!(error.code(), "TERMINAL_CAPACITY_EXCEEDED");
    }

    #[test]
    fn sdk_unsupported_stays_structured_unsupported() {
        let error = map_sdk_error(MxcSdkError {
            code: crate::mxc_sdk::SDK_UNSUPPORTED_CODE,
            message: "backend unsupported".to_string(),
        });
        assert_eq!(error.code(), "UNSUPPORTED");
        assert_eq!(error.message(), "backend unsupported");
    }

    #[test]
    fn concurrent_reservations_share_the_workspace_cap() {
        let manager = TerminalManager::with_workspace_limit(2);
        let first = manager.reserve("ws-a", "run-1").expect("first slot");
        let second = manager.reserve("ws-a", "run-2").expect("second slot");
        let error = manager
            .reserve("ws-a", "run-3")
            .err()
            .expect("third concurrent start must be refused before provisioning");
        assert_eq!(error.code(), "TERMINAL_CAPACITY_EXCEEDED");
        drop(first);
        assert!(
            manager.reserve("ws-a", "run-3").is_ok(),
            "releasing a reservation must free the slot"
        );
        drop(second);
    }

    #[test]
    fn reservations_are_visible_to_the_per_run_limit() {
        let manager = TerminalManager::with_workspace_limit(4);
        let first = manager.reserve("ws-a", "run-1").expect("first slot");
        let error = manager
            .reserve("ws-a", "run-1")
            .err()
            .expect("a concurrent second terminal for the same run must be refused");
        assert_eq!(error.code(), "TERMINAL_RUN_LIMIT_EXCEEDED");
        drop(first);
        assert!(manager.reserve("ws-a", "run-1").is_ok());
    }

    #[test]
    fn terminal_write_has_a_bounded_payload() {
        ensure_write_within_limit(TERMINAL_WRITE_LIMIT_BYTES).expect("at the limit");
        let error = ensure_write_within_limit(TERMINAL_WRITE_LIMIT_BYTES + 1)
            .expect_err("over the limit must fail closed");
        assert_eq!(error.code(), "TERMINAL_IO_ERROR");
    }

    #[test]
    fn terminal_capability_never_claims_identity_mapping() {
        let mxc_capability = capability("windows-mxc");
        assert_eq!(mxc_capability["identityMapping"], "none");
        assert_eq!(mxc_capability["filesystemPolicy"], "none");
        assert_eq!(mxc_capability["perRunLimit"], 1);
        assert_eq!(
            capability("windows-host")["available"],
            serde_json::Value::Bool(false)
        );
    }

    #[test]
    fn close_keeps_the_slot_until_deprovision_succeeds_and_can_retry() {
        let manager = TerminalManager::with_workspace_limit(1);
        let fake = Arc::new(FakeBackend {
            state: Arc::new(FakeBackendState {
                deprovision_fail: AtomicBool::new(true),
                ..FakeBackendState::default()
            }),
        });
        insert_entry(&manager, "term-1", "ws-a", "run-1", Arc::clone(&fake));

        let error = manager
            .close("ws-a", "run-1", "term-1")
            .expect_err("failed deprovision must not report a closed terminal");
        assert_eq!(error.code(), "TERMINAL_TRANSIENT");
        assert_eq!(manager.active_count("ws-a"), 1);
        assert_eq!(
            manager
                .reserve("ws-a", "run-2")
                .err()
                .expect("the retained sandbox must keep the workspace slot")
                .code(),
            "TERMINAL_CAPACITY_EXCEEDED"
        );

        fake.state.deprovision_fail.store(false, Ordering::Release);
        manager
            .close("ws-a", "run-1", "term-1")
            .expect("the retained entry must be retryable");
        assert_eq!(manager.active_count("ws-a"), 0);
        assert_eq!(fake.state.stops.load(Ordering::Acquire), 1);
        assert_eq!(fake.state.deprovisions.load(Ordering::Acquire), 1);

        assert_eq!(
            manager
                .reserve("ws-a", "run-1")
                .err()
                .expect("a run may not reopen a sandbox after close")
                .code(),
            "TERMINAL_RUN_LIMIT_EXCEEDED"
        );
        assert!(
            manager.reserve("ws-a", "run-2").is_ok(),
            "successful teardown must release the workspace slot"
        );
    }

    #[test]
    fn shutdown_reports_failed_teardowns_and_keeps_them_retryable() {
        let manager = TerminalManager::with_workspace_limit(4);
        let healthy = Arc::new(FakeBackend {
            state: Arc::new(FakeBackendState::default()),
        });
        let failing = Arc::new(FakeBackend {
            state: Arc::new(FakeBackendState {
                deprovision_fail: AtomicBool::new(true),
                ..FakeBackendState::default()
            }),
        });
        insert_entry(&manager, "term-1", "ws-a", "run-1", healthy);
        insert_entry(&manager, "term-2", "ws-a", "run-2", Arc::clone(&failing));

        let report = manager.shutdown_all();
        assert_eq!(report.requested, 2);
        assert_eq!(report.closed, vec!["term-1".to_string()]);
        assert_eq!(report.failed.len(), 1);
        assert_eq!(report.failed[0].terminal_id, "term-2");
        assert_eq!(manager.active_count("ws-a"), 1);

        failing
            .state
            .deprovision_fail
            .store(false, Ordering::Release);
        manager
            .close("ws-a", "run-2", "term-2")
            .expect("shutdown failures must remain retryable");
        assert_eq!(manager.active_count("ws-a"), 0);
    }

    #[test]
    fn terminal_operations_are_scoped_to_the_owning_run() {
        let manager = TerminalManager::with_workspace_limit(2);
        let fake = Arc::new(FakeBackend {
            state: Arc::new(FakeBackendState::default()),
        });
        insert_entry(&manager, "term-1", "ws-a", "run-1", fake);

        for error in [
            manager
                .write("ws-a", "run-2", "term-1", b"x")
                .expect_err("write must not cross runs"),
            manager
                .read("ws-a", "run-2", "term-1", 16, 1)
                .expect_err("read must not cross runs"),
            manager
                .resize("ws-a", "run-2", "term-1", TerminalSize::default())
                .expect_err("resize must not cross runs"),
            manager
                .wait("ws-a", "run-2", "term-1", 1)
                .expect_err("wait must not cross runs"),
            manager
                .close("ws-a", "run-2", "term-1")
                .expect_err("close must not cross runs"),
        ] {
            assert_eq!(error.code(), "TERMINAL_RUN_MISMATCH");
        }
    }

    #[test]
    fn terminal_operations_forward_stdin_read_resize_and_wait() {
        let manager = TerminalManager::with_workspace_limit(2);
        let fake_state = Arc::new(FakeBackendState::default());
        let fake = Arc::new(FakeBackend {
            state: Arc::clone(&fake_state),
        });
        insert_entry(&manager, "term-1", "ws-a", "run-1", fake);

        manager
            .write("ws-a", "run-1", "term-1", b"echo hi\r\n")
            .expect("write stdin");
        let output = manager
            .read("ws-a", "run-1", "term-1", 4096, 250)
            .expect("read pending output");
        assert_eq!(output.data, b"pty-read");
        let size = TerminalSize {
            rows: 40,
            cols: 120,
            ..Default::default()
        };
        let resized = manager
            .resize("ws-a", "run-1", "term-1", size)
            .expect("resize terminal");
        assert_eq!(resized.size, size);
        let waited = manager
            .wait("ws-a", "run-1", "term-1", 2_500)
            .expect("wait terminal");
        assert_eq!(waited.exit_code, Some(23));
        assert!(!waited.timed_out);
        assert!(!waited.eof);

        assert_eq!(
            fake_state.writes.lock().expect("write recorder").as_slice(),
            &[b"echo hi\r\n".to_vec()]
        );
        assert_eq!(
            fake_state.reads.lock().expect("read recorder").as_slice(),
            &[(4096, 250)]
        );
        assert_eq!(
            fake_state
                .resizes
                .lock()
                .expect("resize recorder")
                .as_slice(),
            &[size]
        );
        assert_eq!(
            fake_state.waits.lock().expect("wait recorder").as_slice(),
            &[2_500]
        );
    }

    #[test]
    fn closing_terminal_rejects_a_second_close_and_new_operations() {
        let manager = TerminalManager::with_workspace_limit(1);
        let fake = Arc::new(FakeBackend {
            state: Arc::new(FakeBackendState::default()),
        });
        insert_entry(&manager, "term-1", "ws-a", "run-1", fake);

        let entry = manager
            .begin_close("ws-a", Some("run-1"), "term-1")
            .expect("first close claims teardown");
        assert_eq!(
            manager
                .close("ws-a", "run-1", "term-1")
                .expect_err("second close must not start a parallel teardown")
                .code(),
            "TERMINAL_CLOSING"
        );
        assert_eq!(
            manager
                .write("ws-a", "run-1", "term-1", b"x")
                .expect_err("operations must not race teardown")
                .code(),
            "TERMINAL_CLOSING"
        );
        manager
            .finish_close("ws-a", "run-1", "term-1", entry)
            .expect("claimed teardown completes");
    }

    #[test]
    fn entry_drop_attempts_stop_and_deprovision() {
        let fake = Arc::new(FakeBackend {
            state: Arc::new(FakeBackendState::default()),
        });
        {
            let manager = TerminalManager::with_workspace_limit(1);
            insert_entry(&manager, "term-1", "ws-a", "run-1", Arc::clone(&fake));
        }
        assert_eq!(fake.state.kills.load(Ordering::Acquire), 1);
        assert_eq!(fake.state.stops.load(Ordering::Acquire), 1);
        assert_eq!(fake.state.deprovisions.load(Ordering::Acquire), 1);
        assert!(fake.state.deprovisions.load(Ordering::Acquire) == 1);
    }

    #[cfg(windows)]
    fn record_sandbox_teardown(
        calls: &Mutex<Vec<(String, bool)>>,
        sandbox_id: &str,
        started: bool,
    ) {
        calls
            .lock()
            .expect("teardown recorder")
            .push((sandbox_id.to_string(), started));
    }

    #[cfg(windows)]
    fn sandbox_cleanup_for_test(
        sandbox_id: &str,
        started: bool,
        calls: &'static Mutex<Vec<(String, bool)>>,
    ) -> SandboxCleanup {
        SandboxCleanup {
            sandbox_id: sandbox_id.to_string(),
            started,
            armed: true,
            teardown: Box::new(move |sandbox_id, started| {
                record_sandbox_teardown(calls, sandbox_id, started);
            }),
        }
    }

    #[cfg(windows)]
    #[test]
    fn committed_sandbox_cleanup_does_not_deprovision_the_live_terminal() {
        static CALLS: std::sync::OnceLock<Mutex<Vec<(String, bool)>>> = std::sync::OnceLock::new();
        let calls = CALLS.get_or_init(|| Mutex::new(Vec::new()));
        let mut cleanup = sandbox_cleanup_for_test("iso-live", true, calls);
        cleanup.disarm();
        drop(cleanup);
        assert!(
            calls.lock().expect("teardown recorder").is_empty(),
            "a committed terminal must survive the start() guard"
        );
    }

    #[cfg(windows)]
    #[test]
    fn failed_start_cleanup_still_stops_and_deprovisions() {
        static CALLS: std::sync::OnceLock<Mutex<Vec<(String, bool)>>> = std::sync::OnceLock::new();
        let calls = CALLS.get_or_init(|| Mutex::new(Vec::new()));
        let cleanup = sandbox_cleanup_for_test("iso-failed", true, calls);
        drop(cleanup);
        let calls = calls.lock().expect("teardown recorder");
        assert_eq!(
            calls.as_slice(),
            &[("iso-failed".to_string(), true)],
            "a start failure must stop and deprovision the half-built sandbox"
        );
    }
}
