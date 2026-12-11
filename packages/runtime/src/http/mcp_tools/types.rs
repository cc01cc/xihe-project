//! MCP tool request/response types split out of `mcp_tools.rs`.

use rmcp::schemars;
use serde::{Deserialize, Deserializer, Serialize};

use xihe_runtime::{fs, tool_timeout};

#[derive(Debug, Deserialize, schemars::JsonSchema)]
pub struct ReadFileRequest {
    pub path: String,
    /// task-2089: declared root that owns `path`. An omitted value uses the
    /// trusted Run working-root header and otherwise fails closed.
    #[serde(default, rename = "rootId")]
    pub root_id: Option<String>,
}

#[derive(Debug, Deserialize, schemars::JsonSchema)]
pub struct WriteFileRequest {
    pub path: String,
    pub content: String,
    /// Optional hex SHA-256 of the current file content. A mismatch is
    /// `FILE_CONFLICT` and the file is not written.
    #[serde(default, rename = "expectedSha256")]
    pub expected_sha256: Option<String>,
    #[serde(default, rename = "rootId")]
    pub root_id: Option<String>,
}

#[derive(Debug, Deserialize, schemars::JsonSchema)]
pub struct ListDirectoryRequest {
    pub path: String,
    /// task-2089: declared root that owns `path`. An omitted value uses the
    /// trusted Run working-root header and otherwise fails closed.
    #[serde(default, rename = "rootId")]
    pub root_id: Option<String>,
}

#[derive(Debug, Deserialize, schemars::JsonSchema)]
pub struct GlobRequest {
    pub pattern: String,
    pub path: String,
    /// task-2089: declared root that owns `path`. An omitted value uses the
    /// trusted Run working-root header and otherwise fails closed.
    #[serde(default, rename = "rootId")]
    pub root_id: Option<String>,
}

#[derive(Debug, Deserialize, schemars::JsonSchema)]
pub struct GrepRequest {
    pub pattern: String,
    pub path: String,
    /// task-2089: declared root that owns `path`. An omitted value uses the
    /// trusted Run working-root header and otherwise fails closed.
    #[serde(default, rename = "rootId")]
    pub root_id: Option<String>,
}

fn deserialize_args<'de, D>(deserializer: D) -> Result<Vec<String>, D::Error>
where
    D: Deserializer<'de>,
{
    let v = serde_json::Value::deserialize(deserializer)?;
    match v {
        serde_json::Value::String(s) => {
            let t = s.trim();
            if t.is_empty() || t == "[]" || t == "None" || t == "null" {
                Ok(Vec::new())
            } else if t.starts_with('[') {
                // LLM sometimes sends array as JSON-encoded string, e.g. "[\"-c\", \"date\"]"
                let parsed: Vec<String> =
                    serde_json::from_str::<Vec<String>>(t).unwrap_or_else(|_| {
                        serde_json::from_str::<Vec<serde_json::Value>>(t)
                            .map(|arr| {
                                arr.into_iter()
                                    .map(|x| {
                                        x.as_str().map(|s| s.to_string()).unwrap_or_else(|| {
                                            x.to_string().trim_matches('"').to_string()
                                        })
                                    })
                                    .collect()
                            })
                            .unwrap_or_else(|_| vec![s.clone()])
                    });
                Ok(parsed)
            } else {
                Ok(vec![s])
            }
        }
        serde_json::Value::Array(arr) => Ok(arr
            .into_iter()
            .filter_map(|x| {
                x.as_str()
                    .map(|s| s.to_string())
                    .or_else(|| Some(x.to_string()))
            })
            .collect()),
        serde_json::Value::Null => Ok(Vec::new()),
        _ => Ok(Vec::new()),
    }
}

#[derive(Debug, Deserialize, schemars::JsonSchema)]
pub struct ExecuteCommandRequest {
    pub command: String,
    #[serde(default, deserialize_with = "deserialize_args")]
    #[schemars(default)]
    pub args: Vec<String>,
    pub timeout: Option<u64>,
    pub truncate_limit: Option<u64>,
    #[serde(default)]
    pub cwd: Option<String>,
    #[serde(default, rename = "rootId")]
    pub root_id: Option<String>,
}

/// Background-process parameters (task-241, PLAN-0763 follow-up).
///
/// Deliberately a separate type from [`ExecuteCommandRequest`]: `truncate_limit` sizes the
/// **inline wire preview** of a *foreground* result, while this tool returns no output at all —
/// only a `jobId`. Advertising the parameter here told callers it did something while the handler
/// dropped it. Background output is retained on disk per stream and read back page-wise through
/// `read_command_output`, which reports `truncated` once the 1 MiB retention cap was hit; there is
/// no per-call knob on that path, so the field must not be advertised.
#[derive(Debug, Deserialize, schemars::JsonSchema)]
pub struct StartBackgroundProcessRequest {
    pub command: String,
    #[serde(default, deserialize_with = "deserialize_args")]
    #[schemars(default)]
    pub args: Vec<String>,
    pub timeout: Option<u64>,
    #[serde(default)]
    pub cwd: Option<String>,
    #[serde(default, rename = "rootId")]
    pub root_id: Option<String>,
}

