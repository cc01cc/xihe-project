use super::*;

impl Drop for InFlightGuard {
    fn drop(&mut self) {
        self.registry.unregister(&self.tool_call_id);
    }
}

#[derive(Debug, Serialize, Deserialize)]
pub(crate) struct OperationRequest {
    pub(crate) operation: String,
    pub(crate) payload: Value,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub(crate) request_id: Option<String>,
}

#[derive(Debug, Serialize, Deserialize)]
pub(crate) struct OperationResponse {
    pub(crate) ok: bool,
    #[serde(default)]
    pub(crate) result: Value,
    #[serde(default)]
    pub(crate) error: Option<OperationError>,
    #[serde(default, alias = "errorCode")]
    pub(crate) error_code: Option<String>,
    #[serde(default, alias = "requestId")]
    pub(crate) request_id: Option<String>,
}

#[derive(Debug, Serialize, Deserialize)]
pub(crate) struct OperationError {
    pub(crate) code: String,
    pub(crate) message: String,
}

pub const FILE_OPERATION_MAX_PAYLOAD_BYTES: usize = MAX_FILE_OPERATION_BYTES;

pub(crate) const FILE_MUTATIONS: &[&str] = &[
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

pub(crate) fn validate_file_operation_payload(operation: &str, payload: &Value) -> Result<()> {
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

pub(crate) fn preflight_file_operation(
    workspace: &str,
    operation: &str,
    payload: &Value,
) -> Result<()> {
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

/// The file operations that only read. The
/// split below (`RootAccess`) is the read/write axis of the declared-root
/// support matrix; it is not an "only these may be routed" allowlist.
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

/// The access axis of the declared-root support matrix.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RootAccess {
    ReadOnly,
    Write,
}

/// Classify one file operation for the support matrix.
pub fn root_access_for_operation(operation: &str) -> RootAccess {
    if is_root_read_only_operation(operation) {
        RootAccess::ReadOnly
    } else {
        RootAccess::Write
    }
}

/// Execution modes whose file layer can address **every**
/// declared root, not just the primary one. `windows-host` resolves each root
/// against its own host path; `windows-mxc` grants every declared root in the
/// MXC policy and routes file-worker requests by `rootId`. `docker` still has
/// no per-root mount mapping, so it stays fail-closed (if a root can be
/// selected it must be manageable).
pub const MULTI_ROOT_EXECUTION_MODES: &[&str] = &["windows-host", "windows-mxc"];

/// Can `operation` be served from the selected declared root?
///
/// Every root is evaluated by the same matrix: `windows-host` and
/// `windows-mxc` can address declared roots; unsupported modes fail closed
/// with the explicit code the REST layer maps to 501. Reads keep
/// `PER_ROOT_READ_UNSUPPORTED:<mode>`, writes answer
/// `PER_ROOT_WRITE_UNSUPPORTED:<mode>`. Unknown modes are never treated as
/// multi-root capable.
pub fn declared_root_operation_support(
    execution_mode: &str,
    operation: &str,
) -> std::result::Result<(), String> {
    if MULTI_ROOT_EXECUTION_MODES.contains(&execution_mode) {
        return Ok(());
    }
    Err(match root_access_for_operation(operation) {
        RootAccess::ReadOnly => format!("PER_ROOT_READ_UNSUPPORTED:{execution_mode}"),
        RootAccess::Write => format!("PER_ROOT_WRITE_UNSUPPORTED:{execution_mode}"),
    })
}

#[allow(dead_code)]
#[derive(Clone)]
pub struct WorkspaceExecutionRouter {
    pub(crate) ensurer: Arc<WorkspaceEnsurer>,
    pub(crate) manager: Arc<Mutex<WorkspaceManager>>,
    pub(crate) registry: Arc<WorkspaceRegistry>,
    pub(crate) in_flight: Arc<InFlightExecutions>,
    pub(crate) docker: Docker,
    /// 非 Docker 一次性命令走进程 Job 引擎（同一归属/终止实现）。
    pub(crate) job_engine: Arc<crate::job_engine::JobEngine>,
    /// 每个 Workspace 上次物化的执行模式；模式变化即
    /// 终止旧模式遗留的执行（Job 与一次性执行）。
    pub(crate) mode_by_workspace: Arc<StdMutex<HashMap<String, String>>>,
}

impl std::fmt::Debug for WorkspaceExecutionRouter {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("WorkspaceExecutionRouter").finish()
    }
}
