//! D-1985: independent terminal tool face.
//!
//! A terminal is a real MXC PTY (`spawn_with_pty`), never a one-shot command
//! disguised as a long-running shell. The manager only owns handles and
//! lifecycle; policy construction and SDK selection stay in `mxc_sdk`.

use std::collections::HashMap;
use std::sync::{Arc, Mutex};

use serde::{Deserialize, Serialize};

use crate::mxc_sdk::{IsolationSessionExecution, MxcSdkError, MxcTerminal};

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
    CapacityExceeded { limit: usize },
    RunAlreadyHasSandbox,
    InvalidSize,
    Io(String),
}

impl TerminalError {
    pub fn code(&self) -> &'static str {
        match self {
            Self::Unsupported(_) => "UNSUPPORTED",
            Self::NotFound => "TERMINAL_NOT_FOUND",
            Self::CapacityExceeded { .. } => "TERMINAL_CAPACITY_EXCEEDED",
            Self::RunAlreadyHasSandbox => "TERMINAL_RUN_LIMIT_EXCEEDED",
            Self::InvalidSize => "TERMINAL_INVALID_SIZE",
            Self::Io(_) => "TERMINAL_IO_ERROR",
        }
    }

    pub fn message(&self) -> String {
        match self {
            Self::Unsupported(message) | Self::Io(message) => message.clone(),
            Self::NotFound => "terminal not found".to_string(),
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

pub struct TerminalManager {
    state: Mutex<TerminalState>,
    workspace_limit: usize,
}

struct TerminalEntry {
    workspace_id: String,
    run_id: String,
    handle: TerminalHandle,
    #[cfg(windows)]
    sandbox_id: String,
    #[cfg(windows)]
    terminal: MxcTerminal,
}

impl TerminalEntry {
    fn handle(&self) -> TerminalHandle {
        self.handle.clone()
    }
}

impl Drop for TerminalEntry {
    fn drop(&mut self) {
        // Defensive last resort: an entry dropped outside `close()` must not
        // leave the PTY process running. Sandbox teardown belongs to
        // `close()` / `shutdown_all()` so its failures are visible.
        #[cfg(windows)]
        {
            let _ = self.terminal.kill();
        }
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
        let cleanup = SandboxCleanup {
            sandbox_id: sandbox_id.clone(),
            started: false,
        };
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
            sandbox_id,
            terminal,
        });
        cleanup.started = false;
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

    #[cfg(windows)]
    pub fn write(
        &self,
        workspace_id: &str,
        terminal_id: &str,
        bytes: &[u8],
    ) -> Result<(), TerminalError> {
        ensure_write_within_limit(bytes.len())?;
        let entry = self.lookup(workspace_id, terminal_id)?;
        entry.terminal.write_stdin(bytes).map_err(map_sdk_error)
    }

    #[cfg(not(windows))]
    pub fn write(
        &self,
        _workspace_id: &str,
        _terminal_id: &str,
        _bytes: &[u8],
    ) -> Result<(), TerminalError> {
        Err(TerminalError::Unsupported(
            "terminal requires Windows MXC SDK".to_string(),
        ))
    }

    #[cfg(windows)]
    pub fn read(
        &self,
        workspace_id: &str,
        terminal_id: &str,
        limit: usize,
        wait_ms: u64,
    ) -> Result<crate::mxc_sdk::MxcTerminalOutput, TerminalError> {
        let entry = self.lookup(workspace_id, terminal_id)?;
        entry
            .terminal
            .read_output(limit.min(TERMINAL_OUTPUT_LIMIT_BYTES), wait_ms)
            .map_err(map_sdk_error)
    }

    #[cfg(windows)]
    pub fn wait(
        &self,
        workspace_id: &str,
        terminal_id: &str,
        timeout_ms: u64,
    ) -> Result<TerminalWait, TerminalError> {
        let entry = self.lookup(workspace_id, terminal_id)?;
        let output =
            crate::mxc_sdk::wait_pty(&entry.terminal, timeout_ms).map_err(map_sdk_error)?;
        Ok(TerminalWait {
            terminal_id: terminal_id.to_string(),
            exit_code: output.exit_code,
            timed_out: output.timed_out,
            eof: entry
                .terminal
                .current_output_state()
                .map(|(eof, _)| eof)
                .unwrap_or(false),
        })
    }

    #[cfg(not(windows))]
    pub fn wait(
        &self,
        _workspace_id: &str,
        _terminal_id: &str,
        _timeout_ms: u64,
    ) -> Result<TerminalWait, TerminalError> {
        Err(TerminalError::Unsupported(
            "terminal requires Windows MXC SDK".to_string(),
        ))
    }

    #[cfg(not(windows))]
    pub fn read(
        &self,
        _workspace_id: &str,
        _terminal_id: &str,
        _limit: usize,
        _wait_ms: u64,
    ) -> Result<crate::mxc_sdk::MxcTerminalOutput, TerminalError> {
        Err(TerminalError::Unsupported(
            "terminal requires Windows MXC SDK".to_string(),
        ))
    }

    #[cfg(windows)]
    pub fn resize(
        &self,
        workspace_id: &str,
        terminal_id: &str,
        size: TerminalSize,
    ) -> Result<TerminalHandle, TerminalError> {
        let size = size.validate()?;
        let entry = self.lookup(workspace_id, terminal_id)?;
        entry
            .terminal
            .resize(mxc_size(size))
            .map_err(map_sdk_error)?;
        Ok(TerminalHandle {
            terminal_id: terminal_id.to_string(),
            sandbox_id: entry.handle.sandbox_id.clone(),
            ephemeral_workspace_path: entry.handle.ephemeral_workspace_path.clone(),
            workspace_limit: entry.handle.workspace_limit,
            run_id: entry.handle.run_id.clone(),
            size,
        })
    }

    #[cfg(not(windows))]
    pub fn resize(
        &self,
        _workspace_id: &str,
        _terminal_id: &str,
        _size: TerminalSize,
    ) -> Result<TerminalHandle, TerminalError> {
        Err(TerminalError::Unsupported(
            "terminal requires Windows MXC SDK".to_string(),
        ))
    }

    #[cfg(windows)]
    pub fn close(
        &self,
        workspace_id: &str,
        terminal_id: &str,
    ) -> Result<TerminalHandle, TerminalError> {
        let entry = self.lookup(workspace_id, terminal_id)?;
        let kill_error = entry.terminal.kill().err();
        let handle = entry.handle();
        self.state
            .lock()
            .expect("terminal table poisoned")
            .entries
            .remove(terminal_id);
        let stop_error = crate::mxc_sdk::stop_isolation_session(&entry.sandbox_id).err();
        let deprovision_error =
            crate::mxc_sdk::deprovision_isolation_session(&entry.sandbox_id).err();
        if let Some(error) = &kill_error {
            tracing::warn!(
                terminal_id = %terminal_id,
                error = %error,
                "terminal PTY kill failed; continuing sandbox teardown"
            );
        }
        if let Some(error) = &stop_error {
            tracing::warn!(
                terminal_id = %terminal_id,
                sandbox_id = %entry.sandbox_id,
                error = %error,
                "terminal sandbox stop failed; deprovision still attempted"
            );
        }
        if let Some(error) = deprovision_error {
            return Err(TerminalError::Io(format!(
                "terminal {terminal_id} removed but sandbox deprovision failed: {}",
                error.message
            )));
        }
        Ok(handle)
    }

    #[cfg(not(windows))]
    pub fn close(
        &self,
        _workspace_id: &str,
        _terminal_id: &str,
    ) -> Result<TerminalHandle, TerminalError> {
        Err(TerminalError::Unsupported(
            "terminal requires Windows MXC SDK".to_string(),
        ))
    }

    #[cfg(windows)]
    pub fn close_workspace(&self, workspace_id: &str) -> usize {
        let ids: Vec<String> = self
            .state
            .lock()
            .expect("terminal table poisoned")
            .entries
            .iter()
            .filter(|(_, entry)| entry.workspace_id == workspace_id)
            .map(|(id, _)| id.clone())
            .collect();
        for id in &ids {
            let _ = self.close(workspace_id, id);
        }
        ids.len()
    }

    #[cfg(not(windows))]
    pub fn close_workspace(&self, _workspace_id: &str) -> usize {
        0
    }

    #[cfg(windows)]
    pub fn shutdown_all(&self) -> usize {
        let ids: Vec<String> = self
            .state
            .lock()
            .expect("terminal table poisoned")
            .entries
            .keys()
            .cloned()
            .collect();
        for id in &ids {
            let workspace_id = self
                .state
                .lock()
                .expect("terminal table poisoned")
                .entries
                .get(id)
                .map(|entry| entry.workspace_id.clone());
            if let Some(workspace_id) = workspace_id {
                let _ = self.close(&workspace_id, id);
            }
        }
        ids.len()
    }

    #[cfg(not(windows))]
    pub fn shutdown_all(&self) -> usize {
        0
    }

    #[cfg(windows)]
    fn lookup(
        &self,
        workspace_id: &str,
        terminal_id: &str,
    ) -> Result<Arc<TerminalEntry>, TerminalError> {
        self.state
            .lock()
            .expect("terminal table poisoned")
            .entries
            .get(terminal_id)
            .filter(|entry| entry.workspace_id == workspace_id)
            .cloned()
            .ok_or(TerminalError::NotFound)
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
struct SandboxCleanup {
    sandbox_id: String,
    started: bool,
}

#[cfg(windows)]
impl Drop for SandboxCleanup {
    fn drop(&mut self) {
        if self.started {
            let _ = crate::mxc_sdk::stop_isolation_session(&self.sandbox_id);
        }
        let _ = crate::mxc_sdk::deprovision_isolation_session(&self.sandbox_id);
    }
}

impl Drop for TerminalManager {
    fn drop(&mut self) {
        let _ = self.shutdown_all();
    }
}

fn map_sdk_error(error: MxcSdkError) -> TerminalError {
    if matches!(
        error.code,
        crate::mxc_sdk::SDK_UNAVAILABLE_CODE | crate::mxc_sdk::SDK_UNSUPPORTED_CODE
    ) {
        TerminalError::Unsupported(error.message)
    } else {
        TerminalError::Io(error.message)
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
            .read("ws", "missing", 1024, 50)
            .expect_err("missing terminal must not read");
        #[cfg(windows)]
        assert_eq!(error.code(), "TERMINAL_NOT_FOUND");
        #[cfg(not(windows))]
        assert_eq!(error.code(), "UNSUPPORTED");
    }

    #[test]
    fn workspace_lifecycle_counts_only_own_terminals() {
        let manager = TerminalManager::new();
        assert_eq!(manager.active_count("ws-a"), 0);
        assert_eq!(manager.close_workspace("ws-a"), 0);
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
}
