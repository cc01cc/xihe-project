use axum::body::{Body, to_bytes};
use axum::{
    Json,
    extract::{Path, Query, State},
    http::StatusCode,
};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::sync::Arc;
use tracing::warn;

// This module is compiled into the **bin** crate (declared in `main.rs`), not the
// `xihe_runtime` lib crate, so the event-key SSOT is reached by crate name —
// `crate::event_keys` would not resolve here.
use crate::AppState;
use xihe_runtime::{error::RuntimeError, fs};

mod event_spool;

pub(crate) use event_spool::{
    report_workspace_event_attributed, report_workspace_snapshot_required,
    start_workspace_event_spool,
};

#[cfg(test)]
mod event_contract_tests;

/// PLAN-274 Decision 11: per-workspace fail-closed gate. Mutations must not
/// proceed when the Registry/Manager cross-map diverges for this workspace.
async fn ensure_workspace_consistent(
    app: &AppState,
    ws_id: &str,
) -> Result<(), (StatusCode, Json<Value>)> {
    let issues = app.registry.check_workspace_consistency(ws_id).await;
    if issues.is_empty() {
        return Ok(());
    }
    Err(problem(
        StatusCode::CONFLICT,
        "WORKSPACE_STATE_CONFLICT",
        &format!("workspace cross-map inconsistency: {}", issues.join("; ")),
    ))
}

// ---- Request / Response types ----

#[derive(Serialize, Deserialize)]
pub struct ReadFileRestRequest {
    pub path: String,
    pub max_bytes: Option<usize>,
    /// Declared root that owns `path`. Required on every root-routed request.
    #[serde(default, rename = "rootId")]
    pub root_id: Option<String>,
}

/// PLAN-0639 D39-5: shared REST wire shape for single-path file endpoints
/// (list / delete / mkdir / stat). `rootId` is required.
/// task-77: request body for `POST .../files/search`.
///
/// `query` is a case-insensitive substring on the entry NAME. There is
/// deliberately no glob parameter: glob has its own endpoint (`glob_files` /
/// the Agent `glob` tool), and mixing the two would leave callers guessing
/// which to use.
#[derive(Debug, Deserialize)]
pub struct SearchFilesRequest {
    pub query: String,
    #[serde(default)]
    pub path: Option<String>,
    #[serde(default)]
    pub limit: Option<usize>,
    #[serde(default, rename = "rootId")]
    pub root_id: Option<String>,
}

#[derive(Debug, Deserialize)]
pub struct RootFileRequest {
    pub path: String,
    #[serde(default, rename = "rootId")]
    pub root_id: Option<String>,
}

/// PLAN-0639 D39-5: write-binary carries `rootId` in the query string — the
/// request body is the raw file payload.
#[derive(Debug, Deserialize)]
pub struct WriteBinaryQuery {
    #[serde(default, rename = "rootId")]
    pub root_id: Option<String>,
}

/// PLAN-0639 D39-5 先定根、再解析: resolve the declared-root boundary for one
/// file request and hand it to the executor (which owns the executable-surface
/// policy, task-958).
///
/// A request without `rootId` fails closed with `ROOT_ID_REQUIRED`. A
/// `rootId` is resolved against the declared roots and unknown ids fail closed
/// (`400`, via `fs::select_root_boundary`).
/// * task-958/task-979 (R50/R54/R55): there is no read/write split at this
///   layer. The mode matrix lives one layer down
///   (`WorkspaceExecutionRouter::declared_root_operation_support`):
///   `windows-host` serves reads and writes from any declared root and
///   `windows-mxc` does too (policy grants every root, worker routes by
///   `rootId`), while `docker` fails closed with `PER_ROOT_READ_UNSUPPORTED` /
///   `PER_ROOT_EXECUTION_UNSUPPORTED` rather than silently being served from
///   the primary root (D39-5: serving the wrong root would be a boundary lie).
async fn resolve_request_root(
    app: &AppState,
    ws_id: &str,
    root_id: Option<&str>,
) -> Result<fs::RootBoundary, (StatusCode, Json<Value>)> {
    let root_id = root_id
        .map(str::trim)
        .filter(|value| !value.is_empty())
        .ok_or_else(|| {
            problem(
                StatusCode::BAD_REQUEST,
                "ROOT_ID_REQUIRED",
                "rootId is required",
            )
        })?;
    let _instance = app.registry.get(ws_id).await.ok_or_else(|| {
        problem(
            StatusCode::NOT_FOUND,
            "WORKSPACE_NOT_FOUND",
            "workspace is not materialized in this runtime",
        )
    })?;
    let roots = app
        .workspace_ensurer
        .declared_roots(ws_id)
        .await
        .map_err(map_error)?
        .paths();
    fs::select_root_boundary(&roots, root_id).map_err(map_error)
}

