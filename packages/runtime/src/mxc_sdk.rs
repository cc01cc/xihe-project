//! D-1985: in-process `mxc-sdk` execution and PTY adapter.
//!
//! The Runtime no longer has to spawn `wxc-exec.exe` for MXC jobs. The existing
//! policy builder still owns the exact-JSON policy; this module only transports
//! that document into `mxc_sdk::v1::dev` and maps the SDK result back into the
//! Runtime's stable job vocabulary.
//!
//! `isolation_session` is an explicit Cargo feature. When it is absent this
//! module reports `MXC_SDK_UNAVAILABLE` (never a silent exe fallback).

#[cfg(windows)]
use std::io::{Read, Write};
use std::path::Path;
#[cfg(windows)]
use std::sync::{Arc, Mutex};

use crate::job_engine::{MxcContainment, MxcSdkPlan};

pub const MXC_SDK_VERSION: &str = "1.1.0";
/// IsolationSession lifecycle is published at `0.9.0-alpha`; one-shot
/// ProcessContainer requests use `1.0.0`. Keeping them as separate constants
/// prevents a ProcessContainer policy upgrade from silently changing the
/// IsolationSession contract.
pub const MXC_SDK_CREATE_CONTRACT_VERSION: &str = "1.0.0";
pub const MXC_SDK_ISOLATION_SESSION_CONTRACT_VERSION: &str = "0.9.0-alpha";
pub const MXC_PARENT_READONLY_CHILD_READWRITE_PRIORITY: &str = "child-write-wins";

pub const SDK_UNAVAILABLE_CODE: &str = "MXC_SDK_UNAVAILABLE";
pub const SDK_UNSUPPORTED_CODE: &str = "UNSUPPORTED";
pub const SDK_TRANSIENT_CODE: &str = "MXC_SDK_TRANSIENT";
pub const SDK_INVALID_CODE: &str = "MXC_SDK_INVALID";
pub const SDK_ALREADY_GONE_CODE: &str = "MXC_SDK_ALREADY_GONE";

/// The policy builder intentionally still emits the legacy exe contract so the
/// explicit debug/probe path keeps working. The in-process SDK consumes the
/// published create-and-run contract.
pub fn policy_for_sdk(policy_json: &str) -> Result<String, MxcSdkError> {
    let mut value: serde_json::Value = serde_json::from_str(policy_json)
        .map_err(|error| MxcSdkError::invalid(format!("parse MXC policy: {error}")))?;
    value["version"] = serde_json::Value::String(MXC_SDK_CREATE_CONTRACT_VERSION.to_string());
    serde_json::to_string(&value)
        .map_err(|error| MxcSdkError::invalid(format!("serialize MXC SDK policy: {error}")))
}

/// D-1985 probe surface: what the compiled Runtime can actually execute.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SdkCapability {
    pub sdk: bool,
    pub isolation_session: bool,
    pub process_container_pty: bool,
}

pub fn capability() -> SdkCapability {
    SdkCapability {
        sdk: true,
        #[cfg(all(windows, feature = "mxc-sdk-isolation-session"))]
        isolation_session: true,
        #[cfg(not(all(windows, feature = "mxc-sdk-isolation-session")))]
        isolation_session: false,
        process_container_pty: false,
    }
}

pub fn probe_backend(containment: MxcContainment) -> Result<(), MxcSdkError> {
    match resolve_containment(&MxcSdkPlan { containment })? {
        ContainmentSelection::ProcessContainer => {
            #[cfg(windows)]
            {
                let backends = mxc_sdk::v1::available_backends();
                if backends
                    .iter()
                    .any(|backend| backend.backend == "processcontainer")
                {
                    Ok(())
                } else {
                    Err(MxcSdkError::transient(
                        "MXC ProcessContainer backend is unavailable",
                    ))
                }
            }
            #[cfg(not(windows))]
            {
                Err(MxcSdkError::unsupported("MXC requires Windows"))
            }
        }
        ContainmentSelection::IsolationSession => {
            #[cfg(windows)]
            {
                let backends = mxc_sdk::v1::available_backends();
                if backends
                    .iter()
                    .any(|backend| backend.backend == "isolation_session")
                {
                    Ok(())
                } else {
                    Err(MxcSdkError::transient(
                        "MXC IsolationSession backend is unavailable",
                    ))
                }
            }
            #[cfg(not(windows))]
            {
                Err(MxcSdkError::unsupported("MXC requires Windows"))
            }
        }
    }
}

