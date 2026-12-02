//! PLAN-0379 v1 process backend contract and Windows capability probing.
//!
//! The probe is deliberately separate from process launch. Every launch repeats
//! the probe so a stale CP preflight cannot bypass Runtime's fail-closed gate.

use std::collections::BTreeMap;
use std::path::{Path, PathBuf};
#[cfg(windows)]
use std::process::Stdio;
#[cfg(windows)]
use std::sync::Arc;
use std::time::Duration;

use serde::{Deserialize, Serialize};

use crate::error::{Result, RuntimeError};

pub const CONTRACT_VERSION: &str = "v1";

/// task-820: the `--probe` invocation is the first thing a fresh install runs
/// and it is expensive while the image is still cold (Defender first scan,
/// OneDrive hydration, four workspace creates racing). Measured on this host:
/// cold 4-way p95 1.05 s / max 1.12 s over 10 rounds
/// (`internal/A03-xihe/evidence/2026-11-22-probe-budget`). The old 3 s budget
/// left under 3x headroom and produced real `probe timed out` responses during
/// first-run installs (task-795), so the default is 10 s and operators can
/// tighten it per host with `XIHE_MXC_PROBE_TIMEOUT_MS`.
#[cfg(windows)]
const DEFAULT_MXC_PROBE_TIMEOUT: Duration = Duration::from_secs(10);
#[cfg(windows)]
const MIN_MXC_PROBE_TIMEOUT: Duration = Duration::from_secs(1);
#[cfg(windows)]
const MAX_MXC_PROBE_TIMEOUT: Duration = Duration::from_secs(60);
#[cfg(windows)]
const MXC_PROBE_TIMEOUT_ENV: &str = "XIHE_MXC_PROBE_TIMEOUT_MS";

/// Parse the operator override. Missing/invalid values fall back to the
/// default; valid values are clamped so a typo cannot disable the probe gate.
#[cfg(windows)]
fn resolve_mxc_probe_timeout(raw: Option<&str>) -> Duration {
    raw.and_then(|value| value.trim().parse::<u64>().ok())
        .map(Duration::from_millis)
        .unwrap_or(DEFAULT_MXC_PROBE_TIMEOUT)
        .clamp(MIN_MXC_PROBE_TIMEOUT, MAX_MXC_PROBE_TIMEOUT)
}

/// `CREATE_NO_WINDOW` (`0x0800_0000`): create the child without a console
/// window. Every process this module spawns is captured through pipes and never
/// needs a console; without the flag each one flashes a terminal and steals
/// focus on Windows (task-839, the same flag `job_engine` task-828 and
/// `plugin::runner` already use).
#[cfg(windows)]
const CREATE_NO_WINDOW: u32 = 0x0800_0000;