/// PLAN-0639 M7 (VM12): a routed read hit a mode that cannot address the declared
/// root (docker/MXC container-path mapping). Fail closed with the same 501 shape
/// as the write gate instead of letting it surface as a generic 500.
fn per_root_read_unsupported(
    workspace_id: &str,
    boundary: &fs::RootBoundary,
    error: &RuntimeError,
) -> (StatusCode, Json<Value>) {
    let root_id = boundary.root_id.as_str();
    let reason = match error {
        RuntimeError::Unsupported { reason, .. } => reason.as_str(),
        _ => "PER_ROOT_READ_UNSUPPORTED",
    };
    warn!(
        "declared-root read not routed workspaceId={} rootId={} reason={}",
        workspace_id, root_id, reason
    );
    problem(
        StatusCode::NOT_IMPLEMENTED,
        "PER_ROOT_READ_UNSUPPORTED",
        &format!("declared root {root_id:?} cannot be served in this runtime build: {reason}"),
    )
}

/// task-958: a declared-root write reached a mode that cannot address the
/// root (docker/MXC have no per-root mount mapping). Same 501 shape as the
/// read gate, with the wire code the REST consumers already handle.
fn per_root_write_unsupported(
    workspace_id: &str,
    boundary: &fs::RootBoundary,
    error: &RuntimeError,
) -> (StatusCode, Json<Value>) {
    let root_id = boundary.root_id.as_str();
    let reason = match error {
        RuntimeError::Unsupported { reason, .. } => reason.as_str(),
        _ => "PER_ROOT_WRITE_UNSUPPORTED",
    };
    warn!(
        "declared-root write not routed workspaceId={} rootId={} reason={}",
        workspace_id, root_id, reason
    );
    problem(
        StatusCode::NOT_IMPLEMENTED,
        "PER_ROOT_EXECUTION_UNSUPPORTED",
        &format!("declared root {root_id:?} cannot be written in this execution mode: {reason}"),
    )
}

/// PLAN-0639 D39-5 再解析: authoritative two-stage validation of the request
/// path against its declared root boundary, before the executor dispatch.
/// `FileNotFound` is absence, not a guard failure — the executor owns
/// `found:false` / 404 semantics, so preflight lets it through unchanged.
fn preflight_read_path(
    path: &str,
    boundary: &fs::RootBoundary,
) -> Result<(), (StatusCode, Json<Value>)> {
    match fs::resolve_read_path_for_root(
        path,
        &boundary.host_path.to_string_lossy(),
        &boundary.root_id,
    ) {
        Ok(_) | Err(RuntimeError::FileNotFound(_)) => Ok(()),
        Err(error) => Err(map_error(error)),
    }
}

/// Write-side variant of [`preflight_read_path`].
fn preflight_write_path(
    path: &str,
    boundary: &fs::RootBoundary,
) -> Result<(), (StatusCode, Json<Value>)> {
    fs::resolve_write_path_for_root(
        path,
        &boundary.host_path.to_string_lossy(),
        &boundary.root_id,
    )
    .map(|_| ())
    .map_err(map_error)
}

#[derive(Serialize, Deserialize)]
pub struct ReadFileResult {
    /// PLAN-0427: false when the path resolves to no content (missing file or
    /// unmaterialized root) — a self-describing success, not an HTTP error.
    #[serde(default = "found_default")]
    pub found: bool,
    pub content: String,
    pub truncated: bool,
}

fn found_default() -> bool {
    // Deserialize compatibility for pre-0427 payloads: content-bearing bodies
    // are treated as found; empty bodies default via explicit set in tests.
    true
}

// ---- Error mapping ----

fn problem(status: StatusCode, code: &str, detail: &str) -> (StatusCode, Json<Value>) {
    (
        status,
        Json(serde_json::json!({
            "type": format!("https://xihe.dev/problems/{}", code.to_ascii_lowercase()),
            "title": status.canonical_reason().unwrap_or("Request failed"),
            "status": status.as_u16(),
            "code": code,
            "detail": detail,
            "requestId": xihe_runtime::request_id::current(),
        })),
    )
}