/// Build the terminal policy consumed by the SDK.
///
/// IsolationSession rejects every filesystem field; keeping that invariant in
/// the SDK layer prevents a terminal call from silently becoming an MXC policy
/// with a file grant.
pub fn build_isolation_session_pty_policy(
    command_line: &str,
    cwd: &std::path::Path,
    timeout_ms: u64,
) -> Result<String, MxcSdkError> {
    let policy = serde_json::json!({
        "version": MXC_SDK_ISOLATION_SESSION_CONTRACT_VERSION,
        "containment": "isolation_session",
        "process": {
            "commandLine": command_line,
            "cwd": cwd.to_string_lossy(),
            "timeout": timeout_ms.max(1),
        },
        "network": {
            "egress": { "default": "allow" },
            "ingress": { "default": "allow", "hostLoopback": "allow" }
        }
    });
    serde_json::to_string(&policy)
        .map_err(|error| MxcSdkError::invalid(format!("serialize PTY policy: {error}")))
}

/// Provision a state-aware IsolationSession sandbox.
///
/// The returned `sandboxId` is opaque and must be retained until
/// [`deprovision_isolation_session`]. The provision response also carries the
/// OS-assigned agent user, its SID, and `ephemeralWorkspacePath`. XH records
/// those as facts; the agent user is never mapped to an XH member.
#[cfg(all(windows, feature = "mxc-sdk-isolation-session"))]
pub fn provision_isolation_session() -> Result<IsolationSessionProvision, MxcSdkError> {
    use mxc_sdk::v1::{ProvisionMetadata, ProvisionRequest};

    let request = ProvisionRequest::isolation_session(None);
    let provisioned = mxc_sdk::v1::container::provision_container(request, Default::default())
        .map_err(map_sdk_error)?;
    let metadata = match provisioned.metadata {
        Some(ProvisionMetadata::IsolationSessionProvision(metadata)) => metadata,
        _ => {
            return Err(MxcSdkError::transient(
                "IsolationSession provision returned no metadata",
            ));
        }
    };
    Ok(IsolationSessionProvision {
        sandbox_id: provisioned.container_id.as_str().to_string(),
        agent_user_name: metadata.agent_user_name,
        agent_user_sid: metadata.agent_user_sid,
        ephemeral_workspace_path: metadata.ephemeral_workspace_path,
        warnings: provisioned.warnings,
    })
}

#[cfg(not(all(windows, feature = "mxc-sdk-isolation-session")))]
pub fn provision_isolation_session() -> Result<IsolationSessionProvision, MxcSdkError> {
    Err(MxcSdkError::unavailable(
        "isolation_session requires the mxc-sdk-isolation-session Cargo feature",
    ))
}

#[cfg(all(windows, feature = "mxc-sdk-isolation-session"))]
pub fn start_isolation_session(sandbox_id: &str) -> Result<(), MxcSdkError> {
    let id = mxc_sdk::v1::ContainerId::parse(sandbox_id)
        .map_err(|error| MxcSdkError::invalid(format!("invalid sandbox id: {error}")))?;
    mxc_sdk::v1::container::start_container(&id, Default::default())
        .map(|_| ())
        .map_err(map_sdk_error)
}

#[cfg(not(all(windows, feature = "mxc-sdk-isolation-session")))]
pub fn start_isolation_session(_sandbox_id: &str) -> Result<(), MxcSdkError> {
    Err(MxcSdkError::unavailable(
        "isolation_session requires the mxc-sdk-isolation-session Cargo feature",
    ))
}

#[cfg(all(windows, feature = "mxc-sdk-isolation-session"))]
pub fn stop_isolation_session(sandbox_id: &str) -> Result<(), MxcSdkError> {
    let id = mxc_sdk::v1::ContainerId::parse(sandbox_id)
        .map_err(|error| MxcSdkError::invalid(format!("invalid sandbox id: {error}")))?;
    mxc_sdk::v1::container::stop_container(&id, Default::default())
        .map(|_| ())
        .map_err(map_sdk_error)
}

#[cfg(not(all(windows, feature = "mxc-sdk-isolation-session")))]
pub fn stop_isolation_session(_sandbox_id: &str) -> Result<(), MxcSdkError> {
    Err(MxcSdkError::unavailable(
        "isolation_session requires the mxc-sdk-isolation-session Cargo feature",
    ))
}

#[cfg(all(windows, feature = "mxc-sdk-isolation-session"))]
pub fn deprovision_isolation_session(sandbox_id: &str) -> Result<(), MxcSdkError> {
    let id = mxc_sdk::v1::ContainerId::parse(sandbox_id)
        .map_err(|error| MxcSdkError::invalid(format!("invalid sandbox id: {error}")))?;
    mxc_sdk::v1::container::deprovision_container(&id, Default::default())
        .map(|_| ())
        .map_err(map_sdk_error)
}

