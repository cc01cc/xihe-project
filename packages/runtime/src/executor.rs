use std::collections::HashMap;
use std::path::Path;
use std::sync::{Arc, Mutex as StdMutex};
use std::time::Duration;

// PLAN-0308 M1: 工具超时的取值与传递统一在 `tool_timeout`（spec S1 三条判断）：
// 生效值由 CP 下发 + 本模块 ENV 覆盖，经 task_local 传入本模块；此处只消费，不做计算。
use crate::tool_timeout;

use bollard::Docker;
use bollard::exec::{CreateExecOptions, StartExecOptions, StartExecResults};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use tokio::io::AsyncWriteExt;
use tokio::sync::Mutex;
use tokio_stream::StreamExt;
use tokio_util::sync::CancellationToken;

use crate::error::{Result, RuntimeError};
use crate::file_worker::{self, MAX_FILE_OPERATION_BYTES};
use crate::fs;
use crate::gateway::WorkspaceRegistry;
use crate::hydrate::WorkspaceEnsurer;
use crate::workspace::WorkspaceManager;

/// How a registered execution ended (PLAN-0317 T2.3): a cancel request uses the
/// reported value to tell "terminated for sure" from "gave up waiting".
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ExecutionEnd {
    /// The execution finished on its own before (or despite) the cancel.
    Completed,
    /// Abort sequence ran; `confirmed` is true when the container answered.
    Cancelled { confirmed: bool },
}

struct InFlightEntry {
    workspace_id: String,
    container: String,
    exec_id: Option<String>,
    token: CancellationToken,
    outcome: tokio::sync::watch::Sender<Option<ExecutionEnd>>,
    /// PLAN-0317 T2.9: 未确认终止的条目保留在注册表，供追偿重试；上限后放弃。
    retain_unconfirmed: bool,
    retry_attempts: u32,
    /// PLAN-0463：CP 在 gate 分配的 invocation id（迟到终止新 target）；可空。
    invocation_id: Option<String>,
}

/// A confirmed late termination that CP can correlate to a durable MCP invocation.
#[derive(Debug, Clone)]
pub struct LateTermination {
    pub tool_call_id: String,
    pub workspace_id: String,
    pub confirmed: bool,
    /// CP-assigned MCP invocation that owns the durable execution record.
    pub invocation_id: String,
}

/// 追偿重试上限：超过后放弃并告警（交由容器生命周期兜底）。
const LATE_RETRY_MAX_ATTEMPTS: u32 = 5;

/// Handles returned when an execution registers itself.
pub struct ExecutionRegistration {
    pub token: CancellationToken,
    pub outcome: tokio::sync::watch::Sender<Option<ExecutionEnd>>,
}

/// Host-side registry of executions that are still running, keyed by the
/// canonical `toolCallId` shared with CP and Runtime.
///
/// A cancel request looks the execution up by that key **within its workspace**
/// (decision #13: no cross-workspace termination) and triggers its
/// [`CancellationToken`]; T2.2's abort sequence then reports back through the
/// watch channel.
#[derive(Default)]
pub struct InFlightExecutions {
    inner: StdMutex<HashMap<String, InFlightEntry>>,
}

impl InFlightExecutions {
    pub fn new() -> Self {
        Self::default()
    }

    /// Registers a running execution. The returned token is cancelled when a
    /// cancel request arrives for the same `tool_call_id`; the exec task reports its
    /// outcome through the returned watch sender.
    pub fn register(&self, workspace_id: &str, tool_call_id: &str) -> ExecutionRegistration {
        self.register_with_invocation(workspace_id, tool_call_id, None)
    }

