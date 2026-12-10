use std::collections::BTreeMap;
use std::path::PathBuf;
use std::time::Duration;

use serde::{Deserialize, Serialize};

use crate::process_guard::FilesystemPolicy;

/// Per-stream stored-byte cap (decision #17: aligned with the container path).
pub const STREAM_CAP_BYTES: u64 = 1024 * 1024;
/// Default `read_output` limit (CP default: 64 KiB).
pub const READ_DEFAULT_LIMIT: usize = 65_536;
/// Maximum `read_output` limit (CP cap: 1 MiB).
pub const READ_MAX_LIMIT: usize = 1_048_576;
/// Terminal jobs keep their output for this long before the reaper removes it.
pub const OUTPUT_TTL: Duration = Duration::from_secs(15 * 60);
/// How long cancel waits for the job object to drain before reporting
/// `unconfirmed`.
pub const CANCEL_CONFIRM_TIMEOUT: Duration = Duration::from_secs(3);

/// Engine error surface. `code()` gives the PLAN-0390 error code that the HTTP
/// layer projects upward; `ENGINE_*` names never leave the Runtime.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum JobEngineError {
    /// Backend has no launcher for this execution mode (no downgrade).
    LaunchPending(String),
    /// Sandbox policy failure, process creation failure or platform mismatch.
    Unavailable(String),
    /// `cwd` / writable path outside the authorized grants (fail-closed).
    InvalidPath(String),
    /// Unknown job id (handle lost after a Runtime restart).
    NotFound,
    /// Output files were reclaimed or are unreadable.
    OutputMissing(String),
    /// Operation not supported on this platform.
    Unsupported(String),
    /// Host policy artifact missing/malformed, or the plan disagrees with it.
    /// Runtime-internal code `POLICY_DENIED`: it must not collapse into
    /// `RUNTIME_UNAVAILABLE`, otherwise a policy refusal reads as a broken backend.
    PolicyDenied(String),
}

impl JobEngineError {
    pub fn code(&self) -> &'static str {
        match self {
            Self::LaunchPending(_) => "PROCESS_BACKEND_LAUNCH_PENDING",
            Self::Unavailable(_) | Self::InvalidPath(_) | Self::OutputMissing(_) => {
                "RUNTIME_UNAVAILABLE"
            }
            Self::Unsupported(_) => "RUNTIME_UNAVAILABLE",
            Self::PolicyDenied(_) => "POLICY_DENIED",
            Self::NotFound => "JOB_NOT_FOUND",
        }
    }

    pub fn reason(&self) -> String {
        match self {
            Self::LaunchPending(reason)
            | Self::Unavailable(reason)
            | Self::InvalidPath(reason)
            | Self::OutputMissing(reason)
            | Self::Unsupported(reason)
            | Self::PolicyDenied(reason) => reason.clone(),
            Self::NotFound => "job handle not found".to_string(),
        }
    }
}

impl std::fmt::Display for JobEngineError {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(formatter, "{}: {}", self.code(), self.reason())
    }
}

impl std::error::Error for JobEngineError {}

/// Launch plan produced by a backend adapter (PLAN-0394/0395).
#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct LaunchPlan {
    pub backend_kind: String,
    #[serde(default)]
    pub backend_revision: String,
    pub program: String,
    #[serde(default)]
    pub args: Vec<String>,
    #[serde(default)]
    pub cwd: Option<PathBuf>,
    #[serde(default)]
    pub env: BTreeMap<String, String>,
    /// `0` means no deadline (matches the container job convention).
    #[serde(default)]
    pub timeout_ms: u64,
    #[serde(default)]
    pub shell: bool,
    #[serde(default)]
    pub grants: FilesystemPolicy,
    /// Sandbox policy artifact produced by the adapter; the engine only passes
    /// it to the program, it never parses it.
    #[serde(default)]
    pub policy_artifact: Option<PathBuf>,
    /// D-1985: `windows-mxc` executes in-process through `mxc-sdk`; the
    /// artifact is read by the SDK adapter rather than by `policy_artifact`.
    #[serde(default)]
    pub mxc_sdk: Option<MxcSdkPlan>,
}

/// Per-job MXC SDK selection. The policy remains the exact-JSON artifact built
/// by the existing `process_guard` policy builder.
#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct MxcSdkPlan {
    pub containment: MxcContainment,
}

#[derive(Debug, Clone, Copy, Default, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum MxcContainment {
    #[default]
    ProcessContainer,
    IsolationSession,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct JobHandle {
    pub opaque_handle_id: String,
    pub backend_kind: String,
    pub backend_revision: String,
    pub runtime_boot_id: String,
    pub job_id: String,
    pub started_at: String,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum JobStatus {
    Pending,
    Running,
    Succeeded,
    Failed,
    TimedOut,
    Cancelled,
    Unknown,
}

impl JobStatus {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Pending => "pending",
            Self::Running => "running",
            Self::Succeeded => "succeeded",
            Self::Failed => "failed",
            Self::TimedOut => "timed_out",
            Self::Cancelled => "cancelled",
            Self::Unknown => "unknown",
        }
    }

    pub fn is_terminal(self) -> bool {
        matches!(
            self,
            Self::Succeeded | Self::Failed | Self::TimedOut | Self::Cancelled
        )
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct JobSnapshot {
    pub status: JobStatus,
    pub exit_code: Option<i32>,
    pub started_at: Option<String>,
    pub finished_at: Option<String>,
    pub stdout_bytes: u64,
    pub stderr_bytes: u64,
    pub truncated: bool,
    pub cleanup_status: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct OutputChunk {
    pub stream: String,
    pub offset: usize,
    pub next_offset: usize,
    pub size_bytes: usize,
    pub truncated: bool,
    pub data: String,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum CancelOutcome {
    Cancelled,
    NotFound,
    Unconfirmed,
    AlreadyTerminal,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct CancelResult {
    pub outcome: CancelOutcome,
    pub status: JobStatus,
    pub changed: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum CleanupOutcome {
    Completed,
    Failed,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct CleanupResult {
    pub outcome: CleanupOutcome,
    pub reason: Option<String>,
    pub processes: u32,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum OutputStream {
    Stdout,
    Stderr,
}

impl OutputStream {
    pub fn parse(value: &str) -> Result<Self, JobEngineError> {
        match value {
            "stdout" => Ok(Self::Stdout),
            "stderr" => Ok(Self::Stderr),
            other => Err(JobEngineError::InvalidPath(format!(
                "unsupported output stream {other:?}"
            ))),
        }
    }

    pub(super) fn as_str(self) -> &'static str {
        match self {
            Self::Stdout => "stdout",
            Self::Stderr => "stderr",
        }
    }
}