#[cfg(not(all(windows, feature = "mxc-sdk-isolation-session")))]
pub fn deprovision_isolation_session(_sandbox_id: &str) -> Result<(), MxcSdkError> {
    Err(MxcSdkError::unavailable(
        "isolation_session requires the mxc-sdk-isolation-session Cargo feature",
    ))
}

/// Provision result for one IsolationSession sandbox.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct IsolationSessionProvision {
    pub sandbox_id: String,
    pub agent_user_name: String,
    pub agent_user_sid: String,
    pub ephemeral_workspace_path: String,
    pub warnings: Vec<String>,
}

/// One workload executed inside an already started IsolationSession sandbox.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct IsolationSessionExecution {
    pub command_line: String,
    pub cwd: Option<String>,
    pub timeout_ms: Option<u32>,
}

#[cfg(windows)]
fn execution_request(execution: &IsolationSessionExecution) -> mxc_sdk::v1::ExecutionRequest {
    let mut request = mxc_sdk::v1::ExecutionRequest::new(execution.command_line.clone());
    request.working_directory = execution.cwd.clone();
    request.timeout_ms = execution.timeout_ms;
    request
}

fn ensure_reader_thread(
    result: std::io::Result<std::thread::JoinHandle<()>>,
) -> Result<std::thread::JoinHandle<()>, MxcSdkError> {
    result.map_err(|error| MxcSdkError::transient(format!("PTY reader thread: {error}")))
}

/// Outcome of one in-process MXC execution.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MxcSdkOutput {
    pub exit_code: Option<i32>,
    pub timed_out: bool,
    pub stdout: Vec<u8>,
    pub stderr: Vec<u8>,
    pub warnings: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MxcSdkError {
    pub code: &'static str,
    pub message: String,
}

/// A live in-process MXC process. Callers keep this handle so cancel and
/// timeout can terminate the real process instead of merely abandoning the
/// wait result.
#[cfg(windows)]
pub struct MxcJobProcess {
    process: Arc<Mutex<mxc_sdk::v1::MxcProcess>>,
}

#[cfg(windows)]
impl MxcJobProcess {
    pub fn spawn(policy_json: &str) -> Result<(Self, MxcJobStreams), MxcSdkError> {
        let mut process =
            mxc_sdk::v1::dev::spawn_json(policy_json, Default::default()).map_err(map_sdk_error)?;
        let stdout = process.take_stdout();
        let stderr = process.take_stderr();
        let stdin = process.take_stdin();
        Ok((
            Self {
                process: Arc::new(Mutex::new(process)),
            },
            MxcJobStreams {
                stdout,
                stderr,
                stdin,
            },
        ))
    }

    pub fn wait(&self) -> Result<MxcSdkOutput, MxcSdkError> {
        use mxc_sdk::v1::WaitResult;

        let mut process = self
            .process
            .lock()
            .map_err(|_| MxcSdkError::transient("MXC process lock poisoned"))?;
        let outcome = process
            .wait()
            .map_err(|error| MxcSdkError::transient(format!("MXC wait: {error}")))?;
        let warnings = process.warnings();
        let (exit_code, timed_out) = match outcome {
            WaitResult::Exited(code) => (Some(code), false),
            WaitResult::TimedOut => (None, true),
        };
        Ok(MxcSdkOutput {
            exit_code,
            timed_out,
            stdout: Vec::new(),
            stderr: Vec::new(),
            warnings,
        })
    }

    pub fn kill(&self) -> Result<(), MxcSdkError> {
        let mut process = self
            .process
            .lock()
            .map_err(|_| MxcSdkError::transient("MXC process lock poisoned"))?;
        process
            .kill()
            .map_err(|error| MxcSdkError::transient(format!("MXC kill: {error}")))
    }

    pub fn kill_for_timeout(&self) -> Result<(), MxcSdkError> {
        let mut process = self
            .process
            .lock()
            .map_err(|_| MxcSdkError::transient("MXC process lock poisoned"))?;
        process
            .kill_for_timeout()
            .map_err(|error| MxcSdkError::transient(format!("MXC timeout kill: {error}")))
    }

    pub fn id(&self) -> Result<u32, MxcSdkError> {
        self.process
            .lock()
            .map(|process| process.id())
            .map_err(|_| MxcSdkError::transient("MXC process lock poisoned"))
    }

    pub fn try_wait(&self) -> Result<Option<i32>, MxcSdkError> {
        self.process
            .lock()
            .map_err(|_| MxcSdkError::transient("MXC process lock poisoned"))?
            .try_wait()
            .map_err(|error| MxcSdkError::transient(format!("MXC try_wait: {error}")))
    }