    /// PLAN-0463: same registration plus the CP-assigned invocation id, carried
    /// into the late-termination report so CP can resolve the new target.
    pub fn register_with_invocation(
        &self,
        workspace_id: &str,
        tool_call_id: &str,
        invocation_id: Option<String>,
    ) -> ExecutionRegistration {
        let token = CancellationToken::new();
        let (outcome, _rx) = tokio::sync::watch::channel(None);
        let mut map = self.inner.lock().expect("in-flight registry poisoned");
        // A second registration for the same item replaces the previous token;
        // the old execution then becomes unaddressable, which is logged by the
        // caller rather than silently ignored.
        if let Some(previous) = map.insert(
            tool_call_id.to_string(),
            InFlightEntry {
                workspace_id: workspace_id.to_string(),
                container: String::new(),
                exec_id: None,
                token: token.clone(),
                outcome: outcome.clone(),
                retain_unconfirmed: false,
                retry_attempts: 0,
                invocation_id,
            },
        ) {
            previous.token.cancel();
        }
        ExecutionRegistration { token, outcome }
    }

    /// PLAN-0317 T2.9：登记 exec 句柄（create/start exec 成功后），供追偿检查。
    pub fn attach_exec(&self, tool_call_id: &str, container: &str, exec_id: &str) {
        let mut map = self.inner.lock().expect("in-flight registry poisoned");
        if let Some(entry) = map.get_mut(tool_call_id) {
            entry.container = container.to_string();
            entry.exec_id = Some(exec_id.to_string());
        }
    }

    /// PLAN-0317 T2.9：终止未确认时保留条目（不注销），等待追偿重试。
    pub fn retain_for_retry(&self, tool_call_id: &str) {
        let mut map = self.inner.lock().expect("in-flight registry poisoned");
        if let Some(entry) = map.get_mut(tool_call_id) {
            entry.retain_unconfirmed = true;
        }
    }

    /// Removes an execution once it has finished (any exit path). Unconfirmed
    /// terminations are retained for the late-retry loop instead.
    pub fn unregister(&self, tool_call_id: &str) {
        let mut map = self.inner.lock().expect("in-flight registry poisoned");
        if map
            .get(tool_call_id)
            .is_some_and(|entry| entry.retain_unconfirmed)
        {
            return;
        }
        map.remove(tool_call_id);
    }

    /// Requests termination inside `workspace_id`; `None` when nothing is in
    /// flight for that item in that workspace (callers map this to 404).
    /// Idempotent: repeated requests keep the token cancelled.
    pub fn request_termination(
        &self,
        workspace_id: &str,
        tool_call_id: &str,
    ) -> Option<tokio::sync::watch::Receiver<Option<ExecutionEnd>>> {
        let map = self.inner.lock().expect("in-flight registry poisoned");
        match map.get(tool_call_id) {
            Some(entry) if entry.workspace_id == workspace_id => {
                entry.token.cancel();
                Some(entry.outcome.subscribe())
            }
            _ => None,
        }
    }

    /// PLAN-0379 T3.5：模式切换时取消该 Workspace 仍在飞的全部一次性执行。
    /// 返回实际取消的条目数；幂等（重复调用返回 0）。
    pub fn cancel_workspace(&self, workspace_id: &str) -> usize {
        let map = self.inner.lock().expect("in-flight registry poisoned");
        let mut cancelled = 0;
        for entry in map.values() {
            if entry.workspace_id == workspace_id && !entry.token.is_cancelled() {
                entry.token.cancel();
                cancelled += 1;
            }
        }
        cancelled
    }

    pub fn len(&self) -> usize {
        self.inner
            .lock()
            .expect("in-flight registry poisoned")
            .len()
    }

    pub fn is_empty(&self) -> bool {
        self.len() == 0
    }

    /// Executions currently registered for one workspace (cancel-retained entries
    /// included). A pure registry read: no container probe, so counting can never
    /// resurrect a stopped sandbox.
    #[cfg(test)]
    pub fn count_for_workspace(&self, workspace_id: &str) -> usize {
        self.inner
            .lock()
            .expect("in-flight registry poisoned")
            .values()
            .filter(|entry| entry.workspace_id == workspace_id)
            .count()
    }