/// Apply the window-less creation flag to a Windows command.
///
/// Centralised so the four Windows spawn sites (`execute_host`,
/// `execute_mxc`, the `taskkill` in `terminate_process_tree`, and
/// `run_mxc_probe_command`) cannot drift; the tripwire test in this module
/// counts the call sites.
#[cfg(windows)]
fn hide_console_window(command: &mut tokio::process::Command) -> &mut tokio::process::Command {
    command.creation_flags(CREATE_NO_WINDOW)
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct PlatformDiagnostics {
    pub runtime_os: String,
    pub runtime_arch: String,
    pub execution_os: String,
    pub execution_arch: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct BackendDiagnostics {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub platform: Option<PlatformDiagnostics>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub engine_version: Option<String>,
    #[serde(flatten)]
    pub extra: BTreeMap<String, serde_json::Value>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct BackendCapabilitySnapshot {
    pub contract_version: String,
    pub backend_kind: String,
    pub backend_revision: String,
    pub maturity: String,
    pub execution_mode: String,
    pub available: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub reason: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub diagnostics: Option<BackendDiagnostics>,
}

impl BackendCapabilitySnapshot {
    pub fn available(
        backend_kind: impl Into<String>,
        backend_revision: impl Into<String>,
        maturity: impl Into<String>,
        execution_mode: impl Into<String>,
        diagnostics: Option<BackendDiagnostics>,
    ) -> Self {
        Self {
            contract_version: CONTRACT_VERSION.to_string(),
            backend_kind: backend_kind.into(),
            backend_revision: backend_revision.into(),
            maturity: maturity.into(),
            execution_mode: execution_mode.into(),
            available: true,
            reason: None,
            diagnostics,
        }
    }

    pub fn unavailable(
        backend_kind: impl Into<String>,
        backend_revision: impl Into<String>,
        maturity: impl Into<String>,
        execution_mode: impl Into<String>,
        reason: impl Into<String>,
        diagnostics: Option<BackendDiagnostics>,
    ) -> Self {
        Self {
            contract_version: CONTRACT_VERSION.to_string(),
            backend_kind: backend_kind.into(),
            backend_revision: backend_revision.into(),
            maturity: maturity.into(),
            execution_mode: execution_mode.into(),
            available: false,
            reason: Some(reason.into()),
            diagnostics,
        }
    }
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DirectAttachProbeRequest {
    pub storage_mode: String,
    pub host_path: String,
    pub execution_mode: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct ProcessRequest {
    #[serde(default = "default_contract_version")]
    pub contract_version: String,
    #[serde(default)]
    pub backend_kind: Option<String>,
    #[serde(default)]
    pub backend_revision: Option<String>,
    pub execution_mode: String,
    pub program: String,
    #[serde(default)]
    pub args: Vec<String>,
    pub cwd: Option<PathBuf>,
    #[serde(default)]
    pub env: BTreeMap<String, String>,
    #[serde(default)]
    pub filesystem: FilesystemPolicy,
    #[serde(default = "default_timeout_ms")]
    pub timeout_ms: u64,
    #[serde(default)]
    pub shell: bool,
    /// Authorized stdout/stderr cap per stream; `None` uses
    /// [`DEFAULT_OUTPUT_CAP_BYTES`]. Output is always bounded.
    #[serde(default)]
    pub output_limit_bytes: Option<u64>,
}

fn default_contract_version() -> String {
    CONTRACT_VERSION.to_string()
}

fn default_timeout_ms() -> u64 {
    30_000
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct ProcessResult {
    pub exit_code: Option<i32>,
    pub timed_out: bool,
    pub stdout: String,
    pub stderr: String,
    /// The stream hit the capture cap and was truncated (large-output boundary).
    #[serde(default)]
    pub stdout_truncated: bool,
    #[serde(default)]
    pub stderr_truncated: bool,
}

/// Default per-stream capture cap for one-shot execution when the caller has no
/// authorized output limit (aligned with the container path's 4096-line default
/// order of magnitude).
pub const DEFAULT_OUTPUT_CAP_BYTES: u64 = 262_144;

#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct FilesystemPolicy {
    #[serde(default)]
    pub read_only_roots: Vec<PathBuf>,
    #[serde(default)]
    pub read_write_roots: Vec<PathBuf>,
}

fn platform_diagnostics() -> PlatformDiagnostics {
    PlatformDiagnostics {
        runtime_os: std::env::consts::OS.to_string(),
        runtime_arch: std::env::consts::ARCH.to_string(),
        execution_os: std::env::consts::OS.to_string(),
        execution_arch: std::env::consts::ARCH.to_string(),
    }
}

/// What MXC's `--probe` says about the isolation tier it would select.
///
/// task-545: the probe already reports `tier` / `needsDaclAugmentation` /
/// `warnings`, but the Runtime only read `version` out of it, so a silent
/// downgrade T1 BaseContainer -> T3 AppContainer+DACL was invisible. Tier names
/// come from MXC's own enforcement-tier table (T1 `base-container`, T2
/// `appcontainer-bfs`, T3 `appcontainer`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MxcProbeReadout {
    pub tier: Option<String>,
    pub needs_dacl_augmentation: bool,
    pub warnings: Vec<String>,
}

impl MxcProbeReadout {
    pub fn from_probe_payload(payload: &serde_json::Value) -> Self {
        Self {
            tier: payload
                .get("tier")
                .and_then(serde_json::Value::as_str)
                .map(str::to_string),
            needs_dacl_augmentation: payload
                .get("needsDaclAugmentation")
                .and_then(serde_json::Value::as_bool)
                .unwrap_or(false),
            warnings: payload
                .get("warnings")
                .and_then(serde_json::Value::as_array)
                .map(|values| {
                    values
                        .iter()
                        .filter_map(serde_json::Value::as_str)
                        .map(str::to_string)
                        .collect()
                })
                .unwrap_or_default(),
        }
    }

    /// True when the probe reports the strongest tier (T1 BaseContainer). Any
    /// other answer means the policy will be enforced by a weaker mechanism.
    pub fn is_strongest_tier(&self) -> bool {
        self.tier.as_deref() == Some("base-container")
    }

    /// Why the tier is not the strongest one, for logging (no policy change).
    pub fn degradation_reason(&self) -> Option<String> {
        if self.is_strongest_tier() {
            return None;
        }
        let tier = self.tier.as_deref().unwrap_or("unknown");
        Some(if self.needs_dacl_augmentation {
            format!("isolation tier {tier} (appcontainer + host DACL mutation)")
        } else {
            format!("isolation tier {tier}")
        })
    }
}

fn diagnostics(engine_version: Option<String>) -> BackendDiagnostics {
    BackendDiagnostics {
        platform: Some(platform_diagnostics()),
        engine_version,
        extra: BTreeMap::new(),
    }
}

fn validate_direct_attach_path(path: &str) -> Result<PathBuf> {
    let raw = path.trim();
    if raw.is_empty() {
        return Err(RuntimeError::InvalidPath(
            "hostPath is required for direct_attach".to_string(),
        ));
    }
    let candidate = PathBuf::from(raw);
    if !candidate.is_absolute() {
        return Err(RuntimeError::InvalidPath(
            "hostPath must be an absolute path".to_string(),
        ));
    }
    let canonical = std::fs::canonicalize(&candidate).map_err(|error| {
        RuntimeError::InvalidPath(format!("hostPath is not accessible: {error}"))
    })?;
    if !canonical.is_dir() {
        return Err(RuntimeError::InvalidPath(
            "hostPath must refer to a directory".to_string(),
        ));
    }
    Ok(canonical)
}

pub async fn probe_direct_attach(
    request: DirectAttachProbeRequest,
) -> Result<BackendCapabilitySnapshot> {
    if request.storage_mode != "direct_attach" {
        return Err(RuntimeError::InvalidPath(
            "direct attach probe requires storageMode=direct_attach".to_string(),
        ));
    }
    let _path = validate_direct_attach_path(&request.host_path)?;
    match request.execution_mode.as_str() {
        "windows-host" => probe_windows_host(),
        "windows-mxc" => probe_mxc().await,
        other => Err(RuntimeError::Unsupported {
            capability: "executionMode".to_string(),
            reason: format!("unsupported direct-attach execution mode {other:?}"),
        }),
    }
}

fn probe_windows_host() -> Result<BackendCapabilitySnapshot> {
    #[cfg(not(windows))]
    {
        return Ok(BackendCapabilitySnapshot::unavailable(
            "windows-host",
            "builtin",
            "stable",
            "windows-host",
            "UNSUPPORTED_PLATFORM",
            Some(diagnostics(None)),
        ));
    }

    #[cfg(windows)]
    {
        Ok(BackendCapabilitySnapshot::available(
            "windows-host",
            "builtin",
            "stable",
            "windows-host",
            Some(diagnostics(None)),
        ))
    }
}

/// **NOT on the production path (task-559, 2026-11-14).**
///
/// Production one-shot execution goes through `job_engine::start_windows`, which
/// validates cwd via `job_engine::validate_cwd` for BOTH execution modes. This
/// entry point has had no production caller since `a844f5737` (PLAN-0397 M1);
/// only this module's own `#[cfg(test)]` code calls it.
///
/// It is also **weaker** than the production path:
///
/// - grants come from `request.filesystem` (caller-supplied) instead of being
///   derived from the workspace by `build_host_job` / `build_mxc_job`;
/// - the host branch (`execute_host`) performs no path check at all;
/// - `cwd` is mandatory here, while `validate_cwd` falls back to the first
///   writable grant when no cwd is supplied.
///
/// Do not re-wire it — route new callers through `job_engine`. Re-wiring this
/// function is equivalent to bypassing `job_engine::validate_cwd`, and it would
/// look like reusing an existing strong check: 谁把它重新接线，就等价于绕过
/// `validate_cwd`，而它看起来像是在复用一条已有的强校验。
///
/// `tests/dead_code_wiring_guard.rs` enforces the no-new-callers part.
pub async fn execute(request: ProcessRequest) -> Result<ProcessResult> {
    if request.contract_version != CONTRACT_VERSION {
        return Err(RuntimeError::Unsupported {
            capability: "process contract".to_string(),
            reason: format!("unsupported contractVersion {:?}", request.contract_version),
        });
    }
    if request.program.trim().is_empty() {
        return Err(RuntimeError::InvalidPath(
            "process program is required".to_string(),
        ));
    }
    if request.timeout_ms == 0 {
        return Err(RuntimeError::ProcessTimeout {
            detail: "process timeout must be greater than zero".to_string(),
        });
    }
    let cwd = request
        .cwd
        .as_ref()
        .ok_or_else(|| RuntimeError::InvalidPath("process cwd is required".to_string()))?;
    if !cwd.is_dir() {
        return Err(RuntimeError::InvalidPath(
            "process cwd must be an existing directory".to_string(),
        ));
    }
    if request.execution_mode == "windows-mxc" && !cwd_within_grants(cwd, &request.filesystem) {
        return Err(RuntimeError::Unsupported {
            capability: "cwd".to_string(),
            reason: "CWD_OUTSIDE_GRANT".to_string(),
        });
    }
    let capability = match request.execution_mode.as_str() {
        "windows-host" => probe_windows_host()?,
        "windows-mxc" => probe_mxc().await?,
        other => {
            return Err(RuntimeError::Unsupported {
                capability: "executionMode".to_string(),
                reason: format!("unsupported process execution mode {other:?}"),
            });
        }
    };
    if !capability.available {
        return Err(RuntimeError::Unsupported {
            capability: capability.backend_kind,
            reason: capability
                .reason
                .unwrap_or_else(|| "CAPABILITY_UNAVAILABLE".to_string()),
        });
    }
    if request
        .backend_kind
        .as_deref()
        .is_some_and(|kind| kind != capability.backend_kind)
    {
        return Err(RuntimeError::Unsupported {
            capability: "backendKind".to_string(),
            reason: "PROCESS_BACKEND_MISMATCH".to_string(),
        });
    }
    match request.execution_mode.as_str() {
        "windows-host" => execute_host(request).await,
        "windows-mxc" => execute_mxc(request).await,
        _ => unreachable!("execution mode was probed above"),
    }
}

/// Same status as execute: test-only, weaker than `job_engine::validate_cwd`.
/// See `execute` above before reusing this helper (task-559).
fn cwd_within_grants(cwd: &Path, filesystem: &FilesystemPolicy) -> bool {
    let Ok(cwd) = std::fs::canonicalize(cwd) else {
        return false;
    };
    filesystem
        .read_only_roots
        .iter()
        .chain(filesystem.read_write_roots.iter())
        .filter_map(|root| std::fs::canonicalize(root).ok())
        .any(|root| {
            let cwd = cwd.to_string_lossy().to_ascii_lowercase();
            let root = root.to_string_lossy().to_ascii_lowercase();
            cwd == root || cwd.starts_with(&(root + "\\"))
        })
}

/// Same status as execute: test-only, weaker than `job_engine::validate_cwd`.
/// See `execute` above before reusing this helper (task-559).
async fn execute_host(request: ProcessRequest) -> Result<ProcessResult> {
    #[cfg(not(windows))]
    {
        let _ = request;
        return Err(RuntimeError::Unsupported {
            capability: "windows-host".to_string(),
            reason: "UNSUPPORTED_PLATFORM".to_string(),
        });
    }

    #[cfg(windows)]
    {
        let mut command = tokio::process::Command::new(&request.program);
        command
            .args(&request.args)
            .current_dir(request.cwd.as_ref().expect("validated cwd"))
            .envs(&request.env)
            .kill_on_drop(true);
        command.stdout(Stdio::piped()).stderr(Stdio::piped());
        hide_console_window(&mut command);
        let mut child = command.spawn().map_err(RuntimeError::Io)?;
        let pid = child.id();
        let captured = match capture_capped(
            &mut child,
            request.timeout_ms,
            request.output_limit_bytes,
            "process",
        )
        .await
        {
            Ok(captured) => captured,
            Err(error) => {
                if let Some(pid) = pid
                    && matches!(error, RuntimeError::ProcessTimeout { .. })
                {
                    // BL-606: cleanup runs exactly when the child misbehaved, so the cleanup leg
                    // fails exactly when we most need the original error. Propagating it (`?`)
                    // replaced `ProcessTimeout` with `ProcessTreeCleanupFailed`, which flips the
                    // caller's retry/idempotency decision on a run whose child may still be alive.
                    // Keep the original error; log the cleanup failure instead of promoting it.
                    if let Err(cleanup_error) = terminate_process_tree(pid).await {
                        tracing::warn!(
                            pid,
                            error = %cleanup_error,
                            original = %error,
                            "process tree cleanup failed after timeout; keeping the original error"
                        );
                    }
                }
                return Err(error);
            }
        };
        Ok(ProcessResult {
            exit_code: captured.exit_code,
            timed_out: false,
            stdout: captured.stdout,
            stderr: captured.stderr,
            stdout_truncated: captured.stdout_truncated,
            stderr_truncated: captured.stderr_truncated,
        })
    }
}

async fn execute_mxc(request: ProcessRequest) -> Result<ProcessResult> {
    #[cfg(not(windows))]
    {
        let _ = request;
        return Err(RuntimeError::Unsupported {
            capability: "windows-mxc".to_string(),
            reason: "UNSUPPORTED_PLATFORM".to_string(),
        });
    }

    #[cfg(windows)]
    {
        // D-1985: production executes the policy in-process through mxc-sdk.
        // `wxc-exec.exe` is a debug/probe path only and must never be a
        // precondition here.
        let cwd = request.cwd.clone().expect("validated cwd");
        let config = build_mxc_policy_checked(&MxcPolicyRequest {
            program: request.program.clone(),
            args: request.args.clone(),
            cwd,
            env: request.env.clone(),
            timeout_ms: request.timeout_ms,
            read_only_roots: request.filesystem.read_only_roots.clone(),
            read_write_roots: request.filesystem.read_write_roots.clone(),
        })
        .map_err(|error| RuntimeError::Command(format!("{}: {error}", error.code())))?;
        let policy_json = serde_json::to_string(&config)
            .map_err(|error| RuntimeError::Command(format!("serialize MXC policy: {error}")))?;
        let policy_json = crate::mxc_sdk::policy_for_sdk(&policy_json)
            .map_err(|error| RuntimeError::Command(error.to_string()))?;
        let (process, streams) = crate::mxc_sdk::MxcJobProcess::spawn(&policy_json)
            .map_err(|error| RuntimeError::Command(error.to_string()))?;
        let captured = capture_mxc_sdk(
            process,
            streams,
            request.timeout_ms,
            request.output_limit_bytes,
        )
        .await?;
        Ok(ProcessResult {
            exit_code: captured.exit_code,
            timed_out: false,
            stdout: captured.stdout,
            stderr: captured.stderr,
            stdout_truncated: captured.stdout_truncated,
            stderr_truncated: captured.stderr_truncated,
        })
    }
}

#[cfg(windows)]
async fn capture_mxc_sdk(
    process: crate::mxc_sdk::MxcJobProcess,
    streams: crate::mxc_sdk::MxcJobStreams,
    timeout_ms: u64,
    output_limit_bytes: Option<u64>,
) -> Result<CappedCapture> {
    let cap = output_limit_bytes
        .unwrap_or(DEFAULT_OUTPUT_CAP_BYTES)
        .max(1024) as usize;
    let stdout_task = streams
        .stdout
        .map(|stream| tokio::task::spawn_blocking(move || read_capped_blocking(stream, cap)));
    let stderr_task = streams
        .stderr
        .map(|stream| tokio::task::spawn_blocking(move || read_capped_blocking(stream, cap)));
    let process = Arc::new(process);
    let outcome = tokio::task::spawn_blocking(move || process.wait_bounded(timeout_ms))
        .await
        .map_err(|error| RuntimeError::Command(format!("MXC SDK wait join: {error}")))?
        .map_err(|error| RuntimeError::Command(error.to_string()))?;
    if outcome.timed_out {
        return Err(RuntimeError::ProcessTimeout {
            detail: format!("MXC process exceeded {timeout_ms}ms"),
        });
    }
    let (stdout, stdout_truncated) = match stdout_task {
        Some(task) => task
            .await
            .map_err(|error| RuntimeError::Command(format!("MXC stdout join: {error}")))?,
        None => (Vec::new(), false),
    };
    let (stderr, stderr_truncated) = match stderr_task {
        Some(task) => task
            .await
            .map_err(|error| RuntimeError::Command(format!("MXC stderr join: {error}")))?,
        None => (Vec::new(), false),
    };
    Ok(CappedCapture {
        exit_code: outcome.exit_code,
        stdout: String::from_utf8_lossy(&stdout).into_owned(),
        stderr: String::from_utf8_lossy(&stderr).into_owned(),
        stdout_truncated,
        stderr_truncated,
    })
}

#[cfg(windows)]
fn read_capped_blocking<R: std::io::Read>(mut reader: R, cap: usize) -> (Vec<u8>, bool) {
    let mut collected: Vec<u8> = Vec::with_capacity(cap.min(16 * 1024));
    let mut buffer = [0u8; 16 * 1024];
    let mut truncated = false;
    loop {
        match reader.read(&mut buffer) {
            Ok(0) => break,
            Ok(read) => {
                let remaining = cap.saturating_sub(collected.len());
                if remaining == 0 {
                    truncated = true;
                    continue;
                }
                let take = read.min(remaining);
                collected.extend_from_slice(&buffer[..take]);
                if take < read || collected.len() >= cap {
                    truncated = true;
                }
            }
            Err(error) => {
                tracing::warn!(error = %error, "MXC SDK capped capture read failed");
                break;
            }
        }
    }
    (collected, truncated)
}

#[cfg_attr(not(windows), allow(dead_code))]
struct CappedCapture {
    exit_code: Option<i32>,
    stdout: String,
    stderr: String,
    stdout_truncated: bool,
    stderr_truncated: bool,
}

#[cfg_attr(not(windows), allow(dead_code))]
/// Waits for the child with a deadline while capturing both streams under a
/// per-stream cap; the remainder is drained (never buffered) and flagged.
async fn capture_capped(
    child: &mut tokio::process::Child,
    timeout_ms: u64,
    output_limit_bytes: Option<u64>,
    label: &str,
) -> Result<CappedCapture> {
    let cap = output_limit_bytes
        .unwrap_or(DEFAULT_OUTPUT_CAP_BYTES)
        .max(1024) as usize;
    let stdout_task = child
        .stdout
        .take()
        .map(|stream| tokio::spawn(read_capped(stream, cap)));
    let stderr_task = child
        .stderr
        .take()
        .map(|stream| tokio::spawn(read_capped(stream, cap)));
    let status = tokio::select! {
        result = child.wait() => result.map_err(RuntimeError::Io)?,
        _ = tokio::time::sleep(Duration::from_millis(timeout_ms)) => {
            return Err(RuntimeError::ProcessTimeout {
                detail: format!("{label} exceeded {timeout_ms}ms"),
            });
        }
    };
    let (stdout, stdout_truncated) = match stdout_task {
        Some(task) => task.await.unwrap_or_default(),
        None => (Vec::new(), false),
    };
    let (stderr, stderr_truncated) = match stderr_task {
        Some(task) => task.await.unwrap_or_default(),
        None => (Vec::new(), false),
    };
    Ok(CappedCapture {
        exit_code: status.code(),
        stdout: String::from_utf8_lossy(&stdout).into_owned(),
        stderr: String::from_utf8_lossy(&stderr).into_owned(),
        stdout_truncated,
        stderr_truncated,
    })
}

#[cfg_attr(not(windows), allow(dead_code))]
/// Reads up to `cap` bytes, then keeps draining so the child never blocks.
async fn read_capped<R: tokio::io::AsyncRead + Unpin>(
    mut reader: R,
    cap: usize,
) -> (Vec<u8>, bool) {
    use tokio::io::AsyncReadExt;

    let mut collected: Vec<u8> = Vec::with_capacity(cap.min(16 * 1024));
    let mut buffer = [0u8; 16 * 1024];
    let mut truncated = false;
    loop {
        match reader.read(&mut buffer).await {
            Ok(0) => break,
            Ok(read) => {
                let remaining = cap.saturating_sub(collected.len());
                if remaining == 0 {
                    truncated = true;
                    continue;
                }
                let take = read.min(remaining);
                collected.extend_from_slice(&buffer[..take]);
                if take < read || collected.len() >= cap {
                    truncated = true;
                }
            }
            Err(error) => {
                tracing::warn!(error = %error, "PLAN-0379: capped capture read failed");
                break;
            }
        }
    }
    (collected, truncated)
}

mod policy;
#[cfg(test)]
pub use policy::build_mxc_policy_for_test as build_mxc_policy;
pub use policy::{
    MxcEnvError, MxcPolicyRequest, SANDBOX_ENV_ALLOWLIST, build_mxc_policy_checked, resolve_mxc_env,
};
pub use probe::quote_windows_argument;

/// BL-606 regression seam (compiled into **test builds on Windows only**).
///
/// Why a seam and not a `taskkill` shim: the shim worked by placing a file next to the executable so
/// `CreateProcess` resolved it first (search-order #1). That ties the fixture to the build directory
/// and breaks on another machine -- it stays an investigation tool (`inject-cleanup-failure.ps1`),
/// never a test fixture. `cfg(test)` also means the production binaries do not contain this code at
/// all (it is not "compiled but disabled").
///
/// Anti-crosstalk: `take()` is one-shot and the guard clears the slot on drop (also on panic), so a
/// concurrently running test that reaches this seam can only ever observe "no injection".
#[path = "process_guard/test_seam.rs"]
#[cfg(all(test, windows))]
mod test_seam;

/// 按 PID 杀掉整棵进程树（Windows `taskkill /T /F`）。
///
/// `pub(crate)`：T2.4a 的插件 runner（`crate::plugin::runner`）拿它做崩溃回收，
/// 保证"进程树整棵杀"只有这一份实现，不在第二个地方再写一次 `taskkill` 口径。
#[cfg(windows)]
pub(crate) async fn terminate_process_tree(pid: u32) -> Result<()> {
    #[cfg(test)]
    if let Some(injected) = test_seam::take() {
        return Err(injected);
    }
    let pid_arg = pid.to_string();
    let mut command = tokio::process::Command::new("taskkill");
    command.args(["/PID", pid_arg.as_str(), "/T", "/F"]);
    hide_console_window(&mut command);
    let output = command.output().await.map_err(RuntimeError::Io)?;
    if !output.status.success()
        && !String::from_utf8_lossy(&output.stderr)
            .to_ascii_lowercase()
            .contains("not found")
    {
        return Err(RuntimeError::ProcessTreeCleanupFailed {
            detail: String::from_utf8_lossy(&output.stderr).trim().to_string(),
        });
    }
    Ok(())
}

#[cfg(windows)]
mod probe;
#[cfg(not(windows))]
mod probe_stub;
#[cfg(windows)]
use probe::{mxc_path, probe_mxc};
#[cfg(not(windows))]
use probe_stub::probe_mxc;
// Only the in-module tests drive these two directly.
#[cfg(all(test, windows))]
use probe::{MxcProbeCommandFailure, run_mxc_probe_command};

#[cfg(test)]
mod tests {
    use std::collections::BTreeMap;
    use std::path::PathBuf;
    use std::time::Duration;

    use super::{BackendCapabilitySnapshot, CONTRACT_VERSION, DirectAttachProbeRequest};

    include!("process_guard/tests_guard.rs");
}