    /// Bounded wait that never holds the process mutex across a sleep, so the
    /// timeout path can still call `kill_for_timeout` on the same handle.
    pub fn wait_bounded(&self, timeout_ms: u64) -> Result<MxcSdkOutput, MxcSdkError> {
        let deadline = (timeout_ms > 0)
            .then(|| std::time::Instant::now() + std::time::Duration::from_millis(timeout_ms));
        loop {
            let exited = {
                let mut process = self
                    .process
                    .lock()
                    .map_err(|_| MxcSdkError::transient("MXC process lock poisoned"))?;
                process
                    .try_wait()
                    .map_err(|error| MxcSdkError::transient(format!("MXC try_wait: {error}")))?
            };
            if let Some(code) = exited {
                let process = self
                    .process
                    .lock()
                    .map_err(|_| MxcSdkError::transient("MXC process lock poisoned"))?;
                return Ok(MxcSdkOutput {
                    exit_code: Some(code),
                    timed_out: false,
                    stdout: Vec::new(),
                    stderr: Vec::new(),
                    warnings: process.warnings(),
                });
            }
            if deadline.is_some_and(|deadline| std::time::Instant::now() >= deadline) {
                self.kill_for_timeout()?;
                let warnings = self
                    .process
                    .lock()
                    .map(|process| process.warnings())
                    .unwrap_or_default();
                return Ok(MxcSdkOutput {
                    exit_code: None,
                    timed_out: true,
                    stdout: Vec::new(),
                    stderr: Vec::new(),
                    warnings,
                });
            }
            std::thread::sleep(std::time::Duration::from_millis(10));
        }
    }
}

/// Streams taken from a live process before it is placed in the job registry.
#[cfg(windows)]
pub struct MxcJobStreams {
    pub stdout: Option<Box<dyn Read + Send>>,
    pub stderr: Option<Box<dyn Read + Send>>,
    pub stdin: Option<Box<dyn Write + Send>>,
}

impl MxcSdkError {
    fn transient(message: impl Into<String>) -> Self {
        Self {
            code: SDK_TRANSIENT_CODE,
            message: message.into(),
        }
    }

    fn unsupported(message: impl Into<String>) -> Self {
        Self {
            code: SDK_UNSUPPORTED_CODE,
            message: message.into(),
        }
    }

    fn invalid(message: impl Into<String>) -> Self {
        Self {
            code: SDK_INVALID_CODE,
            message: message.into(),
        }
    }

    fn already_gone(message: impl Into<String>) -> Self {
        Self {
            code: SDK_ALREADY_GONE_CODE,
            message: message.into(),
        }
    }

    #[cfg_attr(all(windows, feature = "mxc-sdk-isolation-session"), allow(dead_code))]
    fn unavailable(message: impl Into<String>) -> Self {
        Self {
            code: SDK_UNAVAILABLE_CODE,
            message: message.into(),
        }
    }

    pub fn is_teardown_complete(&self) -> bool {
        self.code == SDK_ALREADY_GONE_CODE
    }
}

impl std::fmt::Display for MxcSdkError {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(formatter, "{}: {}", self.code, self.message)
    }
}

impl std::error::Error for MxcSdkError {}