    /// PLAN-0463：注册条目携带的 invocation id（迟到终止新 target 的来源）。
    /// 纯读取，不做容器探测。
    #[cfg(test)]
    pub fn invocation_id_for(&self, tool_call_id: &str) -> Option<String> {
        self.inner
            .lock()
            .expect("in-flight registry poisoned")
            .get(tool_call_id)
            .and_then(|entry| entry.invocation_id.clone())
    }

    /// PLAN-0317 T2.9（决策 #14）：对未确认终止的保留条目做追偿——通过
    /// `inspect_exec` 判定原执行是否仍在运行：
    ///   * 已结束（或 exec 已消失）→ 视为迟到终止成功，回调 CP；
    ///   * 仍运行 → 计数重试；超过上限则放弃并告警（交由容器生命周期兜底）。
    pub async fn retry_unconfirmed(&self, docker: &Docker) -> Vec<LateTermination> {
        let candidates: Vec<(String, String, String, u32, Option<String>)> = {
            let map = self.inner.lock().expect("in-flight registry poisoned");
            map.iter()
                .filter(|(_, entry)| entry.retain_unconfirmed)
                .filter_map(|(tool_call_id, entry)| {
                    entry.exec_id.as_ref().map(|exec_id| {
                        (
                            tool_call_id.clone(),
                            entry.workspace_id.clone(),
                            exec_id.clone(),
                            entry.retry_attempts,
                            entry.invocation_id.clone(),
                        )
                    })
                })
                .collect()
        };
        let mut late = Vec::new();
        for (tool_call_id, workspace_id, exec_id, attempts, invocation_id) in candidates {
            let still_running = match docker.inspect_exec(&exec_id).await {
                Ok(info) => info.running.unwrap_or(false),
                Err(error) => {
                    tracing::debug!(
                        tool_call_id = %tool_call_id,
                        error = %error,
                        "late-termination: exec no longer inspectable, treating as finished"
                    );
                    false
                }
            };
            if still_running {
                let exhausted = {
                    let mut map = self.inner.lock().expect("in-flight registry poisoned");
                    match map.get_mut(&tool_call_id) {
                        Some(entry) => {
                            entry.retry_attempts = attempts + 1;
                            entry.retry_attempts >= LATE_RETRY_MAX_ATTEMPTS
                        }
                        None => false,
                    }
                };
                if exhausted {
                    tracing::warn!(
                        tool_call_id = %tool_call_id,
                        attempts = attempts + 1,
                        "late-termination retries exhausted; leaving termination to container lifecycle"
                    );
                    self.inner
                        .lock()
                        .expect("in-flight registry poisoned")
                        .remove(&tool_call_id);
                }
                continue;
            }
            if let Some(entry) = self
                .inner
                .lock()
                .expect("in-flight registry poisoned")
                .remove(&tool_call_id)
            {
                let _ = entry
                    .outcome
                    .send(Some(ExecutionEnd::Cancelled { confirmed: true }));
            }
            match invocation_id {
                Some(invocation_id) => {
                    tracing::info!(tool_call_id = %tool_call_id,
                        "late-termination confirmed after unconfirmed cancel");
                    late.push(LateTermination {
                        tool_call_id,
                        workspace_id,
                        confirmed: true,
                        invocation_id,
                    });
                }
                None => tracing::warn!(tool_call_id = %tool_call_id,
                    "late termination confirmed without an MCP invocation; no callback target exists"),
            }
        }
        late
    }
}

/// Removes the in-flight entry on every exit path of an execution.
struct InFlightGuard {
    registry: Arc<InFlightExecutions>,
    tool_call_id: String,
}