#[derive(Debug, Deserialize, schemars::JsonSchema)]
pub struct ReadCommandOutputRequest {
    pub artifact_id: String,
    /// PLAN-0381 T2.2：stdout（缺省）或 stderr——不把 stderr 默默并入 stdout。
    pub stream: Option<String>,
    pub offset: Option<usize>,
    pub limit: Option<usize>,
}

#[derive(Debug, Deserialize, schemars::JsonSchema)]
pub struct GetFileInfoRequest {
    pub path: String,
    /// task-2089: declared root that owns `path`. An omitted value uses the
    /// trusted Run working-root header and otherwise fails closed.
    #[serde(default, rename = "rootId")]
    pub root_id: Option<String>,
}

/// Background-process tool parameter: the caller-facing key is `jobId`
/// (PLAN-0317 T1.2); it is the opaque id returned by
/// `start_background_process`, not a process id.
#[derive(Debug, Deserialize, schemars::JsonSchema)]
pub struct JobIdRequest {
    #[serde(rename = "jobId")]
    pub job_id: String,
}

#[derive(Debug, Deserialize, schemars::JsonSchema)]
pub struct WatchDirectoryRequest {
    pub path: String,
    #[serde(default, rename = "rootId")]
    pub root_id: Option<String>,
}

#[derive(Debug, Deserialize, schemars::JsonSchema)]
pub struct EditFileRequest {
    pub file_path: String,
    pub old_string: String,
    pub new_string: String,
    pub replace_all: Option<bool>,
    /// Optional hex SHA-256 of the whole pre-edit file. A mismatch is
    /// `FILE_CONFLICT` and the file is not edited.
    #[serde(default, rename = "expectedSha256")]
    pub expected_sha256: Option<String>,
    #[serde(default, rename = "rootId")]
    pub root_id: Option<String>,
}

#[derive(Debug, Clone, Deserialize, Serialize, schemars::JsonSchema)]
pub struct ApplyPatchRequest {
    pub patches: Vec<ApplyPatchEntry>,
    #[serde(default, rename = "rootId")]
    pub root_id: Option<String>,
}

#[derive(Debug, Clone, Deserialize, Serialize, schemars::JsonSchema)]
pub struct ApplyPatchEntry {
    pub path: String,
    #[serde(rename = "expectedHash")]
    pub expected_hash: String,
    pub hunks: Vec<ApplyPatchHunk>,
}

#[derive(Debug, Clone, Deserialize, Serialize, schemars::JsonSchema)]
pub struct ApplyPatchHunk {
    pub before: String,
    pub after: String,
}

#[derive(Debug, Clone, Deserialize, Serialize, schemars::JsonSchema)]
#[serde(rename_all = "camelCase")]
pub struct ApplyPatchResult {
    pub changed: Vec<String>,
    pub diff: String,
    pub new_hashes: std::collections::HashMap<String, String>,
}

#[derive(Debug, Deserialize, schemars::JsonSchema)]
pub struct DeleteFileRequest {
    pub path: String,
    #[serde(default, rename = "rootId")]
    pub root_id: Option<String>,
}

#[derive(Debug, Deserialize, schemars::JsonSchema)]
pub struct DeleteDirectoryRequest {
    pub path: String,
    pub recursive: Option<bool>,
    #[serde(default, rename = "rootId")]
    pub root_id: Option<String>,
}

#[derive(Debug, Deserialize, schemars::JsonSchema)]
pub struct MoveFileRequest {
    pub from: String,
    pub to: String,
    #[serde(default, rename = "rootId")]
    pub root_id: Option<String>,
}

#[derive(Debug, Deserialize, schemars::JsonSchema)]
pub struct CopyFileRequest {
    pub from: String,
    pub to: String,
    #[serde(default, rename = "rootId")]
    pub root_id: Option<String>,
}

#[derive(Debug, Deserialize, schemars::JsonSchema)]
pub struct MkdirRequest {
    pub path: String,
    #[serde(default, rename = "rootId")]
    pub root_id: Option<String>,
}

#[derive(Debug, Deserialize, schemars::JsonSchema)]
pub struct ExtractPdfTextRequest {
    pub path: String,
    #[serde(default, rename = "rootId")]
    pub root_id: Option<String>,
}

#[derive(Debug, Deserialize, schemars::JsonSchema)]
pub struct ReadFileRangeRequest {
    pub path: String,
    pub offset: Option<usize>,
    pub limit: Option<usize>,
    /// task-2089: declared root that owns `path`. An omitted value uses the
    /// trusted Run working-root header and otherwise fails closed.
    #[serde(default, rename = "rootId")]
    pub root_id: Option<String>,
}

#[derive(Debug, Deserialize, schemars::JsonSchema)]
pub struct WebFetchRequest {
    pub url: String,
    pub format: Option<String>,
    pub timeout: Option<u64>,
}