/// Resolve the containment requested by the job adapter. The SDK presence is a
/// build feature, so this is a compile-time fact rather than a probe heuristic.
pub fn resolve_containment(plan: &MxcSdkPlan) -> Result<ContainmentSelection, MxcSdkError> {
    match plan.containment {
        MxcContainment::ProcessContainer => Ok(ContainmentSelection::ProcessContainer),
        MxcContainment::IsolationSession => {
            #[cfg(all(windows, feature = "mxc-sdk-isolation-session"))]
            {
                Ok(ContainmentSelection::IsolationSession)
            }
            #[cfg(not(all(windows, feature = "mxc-sdk-isolation-session")))]
            {
                Err(MxcSdkError::unavailable(
                    "isolation_session requires the mxc-sdk-isolation-session Cargo feature",
                ))
            }
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ContainmentSelection {
    ProcessContainer,
    IsolationSession,
}

/// A running process exposed through the SDK PTY surface.
pub struct MxcTerminal {
    #[cfg(windows)]
    pub(crate) inner: Arc<Mutex<mxc_sdk::v1::MxcPtyProcess>>,
    #[cfg(windows)]
    writer: Arc<Mutex<Box<dyn Write + Send>>>,
    #[cfg(windows)]
    output: Arc<(Mutex<TerminalOutputState>, std::sync::Condvar)>,
    #[cfg(windows)]
    size: Arc<Mutex<mxc_sdk::v1::MxcPtySize>>,
}

#[cfg(windows)]
#[derive(Default)]
struct TerminalOutputState {
    bytes: Vec<u8>,
    eof: bool,
    error: Option<String>,
    dropped_bytes: u64,
}

/// Bounded pending PTY output. Older bytes are dropped (and reported) rather
/// than letting an unread terminal grow without limit.
pub const TERMINAL_PENDING_CAP_BYTES: usize = 1024 * 1024;

#[cfg(windows)]
const PTY_KILL_REAP_TIMEOUT_MS: u64 = 5_000;

#[cfg(windows)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum PtyExitState {
    Running,
    Exited(i32),
    TimedOut,
}

#[cfg(windows)]
fn pty_exit_state(process: &mxc_sdk::v1::MxcPtyProcess) -> Result<PtyExitState, MxcSdkError> {
    match process.try_wait() {
        Ok(Some(code)) => Ok(PtyExitState::Exited(code)),
        Ok(None) => Ok(PtyExitState::Running),
        Err(error) if error.kind() == std::io::ErrorKind::TimedOut => Ok(PtyExitState::TimedOut),
        Err(error) => Err(MxcSdkError::transient(format!("PTY try_wait: {error}"))),
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MxcTerminalOutput {
    pub data: Vec<u8>,
    pub eof: bool,
    pub dropped_bytes: u64,
    pub pending_bytes: usize,
}

impl MxcTerminal {
    #[cfg(windows)]
    pub fn spawn(
        sandbox_id: &str,
        execution: &IsolationSessionExecution,
        size: mxc_sdk::v1::MxcPtySize,
    ) -> Result<Self, MxcSdkError> {
        let id = mxc_sdk::v1::ContainerId::parse(sandbox_id)
            .map_err(|error| MxcSdkError::invalid(format!("invalid sandbox id: {error}")))?;
        let request = execution_request(execution);
        let options = mxc_sdk::v1::SpawnInContainerWithPtyOptions {
            telemetry: None,
            size,
        };
        let process = mxc_sdk::v1::container::spawn_in_container_with_pty(&id, request, options)
            .map_err(map_sdk_error)?;
        let mut reader = process
            .try_clone_reader()
            .map_err(|error| MxcSdkError::transient(format!("PTY reader: {error}")))?;
        let writer = process
            .take_writer()
            .map_err(|error| MxcSdkError::transient(format!("PTY writer: {error}")))?;
        let output = Arc::new((
            Mutex::new(TerminalOutputState::default()),
            std::sync::Condvar::new(),
        ));
        let reader_output = Arc::clone(&output);
        let reader_thread = std::thread::Builder::new()
            .name("xihe-mxc-pty-read".to_string())
            .spawn(move || {
                let mut buffer = [0u8; 4096];
                loop {
                    match reader.read(&mut buffer) {
                        Ok(0) => {
                            let (state, wake) = &*reader_output;
                            if let Ok(mut state) = state.lock() {
                                state.eof = true;
                            }
                            wake.notify_all();
                            break;
                        }
                        Ok(read) => {
                            let (state, wake) = &*reader_output;
                            if let Ok(mut state) = state.lock() {
                                state.bytes.extend_from_slice(&buffer[..read]);
                                if state.bytes.len() > TERMINAL_PENDING_CAP_BYTES {
                                    let overflow = state.bytes.len() - TERMINAL_PENDING_CAP_BYTES;
                                    state.bytes.drain(..overflow);
                                    state.dropped_bytes =
                                        state.dropped_bytes.saturating_add(overflow as u64);
                                }
                            }
                            wake.notify_all();
                        }
                        Err(error) => {
                            let (state, wake) = &*reader_output;
                            if let Ok(mut state) = state.lock() {
                                state.error = Some(format!("PTY read: {error}"));
                            }
                            wake.notify_all();
                            break;
                        }
                    }
                }
            });
        if let Err(error) = ensure_reader_thread(reader_thread) {
            let _ = process.kill();
            return Err(error);
        }
        Ok(Self {
            inner: Arc::new(Mutex::new(process)),
            writer: Arc::new(Mutex::new(writer)),
            output,
            size: Arc::new(Mutex::new(size)),
        })
    }

    #[cfg(not(windows))]
    pub fn spawn(
        _sandbox_id: &str,
        _execution: &IsolationSessionExecution,
        _size: (),
    ) -> Result<Self, MxcSdkError> {
        Err(MxcSdkError::unavailable("MXC PTY requires Windows"))
    }

    #[cfg(windows)]
    pub fn write_stdin(&self, bytes: &[u8]) -> Result<(), MxcSdkError> {
        let mut writer = self
            .writer
            .lock()
            .map_err(|_| MxcSdkError::transient("PTY writer lock poisoned"))?;
        writer
            .write_all(bytes)
            .and_then(|()| writer.flush())
            .map_err(|error| MxcSdkError::transient(format!("PTY write: {error}")))
    }

    #[cfg(windows)]
    pub fn read_output(
        &self,
        limit: usize,
        wait_ms: u64,
    ) -> Result<MxcTerminalOutput, MxcSdkError> {
        let limit = limit.max(1);
        let deadline = std::time::Instant::now() + std::time::Duration::from_millis(wait_ms.max(1));
        let (state, wake) = &*self.output;
        let mut state = state
            .lock()
            .map_err(|_| MxcSdkError::transient("PTY output lock poisoned"))?;
        while state.bytes.is_empty() && !state.eof && state.error.is_none() {
            let remaining = deadline.saturating_duration_since(std::time::Instant::now());
            if remaining.is_zero() {
                break;
            }
            let (next, timeout) = wake
                .wait_timeout(state, remaining)
                .map_err(|_| MxcSdkError::transient("PTY output lock poisoned"))?;
            state = next;
            if timeout.timed_out() {
                break;
            }
        }
        if let Some(error) = state.error.take() {
            return Err(MxcSdkError::transient(error));
        }
        let take = state.bytes.len().min(limit);
        let result = MxcTerminalOutput {
            data: state.bytes.drain(..take).collect(),
            eof: state.eof,
            dropped_bytes: state.dropped_bytes,
            pending_bytes: state.bytes.len(),
        };
        Ok(result)
    }

    #[cfg(windows)]
    pub fn resize(&self, size: mxc_sdk::v1::MxcPtySize) -> Result<(), MxcSdkError> {
        let process = self
            .inner
            .lock()
            .map_err(|_| MxcSdkError::transient("PTY process lock poisoned"))?;
        process
            .resize(size)
            .map_err(|error| MxcSdkError::transient(format!("PTY resize: {error}")))?;
        *self
            .size
            .lock()
            .map_err(|_| MxcSdkError::transient("PTY size lock poisoned"))? = size;
        Ok(())
    }

    #[cfg(windows)]
    pub fn kill(&self) -> Result<(), MxcSdkError> {
        let process = self
            .inner
            .lock()
            .map_err(|_| MxcSdkError::transient("PTY process lock poisoned"))?;
        process
            .kill()
            .map_err(|error| MxcSdkError::transient(format!("PTY kill: {error}")))
    }

    #[cfg(windows)]
    pub fn kill_for_timeout(&self) -> Result<(), MxcSdkError> {
        let process = self
            .inner
            .lock()
            .map_err(|_| MxcSdkError::transient("PTY process lock poisoned"))?;
        process
            .kill_for_timeout()
            .map_err(|error| MxcSdkError::transient(format!("PTY timeout kill: {error}")))
    }

    #[cfg(windows)]
    pub fn try_wait(&self) -> Result<Option<i32>, MxcSdkError> {
        let process = self
            .inner
            .lock()
            .map_err(|_| MxcSdkError::transient("PTY process lock poisoned"))?;
        process
            .try_wait()
            .map_err(|error| MxcSdkError::transient(format!("PTY try_wait: {error}")))
    }

    /// True once the SDK waiter has reached a terminal state. A timed-out PTY
    /// reports `true` after `kill_for_timeout()` reclaims its session.
    #[cfg(windows)]
    pub fn is_reaped(&self) -> Result<bool, MxcSdkError> {
        let process = self
            .inner
            .lock()
            .map_err(|_| MxcSdkError::transient("PTY process lock poisoned"))?;
        Ok(matches!(
            pty_exit_state(&process)?,
            PtyExitState::Exited(_) | PtyExitState::TimedOut
        ))
    }

    #[cfg(windows)]
    pub fn current_size(&self) -> Result<mxc_sdk::v1::MxcPtySize, MxcSdkError> {
        self.size
            .lock()
            .map(|size| *size)
            .map_err(|_| MxcSdkError::transient("PTY size lock poisoned"))
    }

    #[cfg(windows)]
    pub fn current_output_state(&self) -> Result<(bool, u64), MxcSdkError> {
        let (state, _) = &*self.output;
        state
            .lock()
            .map(|state| (state.eof, state.dropped_bytes))
            .map_err(|_| MxcSdkError::transient("PTY output lock poisoned"))
    }

    /// Bounded terminal wait: poll the live process instead of parking a
    /// dedicated thread on the SDK's synchronous `wait()`.
    #[cfg(windows)]
    pub fn wait_bounded(&self, timeout_ms: u64) -> Result<MxcSdkOutput, MxcSdkError> {
        let deadline = (timeout_ms > 0)
            .then(|| std::time::Instant::now() + std::time::Duration::from_millis(timeout_ms));
        loop {
            let state = {
                let process = self
                    .inner
                    .lock()
                    .map_err(|_| MxcSdkError::transient("PTY process lock poisoned"))?;
                pty_exit_state(&process)?
            };
            match state {
                PtyExitState::Exited(code) => return self.exited_output(code),
                PtyExitState::TimedOut => return self.kill_and_confirm_reaped(),
                PtyExitState::Running => {}
            }
            if deadline.is_some_and(|deadline| std::time::Instant::now() >= deadline) {
                return self.kill_and_confirm_reaped();
            }
            std::thread::sleep(std::time::Duration::from_millis(10));
        }
    }

    #[cfg(windows)]
    fn exited_output(&self, code: i32) -> Result<MxcSdkOutput, MxcSdkError> {
        let process = self
            .inner
            .lock()
            .map_err(|_| MxcSdkError::transient("PTY process lock poisoned"))?;
        Ok(MxcSdkOutput {
            exit_code: Some(code),
            timed_out: false,
            stdout: Vec::new(),
            stderr: Vec::new(),
            warnings: process.warnings(),
        })
    }

    #[cfg(windows)]
    fn kill_and_confirm_reaped(&self) -> Result<MxcSdkOutput, MxcSdkError> {
        self.kill_for_timeout()?;
        let reap_deadline =
            std::time::Instant::now() + std::time::Duration::from_millis(PTY_KILL_REAP_TIMEOUT_MS);
        loop {
            let state = {
                let process = self
                    .inner
                    .lock()
                    .map_err(|_| MxcSdkError::transient("PTY process lock poisoned"))?;
                pty_exit_state(&process)?
            };
            match state {
                PtyExitState::Exited(_) | PtyExitState::TimedOut => break,
                PtyExitState::Running => {
                    if std::time::Instant::now() >= reap_deadline {
                        return Err(MxcSdkError::transient(
                            "PTY timeout kill did not reap the process tree in time",
                        ));
                    }
                    std::thread::sleep(std::time::Duration::from_millis(10));
                }
            }
        }
        let process = self
            .inner
            .lock()
            .map_err(|_| MxcSdkError::transient("PTY process lock poisoned"))?;
        Ok(MxcSdkOutput {
            exit_code: None,
            timed_out: true,
            stdout: Vec::new(),
            stderr: Vec::new(),
            warnings: process.warnings(),
        })
    }
}

#[cfg(windows)]
pub fn spawn_pty_terminal(
    sandbox_id: &str,
    execution: &IsolationSessionExecution,
    size: mxc_sdk::v1::MxcPtySize,
) -> Result<MxcTerminal, MxcSdkError> {
    MxcTerminal::spawn(sandbox_id, execution, size)
}

/// Wait for a PTY with a bounded 10 ms poll. The SDK has no cancellable waiter,
/// so this avoids parking a caller on a synchronous `wait()`.
#[cfg(windows)]
pub fn wait_pty(terminal: &MxcTerminal, timeout_ms: u64) -> Result<MxcSdkOutput, MxcSdkError> {
    terminal.wait_bounded(timeout_ms)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sdk_is_a_compile_time_dependency() {
        let capability = capability();
        assert!(capability.sdk, "mxc-sdk must be a direct dependency");
        #[cfg(feature = "mxc-sdk-isolation-session")]
        assert!(
            capability.isolation_session,
            "the opt-in feature must expose IsolationSession"
        );
        #[cfg(not(feature = "mxc-sdk-isolation-session"))]
        assert!(
            !capability.isolation_session,
            "absent feature must not claim IsolationSession"
        );
        assert!(
            !capability.process_container_pty,
            "ProcessContainer PTY is unsupported by the SDK"
        );
    }

    #[test]
    fn isolation_session_without_the_feature_is_explicit_unsupported() {
        #[cfg(not(feature = "mxc-sdk-isolation-session"))]
        {
            let error = resolve_containment(&MxcSdkPlan {
                containment: MxcContainment::IsolationSession,
            })
            .expect_err("missing feature must fail closed");
            assert_eq!(error.code, SDK_UNAVAILABLE_CODE);
            assert!(error.message.contains("isolation_session"));
        }
    }

    #[test]
    fn terminal_policy_never_carries_a_filesystem_grant() {
        let policy = build_isolation_session_pty_policy(
            "cmd.exe",
            std::path::Path::new("C:/Windows/System32"),
            10_000,
        )
        .expect("pty policy");
        let value: serde_json::Value = serde_json::from_str(&policy).expect("policy json");
        assert_eq!(value["containment"], "isolation_session");
        assert_eq!(value["version"], MXC_SDK_ISOLATION_SESSION_CONTRACT_VERSION);
        assert!(
            value.get("filesystem").is_none(),
            "IsolationSession rejects filesystem policy: {value}"
        );
        assert_eq!(value["network"]["egress"]["default"], "allow");
    }

    #[test]
    fn legacy_policy_is_upgraded_only_for_the_sdk() {
        let legacy = r#"{"version":"0.8.0-alpha","containment":"processcontainer"}"#;
        let upgraded = policy_for_sdk(legacy).expect("sdk policy");
        let value: serde_json::Value = serde_json::from_str(&upgraded).expect("json");
        assert_eq!(value["version"], MXC_SDK_CREATE_CONTRACT_VERSION);
        let original: serde_json::Value =
            serde_json::from_str(legacy).expect("legacy policy remains serializable");
        assert_eq!(original["version"], "0.8.0-alpha");
    }

    #[cfg(windows)]
    #[test]
    fn process_container_pty_is_rejected_by_the_sdk() {
        let policy = build_isolation_session_pty_policy(
            "cmd.exe",
            std::path::Path::new("C:/Windows/System32"),
            10_000,
        )
        .expect("pty policy");
        let error = mxc_sdk::v1::dev::spawn_with_pty_json(
            &policy.replace("isolation_session", "processcontainer"),
            Default::default(),
        )
        .expect_err("ProcessContainer has no PTY");
        assert_eq!(
            error.code,
            mxc_sdk::v1::ErrorCode::UnsupportedContainment,
            "{error}"
        );
    }

    #[cfg(windows)]
    #[test]
    fn process_container_probe_reports_sdk_capability() {
        if mxc_sdk::v1::available_backends()
            .iter()
            .any(|backend| backend.backend == "processcontainer")
        {
            probe_backend(MxcContainment::ProcessContainer).expect("SDK reports ProcessContainer");
        }
    }

    #[cfg(windows)]
    #[test]
    fn backend_unavailable_is_transient_not_unsupported() {
        let error = map_sdk_error(mxc_sdk::v1::Error::new(
            mxc_sdk::v1::ErrorCode::BackendUnavailable,
            "temporarily unavailable",
        ));
        assert_eq!(error.code, SDK_TRANSIENT_CODE);
        assert_ne!(error.code, SDK_UNSUPPORTED_CODE);
    }

    #[cfg(windows)]
    #[test]
    fn unsupported_phase_stays_unsupported() {
        let error = map_sdk_error(mxc_sdk::v1::Error::new(
            mxc_sdk::v1::ErrorCode::UnsupportedPhase,
            "phase unsupported",
        ));
        assert_eq!(error.code, SDK_UNSUPPORTED_CODE);
    }

    #[cfg(windows)]
    #[test]
    fn already_stopped_is_an_idempotent_teardown_success() {
        let error = map_sdk_error(mxc_sdk::v1::Error::new(
            mxc_sdk::v1::ErrorCode::AlreadyStopped,
            "already stopped",
        ));
        assert!(error.is_teardown_complete());
    }

    #[cfg(windows)]
    #[test]
    fn pty_reader_thread_spawn_failure_is_returned() {
        let error = ensure_reader_thread(Err(std::io::Error::other("thread limit")))
            .expect_err("reader thread failure must not be ignored");
        assert_eq!(error.code, SDK_TRANSIENT_CODE);
        assert!(error.message.contains("PTY reader thread"));
    }
}

#[cfg(windows)]
fn map_sdk_error(error: mxc_sdk::v1::Error) -> MxcSdkError {
    match error.code {
        mxc_sdk::v1::ErrorCode::UnsupportedContainment
        | mxc_sdk::v1::ErrorCode::UnsupportedPhase => MxcSdkError::unsupported(error.to_string()),
        mxc_sdk::v1::ErrorCode::BackendUnavailable
        | mxc_sdk::v1::ErrorCode::BackendError
        | mxc_sdk::v1::ErrorCode::AlreadyStarted => MxcSdkError::transient(error.to_string()),
        mxc_sdk::v1::ErrorCode::NotStarted
        | mxc_sdk::v1::ErrorCode::NotProvisioned
        | mxc_sdk::v1::ErrorCode::AlreadyStopped
        | mxc_sdk::v1::ErrorCode::StaleId => MxcSdkError::already_gone(error.to_string()),
        mxc_sdk::v1::ErrorCode::MalformedRequest
        | mxc_sdk::v1::ErrorCode::MalformedId
        | mxc_sdk::v1::ErrorCode::PolicyValidation => MxcSdkError::invalid(error.to_string()),
    }
}

/// Read the exact-JSON artifact back. Keeping this in one place ensures the
/// SDK receives the same bytes the adapter wrote.
pub fn read_policy_artifact(path: &Path) -> Result<String, MxcSdkError> {
    std::fs::read_to_string(path)
        .map_err(|error| MxcSdkError::transient(format!("read MXC policy: {error}")))
}