fn serde_map_error(e: serde_json::Error) -> (StatusCode, Json<Value>) {
    problem(
        StatusCode::BAD_GATEWAY,
        "EXECUTOR_RESPONSE_INVALID",
        &format!("executor response deserialization failed: {e}"),
    )
}

pub(crate) fn map_error(e: RuntimeError) -> (StatusCode, Json<Value>) {
    let status = match &e {
        RuntimeError::PathTraversal { .. } | RuntimeError::SymlinkEscape { .. } => {
            StatusCode::FORBIDDEN
        }
        RuntimeError::FileNotFound(_) => StatusCode::NOT_FOUND,
        RuntimeError::WorkspaceNotFound(_) => StatusCode::NOT_FOUND,
        RuntimeError::ExecutionSpecNotFound(_) | RuntimeError::McpSessionUnavailable { .. } => {
            StatusCode::NOT_FOUND
        }
        RuntimeError::ExecutionSpecUnavailable { .. }
        | RuntimeError::WorkspaceMaterializationFailed { .. }
        | RuntimeError::McpSessionFailed { .. }
        | RuntimeError::McpExecutableNotFound { .. }
        | RuntimeError::Docker(_) => StatusCode::SERVICE_UNAVAILABLE,
        RuntimeError::InvalidExecutionSpec { .. } => StatusCode::UNPROCESSABLE_ENTITY,
        RuntimeError::PayloadTooLarge { .. } => StatusCode::PAYLOAD_TOO_LARGE,
        RuntimeError::PartialRollbackFailed { .. } => StatusCode::CONFLICT,
        RuntimeError::FileConflict { .. } => StatusCode::CONFLICT,
        RuntimeError::InvalidPath(_) => StatusCode::BAD_REQUEST,
        RuntimeError::Io(_) => StatusCode::INTERNAL_SERVER_ERROR,
        _ => StatusCode::INTERNAL_SERVER_ERROR,
    };
    let code = match status {
        StatusCode::FORBIDDEN => "FORBIDDEN",
        StatusCode::NOT_FOUND => "FILE_NOT_FOUND",
        StatusCode::BAD_REQUEST => "INVALID_REQUEST",
        StatusCode::PAYLOAD_TOO_LARGE => "PAYLOAD_TOO_LARGE",
        StatusCode::CONFLICT if matches!(e, RuntimeError::PartialRollbackFailed { .. }) => {
            "PARTIAL_ROLLBACK_FAILED"
        }
        StatusCode::CONFLICT if matches!(e, RuntimeError::FileConflict { .. }) => "FILE_CONFLICT",
        _ => "RUNTIME_ERROR",
    };
    problem(status, code, "Runtime file operation failed")
}

// ---- Handlers ----

pub async fn handle_read_file(
    State(app): State<Arc<AppState>>,
    Path(ws_id): Path<String>,
    Json(req): Json<ReadFileRestRequest>,
) -> Result<Json<ReadFileResult>, (StatusCode, Json<Value>)> {
    // PLAN-0345 T2.3 (decision #12): reads go through the Sandbox executor
    // router like MCP tools, closing the read-side executor-bypass. The
    // response shape is unchanged for REST consumers.
    app.ensure_workspace(&ws_id).await.map_err(map_error)?;
    ensure_workspace_consistent(&app, &ws_id).await?;
    // task-2089: rootId is required and selects the declared root boundary;
    // the per-root two-stage check runs here, authoritatively, before dispatch.
    let boundary = resolve_request_root(&app, &ws_id, req.root_id.as_deref()).await?;
    preflight_read_path(&req.path, &boundary)?;
    // PLAN-0427 T2.1: absence is a domain fact, not an error — FileNotFound
    // (ENOENT classified in fs::resolve_canonical) answers 200 {found:false}.
    // Real traversal still fails via map_error below (403), and workspace
    // absence was already intercepted by ensure_workspace (404).
    let mut content = match app
        .router
        .read_file_in_root(&ws_id, &boundary, &req.path)
        .await
    {
        Ok(content) => content,
        Err(error @ RuntimeError::Unsupported { .. }) => {
            return Err(per_root_read_unsupported(&ws_id, &boundary, &error));
        }
        Err(RuntimeError::FileNotFound(_)) => {
            return Ok(Json(ReadFileResult {
                found: false,
                content: String::new(),
                truncated: false,
            }));
        }
        Err(e) => return Err(map_error(e)),
    };
    let truncated = if let Some(max) = req.max_bytes {
        if content.len() > max {
            content.truncate(max);
            true
        } else {
            false
        }
    } else {
        false
    };
    Ok(Json(ReadFileResult {
        found: true,
        content,
        truncated,
    }))
}