/// PLAN-0397：引擎错误 → RuntimeError（保持既有对外错误面）。
/// BL-372: the file worker answers on stdout, but `JobEngine` caps a single
/// `read_output` at `READ_MAX_LIMIT` (1 MiB). Reading only once truncated any
/// JSON response above ~1 MiB and surfaced as `parse file worker response:
/// EOF while parsing a string at line 1 column 1048576`.
///
/// Read the captured stream in 1 MiB chunks instead, and fail closed past
/// `FILE_WORKER_OUTPUT_LIMIT` rather than handing a silently short buffer to
/// `serde_json` (BL-372: "策略声明与实际能力一致").
fn read_file_worker_stdout(
    job_engine: &crate::job_engine::JobEngine,
    job_id: &str,
) -> Result<String> {
    let mut output = String::new();
    let mut offset = 0usize;
    loop {
        let chunk = job_engine
            .read_output(job_id, "stdout", Some(offset), Some(FILE_WORKER_READ_CHUNK))
            .map_err(job_engine_error)?;
        if chunk.data.is_empty() || chunk.next_offset <= offset {
            break;
        }
        offset = chunk.next_offset;
        output.push_str(&chunk.data);
        if output.len() >= FILE_WORKER_OUTPUT_LIMIT {
            return Err(output_capture_limit_error());
        }
    }
    Ok(output)
}

/// Explicit, non-silent failure for a response above the capture budget
/// (BL-372: the caller must never receive a short buffer that later parses as
/// `EOF while parsing a string`).
fn output_capture_limit_error() -> RuntimeError {
    RuntimeError::Command(format!(
        "file worker response exceeds the 32 MiB capture limit ({FILE_WORKER_OUTPUT_LIMIT} bytes)"
    ))
}
/// Largest file-worker response we buffer in one call (BL-372). Covers the UI's
/// `<10 MB` "load fully" policy with headroom for JSON escaping and envelope.
/// BL-372: capture budget for the file worker job (its stdout carries the whole
/// JSON response). Covers the UI `<10 MB` "load fully" policy with headroom;
/// ordinary jobs keep the 1 MiB default.
const FILE_WORKER_CAPTURE_CAP: u64 = 32 * 1024 * 1024;

const FILE_WORKER_OUTPUT_LIMIT: usize = FILE_WORKER_CAPTURE_CAP as usize;

/// `JobEngine::read_output` refuses a single read above 1 MiB (`READ_MAX_LIMIT`).
const FILE_WORKER_READ_CHUNK: usize = 1024 * 1024;
fn job_engine_error(error: crate::job_engine::JobEngineError) -> RuntimeError {
    match error.code() {
        "PROCESS_BACKEND_LAUNCH_PENDING" => RuntimeError::Unsupported {
            capability: "process-backend".to_string(),
            reason: error.reason(),
        },
        "JOB_NOT_FOUND" => RuntimeError::Unsupported {
            capability: "job-handle".to_string(),
            reason: error.reason(),
        },
        _ => RuntimeError::Unsupported {
            capability: "process-execution".to_string(),
            reason: format!("{}: {}", error.code(), error.reason()),
        },
    }
}

/// Per-execution handles kept by the running call (PLAN-0317 T2.1/T2.3).
struct InFlightState {
    tool_call_id: String,
    token: CancellationToken,
    outcome: tokio::sync::watch::Sender<Option<ExecutionEnd>>,
}

/// PLAN-0317 T2.2（决策 #13）：中止确认的有界等待（容器回帧）与 EOF 兜底等待。
const ABORT_CONFIRM_WAIT: Duration = Duration::from_secs(5);
const ABORT_EOF_WAIT: Duration = Duration::from_secs(2);

/// 执行输出收集结果：stdout / stderr / 流错误。
type CollectResult = (Vec<u8>, Vec<u8>, Option<String>);
type CollectJoin = std::result::Result<CollectResult, tokio::task::JoinError>;

impl Drop for InFlightGuard {
    fn drop(&mut self) {
        self.registry.unregister(&self.tool_call_id);
    }
}