#[derive(Debug, Deserialize, schemars::JsonSchema)]
pub struct BrowserNavigateRequest {
    pub url: String,
}

#[derive(Debug, Deserialize, schemars::JsonSchema)]
pub struct BrowserClickRequest {
    /// A ref emitted by `browser_snapshot` (e.g. `r3`) or a CSS selector.
    pub target: String,
}

#[derive(Debug, Deserialize, schemars::JsonSchema)]
pub struct TerminalStartRequest {
    pub command: String,
    #[serde(default)]
    pub args: Vec<String>,
    /// Optional assertion of the ChatRun that owns this sandbox. The trusted
    /// `x-chat-run-id` header is authoritative; this field may only agree.
    #[serde(default, rename = "runId")]
    pub run_id: Option<String>,
    #[serde(default)]
    pub rows: Option<u16>,
    #[serde(default)]
    pub cols: Option<u16>,
}

#[derive(Debug, Deserialize, schemars::JsonSchema)]
pub struct TerminalWriteRequest {
    #[serde(rename = "terminalId")]
    pub terminal_id: String,
    pub data: String,
}

#[derive(Debug, Deserialize, schemars::JsonSchema)]
pub struct TerminalReadRequest {
    #[serde(rename = "terminalId")]
    pub terminal_id: String,
    #[serde(default)]
    pub limit: Option<usize>,
    /// Bounded wait for new output. The read never parks a tool call
    /// indefinitely; an empty result means "no output within this window".
    #[serde(default, rename = "waitMs")]
    pub wait_ms: Option<u64>,
}

#[derive(Debug, Deserialize, schemars::JsonSchema)]
pub struct TerminalResizeRequest {
    #[serde(rename = "terminalId")]
    pub terminal_id: String,
    pub rows: u16,
    pub cols: u16,
}

#[derive(Debug, Deserialize, schemars::JsonSchema)]
pub struct TerminalCloseRequest {
    #[serde(rename = "terminalId")]
    pub terminal_id: String,
}

#[derive(Debug, Deserialize, schemars::JsonSchema)]
pub struct TerminalWaitRequest {
    #[serde(rename = "terminalId")]
    pub terminal_id: String,
    #[serde(default, rename = "timeoutMs")]
    pub timeout_ms: Option<u64>,
}

pub(super) fn terminal_run_id_with(
    correlation: &tool_timeout::Correlation,
    body_run_id: Option<&str>,
) -> Result<String, String> {
    let header_run_id = correlation
        .run_id
        .as_deref()
        .map(str::trim)
        .filter(|run_id| !run_id.is_empty())
        .ok_or_else(|| {
            "TERMINAL_RUN_ID_REQUIRED: terminal tools require the trusted x-chat-run-id header"
                .to_string()
        })?;
    if let Some(body_run_id) = body_run_id
        .map(str::trim)
        .filter(|run_id| !run_id.is_empty())
        && body_run_id != header_run_id
    {
        return Err(format!(
            "TERMINAL_RUN_ID_MISMATCH: body runId={body_run_id} does not match x-chat-run-id={header_run_id}"
        ));
    }
    Ok(header_run_id.to_string())
}

pub(super) fn trusted_terminal_run_id() -> Result<String, String> {
    terminal_run_id_with(&tool_timeout::current_correlation(), None)
}

pub(super) fn execution_cwd(
    boundary: &fs::RootBoundary,
    cwd: Option<&str>,
) -> Result<String, String> {
    let raw = cwd.map(str::trim).filter(|value| !value.is_empty());
    let candidate = match raw {
        None => boundary.host_path.clone(),
        Some(value) => {
            if value.split(['/', '\\']).any(|segment| segment == "..") {
                return Err("CWD_INVALID: parent traversal is not allowed".to_string());
            }
            let path = std::path::Path::new(value);
            if path.is_absolute() {
                path.to_path_buf()
            } else {
                boundary.host_path.join(path)
            }
        }
    };
    let canonical = candidate
        .canonicalize()
        .map_err(|error| format!("CWD_INVALID: {}", error.kind()))?;
    if !canonical.is_dir() {
        return Err("CWD_INVALID: cwd is not a directory".to_string());
    }
    let canonical_text = canonical.to_string_lossy();
    let boundary_text = boundary.host_path.to_string_lossy();
    let normalized_cwd = xihe_runtime::call_scope::normalize_path(&canonical_text)
        .map_err(|error| format!("CWD_INVALID: {error}"))?;
    let normalized_root = xihe_runtime::call_scope::normalize_path(&boundary_text)
        .map_err(|error| format!("CWD_INVALID: {error}"))?;
    if !xihe_runtime::call_scope::path_within(&normalized_cwd, &normalized_root) {
        return Err(format!(
            "CWD_OUTSIDE_ROOT: cwd must remain inside rootId={}",
            boundary.root_id
        ));
    }
    Ok(canonical.to_string_lossy().into_owned())
}