pub async fn handle_write_binary(
    State(app): State<Arc<AppState>>,
    Path((ws_id, raw_path)): Path<(String, String)>,
    Query(query): Query<WriteBinaryQuery>,
    body: Body,
) -> Result<Json<Value>, (StatusCode, Json<Value>)> {
    let path = percent_encoding::percent_decode_str(&raw_path)
        .decode_utf8()
        .map_err(|_| {
            (
                StatusCode::BAD_REQUEST,
                Json(serde_json::json!({
                    "type": "https://xihe.dev/problems/invalid-request",
                    "title": "Bad Request",
                    "status": 400,
                    "code": "INVALID_REQUEST",
                    "detail": "Invalid file path",
                    "requestId": xihe_runtime::request_id::current(),
                })),
            )
        })?;
    app.ensure_workspace(&ws_id).await.map_err(map_error)?;
    ensure_workspace_consistent(&app, &ws_id).await?;
    // PLAN-0639 D39-5: declared-root boundary + authoritative write preflight.
    let boundary = resolve_request_root(&app, &ws_id, query.root_id.as_deref()).await?;
    preflight_write_path(&path, &boundary)?;
    let body = to_bytes(
        body,
        xihe_runtime::executor::FILE_OPERATION_MAX_PAYLOAD_BYTES + 1,
    )
    .await
    .map_err(|_| {
        map_error(RuntimeError::PayloadTooLarge {
            actual: xihe_runtime::executor::FILE_OPERATION_MAX_PAYLOAD_BYTES + 1,
            limit: xihe_runtime::executor::FILE_OPERATION_MAX_PAYLOAD_BYTES,
        })
    })?;
    let msg = app
        .router
        .write_file_binary_in_root(&ws_id, &boundary, &path, &body)
        .await
        .map_err(|error| match error {
            error @ RuntimeError::Unsupported { .. } => {
                per_root_write_unsupported(&ws_id, &boundary, &error)
            }
            other => map_error(other),
        })?;
    Ok(Json(serde_json::json!({ "message": msg })))
}

pub async fn handle_list_directory(
    State(app): State<Arc<AppState>>,
    Path(ws_id): Path<String>,
    Json(req): Json<RootFileRequest>,
) -> Result<Json<fs::DirectoryListing>, (StatusCode, Json<Value>)> {
    // PLAN-0345 T2.3: router.list_directory (executor oneshot), same shape.
    app.ensure_workspace(&ws_id).await.map_err(map_error)?;
    ensure_workspace_consistent(&app, &ws_id).await?;
    // PLAN-0639 D39-5: declared-root boundary + authoritative read preflight.
    let boundary = resolve_request_root(&app, &ws_id, req.root_id.as_deref()).await?;
    preflight_read_path(&req.path, &boundary)?;
    let val = app
        .router
        .list_directory_in_root(&ws_id, &boundary, &req.path)
        .await
        .map_err(|error| match error {
            error @ RuntimeError::Unsupported { .. } => {
                per_root_read_unsupported(&ws_id, &boundary, &error)
            }
            other => map_error(other),
        })?;
    let entries: Vec<fs::FileInfo> =
        serde_json::from_value(val.get("entries").cloned().unwrap_or(val))
            .map_err(serde_map_error)?;
    Ok(Json(fs::DirectoryListing { entries }))
}

pub async fn handle_delete_file(
    State(app): State<Arc<AppState>>,
    Path(ws_id): Path<String>,
    Json(req): Json<RootFileRequest>,
) -> Result<Json<Value>, (StatusCode, Json<Value>)> {
    // PLAN-274 §3.2: mutations share the Sandbox executor with MCP tools.
    app.ensure_workspace(&ws_id).await.map_err(map_error)?;
    ensure_workspace_consistent(&app, &ws_id).await?;
    // PLAN-0639 D39-5: declared-root boundary + authoritative read preflight.
    let boundary = resolve_request_root(&app, &ws_id, req.root_id.as_deref()).await?;
    preflight_read_path(&req.path, &boundary)?;
    let msg = app
        .router
        .delete_file_in_root(&ws_id, &boundary, &req.path)
        .await
        .map_err(|error| match error {
            error @ RuntimeError::Unsupported { .. } => {
                per_root_write_unsupported(&ws_id, &boundary, &error)
            }
            other => map_error(other),
        })?;
    Ok(Json(serde_json::json!({ "message": msg })))
}