#[derive(Debug, Serialize, Deserialize)]
struct OperationRequest {
    operation: String,
    payload: Value,
    #[serde(skip_serializing_if = "Option::is_none")]
    request_id: Option<String>,
}

#[derive(Debug, Serialize, Deserialize)]
struct OperationResponse {
    ok: bool,
    #[serde(default)]
    result: Value,
    #[serde(default)]
    error: Option<OperationError>,
    #[serde(default)]
    error_code: Option<String>,
}

#[derive(Debug, Serialize, Deserialize)]
struct OperationError {
    code: String,
    message: String,
}

pub const FILE_OPERATION_MAX_PAYLOAD_BYTES: usize = MAX_FILE_OPERATION_BYTES;

const FILE_MUTATIONS: &[&str] = &[
    "write_file",
    "write_binary",
    "edit_file",
    "delete_file",
    "delete_directory",
    "mkdir",
    "move_file",
    "copy_file",
    "apply_patch",
];

fn validate_file_operation_payload(operation: &str, payload: &Value) -> Result<()> {
    if !FILE_MUTATIONS.contains(&operation) {
        return Ok(());
    }
    let size = serde_json::to_vec(payload)
        .map_err(|error| RuntimeError::InvalidPath(format!("serialize file payload: {error}")))?
        .len();
    if size > FILE_OPERATION_MAX_PAYLOAD_BYTES {
        return Err(RuntimeError::PayloadTooLarge {
            actual: size,
            limit: FILE_OPERATION_MAX_PAYLOAD_BYTES,
        });
    }
    Ok(())
}

fn preflight_file_operation(workspace: &str, operation: &str, payload: &Value) -> Result<()> {
    let read_path = |path: &str| crate::fs::resolve_read_path(path, workspace).map(|_| ());
    let write_path = |path: &str| crate::fs::resolve_write_path(path, workspace).map(|_| ());
    let path = |key: &str| {
        payload
            .get(key)
            .and_then(Value::as_str)
            .ok_or_else(|| RuntimeError::InvalidPath(format!("missing {key}")))
    };
    match operation {
        "read_file" | "read_file_range" | "list_directory" | "get_file_info" | "glob" | "grep"
        | "watch_directory" | "extract_pdf_text" => read_path(path("path")?),
        "write_file" | "edit_file" | "write_binary" | "mkdir" => {
            let key = if operation == "edit_file" {
                "filePath"
            } else {
                "path"
            };
            write_path(path(key)?)
        }
        "delete_file" | "delete_directory" => read_path(path("path")?),
        "move_file" | "copy_file" => {
            read_path(path("from")?)?;
            write_path(path("to")?)
        }
        "apply_patch" => payload
            .get("patches")
            .and_then(Value::as_array)
            .ok_or_else(|| RuntimeError::InvalidPath("missing patches array".into()))?
            .iter()
            .try_for_each(|patch| {
                let path = patch
                    .get("path")
                    .and_then(Value::as_str)
                    .ok_or_else(|| RuntimeError::InvalidPath("missing patch path".into()))?;
                write_path(path)
            }),
        _ => Ok(()),
    }
}

/// PLAN-0639 M7 (VM12) / task-958: the file operations that only read. The
/// split below (`RootAccess`) is the read/write axis of the declared-root
/// support matrix; it is no longer an "only these may be routed" allowlist.
pub const ROOT_READ_ONLY_OPERATIONS: &[&str] = &[
    "read_file",
    "read_file_range",
    "list_directory",
    "get_file_info",
    "glob",
    "grep",
    "search_files",
];

/// `true` when `operation` only reads.
pub fn is_root_read_only_operation(operation: &str) -> bool {
    ROOT_READ_ONLY_OPERATIONS.contains(&operation)
}

/// task-958: the access axis of the declared-root support matrix.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RootAccess {
    ReadOnly,
    Write,
}