pub async fn handle_mkdir(
    State(app): State<Arc<AppState>>,
    Path(ws_id): Path<String>,
    Json(req): Json<RootFileRequest>,
) -> Result<Json<Value>, (StatusCode, Json<Value>)> {
    // PLAN-274 §3.2: mutations share the Sandbox executor with MCP tools.
    app.ensure_workspace(&ws_id).await.map_err(map_error)?;
    ensure_workspace_consistent(&app, &ws_id).await?;
    // PLAN-0639 D39-5: declared-root boundary + authoritative write preflight.
    let boundary = resolve_request_root(&app, &ws_id, req.root_id.as_deref()).await?;
    preflight_write_path(&req.path, &boundary)?;
    let msg = app
        .router
        .mkdir_in_root(&ws_id, &boundary, &req.path)
        .await
        .map_err(|error| match error {
            error @ RuntimeError::Unsupported { .. } => {
                per_root_write_unsupported(&ws_id, &boundary, &error)
            }
            other => map_error(other),
        })?;
    Ok(Json(serde_json::json!({ "message": msg })))
}

pub async fn handle_stat(
    State(app): State<Arc<AppState>>,
    Path(ws_id): Path<String>,
    Json(req): Json<RootFileRequest>,
) -> Result<Json<fs::FileInfo>, (StatusCode, Json<Value>)> {
    // PLAN-0345 T2.3: router.get_file_info (executor oneshot), same shape.
    app.ensure_workspace(&ws_id).await.map_err(map_error)?;
    ensure_workspace_consistent(&app, &ws_id).await?;
    // PLAN-0639 D39-5: declared-root boundary + authoritative read preflight.
    let boundary = resolve_request_root(&app, &ws_id, req.root_id.as_deref()).await?;
    preflight_read_path(&req.path, &boundary)?;
    let val = app
        .router
        .get_file_info_in_root(&ws_id, &boundary, &req.path)
        .await
        .map_err(|error| match error {
            error @ RuntimeError::Unsupported { .. } => {
                per_root_read_unsupported(&ws_id, &boundary, &error)
            }
            other => map_error(other),
        })?;
    let info: fs::FileInfo = serde_json::from_value(val).map_err(serde_map_error)?;
    Ok(Json(info))
}

/// task-77: one-shot filename search over a workspace subtree.
///
/// Runs the traversal on the Runtime host (same as `glob` / `grep`, which have
/// no file-service socket branch either), so the search sees the host-resolved
/// root boundary rather than a container view. The traversal itself lives in
/// `fs::search_files` and reuses the `ignore` walker, so `.gitignore` semantics
/// are identical to the Agent `glob` tool.
pub async fn handle_search_files(
    State(app): State<Arc<AppState>>,
    Path(ws_id): Path<String>,
    Json(req): Json<SearchFilesRequest>,
) -> Result<Json<fs::FileSearchResult>, (StatusCode, Json<Value>)> {
    app.ensure_workspace(&ws_id).await.map_err(map_error)?;
    ensure_workspace_consistent(&app, &ws_id).await?;
    // PLAN-0639 D39-5: declared-root boundary + authoritative read preflight.
    let boundary = resolve_request_root(&app, &ws_id, req.root_id.as_deref()).await?;
    let path = req.path.as_deref().unwrap_or(".");
    preflight_read_path(path, &boundary)?;
    // A filename search walks a whole subtree. Blocking the async runtime for
    // a multi-hundred-ms traversal would stall unrelated requests, so it runs
    // on a blocking thread.
    let host_path = boundary.host_path.to_string_lossy().to_string();
    let query = req.query;
    let limit = req.limit;
    let path_owned = path.to_string();
    let result = tokio::task::spawn_blocking(move || {
        fs::search_files(&query, &path_owned, &host_path, limit)
    })
    .await
    .map_err(|error| RuntimeError::Command(format!("search task: {error}")))
    .map_err(map_error)?
    .map_err(map_error)?;
    Ok(Json(result))
}

// ---- Tests ----

#[cfg(test)]
mod tests;