/// task-958: classify one file operation for the support matrix.
pub fn root_access_for_operation(operation: &str) -> RootAccess {
    if is_root_read_only_operation(operation) {
        RootAccess::ReadOnly
    } else {
        RootAccess::Write
    }
}

/// task-958/task-979: execution modes whose file layer can address **every**
/// declared root, not just the primary one. `windows-host` resolves each root
/// against its own host path; `windows-mxc` grants every declared root in the
/// MXC policy and routes file-worker requests by `rootId`. `docker` still has
/// no per-root mount mapping, so it stays fail-closed (WORKSPACE_AUTHORIZATION
/// R50/R54/R55: if a root can be selected it must be manageable).
pub const MULTI_ROOT_EXECUTION_MODES: &[&str] = &["windows-host", "windows-mxc"];

/// task-958: can `operation` be served from the selected declared root?
///
/// `Ok(())` for the primary root on every mode (delegation keeps pre-M7
/// behavior byte-identical) and for any operation on a multi-root-capable
/// mode. Everything else fails closed with the explicit code the REST layer
/// maps to 501: reads keep `PER_ROOT_READ_UNSUPPORTED:<mode>`, writes answer
/// `PER_ROOT_WRITE_UNSUPPORTED:<mode>`. Unknown modes are never treated as
/// multi-root capable.
pub fn declared_root_operation_support(
    execution_mode: &str,
    is_primary: bool,
    operation: &str,
) -> std::result::Result<(), String> {
    if is_primary || MULTI_ROOT_EXECUTION_MODES.contains(&execution_mode) {
        return Ok(());
    }
    Err(match root_access_for_operation(operation) {
        RootAccess::ReadOnly => format!("PER_ROOT_READ_UNSUPPORTED:{execution_mode}"),
        RootAccess::Write => format!("PER_ROOT_WRITE_UNSUPPORTED:{execution_mode}"),
    })
}

/// Two host paths denote the same directory. Canonicalize first (the declared
/// `hostPath` and the materialized instance path are written by different owners),
/// and fall back to a normalized textual comparison when the path does not exist.
fn same_host_path(left: &Path, right: &Path) -> bool {
    if let (Ok(a), Ok(b)) = (left.canonicalize(), right.canonicalize()) {
        return a == b;
    }
    let normalize = |path: &Path| {
        let raw = path.to_string_lossy();
        let stripped = raw.strip_prefix(r"\\?\").unwrap_or(&raw);
        stripped.replace('\\', "/").to_lowercase()
    };
    normalize(left) == normalize(right)
}

#[allow(dead_code)]
#[derive(Clone)]
pub struct WorkspaceExecutionRouter {
    ensurer: Arc<WorkspaceEnsurer>,
    manager: Arc<Mutex<WorkspaceManager>>,
    registry: Arc<WorkspaceRegistry>,
    in_flight: Arc<InFlightExecutions>,
    docker: Docker,
    /// PLAN-0397：非 Docker 一次性命令走进程 Job 引擎（同一归属/终止实现）。
    job_engine: Arc<crate::job_engine::JobEngine>,
    /// PLAN-0379 T3.5：每个 Workspace 上次物化的执行模式；模式变化即
    /// 终止旧模式遗留的执行（Job 与一次性执行）。
    mode_by_workspace: Arc<StdMutex<HashMap<String, String>>>,
}

impl std::fmt::Debug for WorkspaceExecutionRouter {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("WorkspaceExecutionRouter").finish()
    }
}

mod dispatch;
mod file_ops;
mod job_ops;
mod router;

#[cfg(test)]
mod in_flight_tests {
    use super::*;

    include!("executor/tests_inflight.rs");
}

#[cfg(test)]
mod sandbox_error_mapping_tests {
    use super::*;
    use crate::tool_timeout::{self, ValueOrigin, WaitSource};

    include!("executor/tests_sandbox_error.rs");
}

#[cfg(test)]
mod file_operation_tests {
    use super::*;

    include!("executor/tests_file_ops.rs");
}
