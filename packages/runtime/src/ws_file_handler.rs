use axum::body::{Body, to_bytes};
use axum::{
    Json,
    extract::{Path, Query, State},
    http::StatusCode,
};
use percent_encoding::{AsciiSet, CONTROLS, utf8_percent_encode};
use serde::{Deserialize, Serialize};
use serde_json::Value;

// This module is compiled into the **bin** crate (declared in `main.rs`), not the
// `xihe_runtime` lib crate, so the event-key SSOT is reached by crate name —
// `crate::event_keys` would not resolve here.
use xihe_runtime::event_keys::{FILE_CHANGED, SNAPSHOT_REQUIRED};
use std::path::{Path as FsPath, PathBuf};
use std::sync::Arc;
use std::sync::OnceLock;
use std::time::Duration;
use tracing::warn;

use crate::AppState;
use xihe_runtime::{error::RuntimeError, fs};

static EVENT_CLIENT: OnceLock<reqwest::Client> = OnceLock::new();
const PATH_SEGMENT_ENCODE_SET: &AsciiSet = &CONTROLS
    .add(b' ')
    .add(b'"')
    .add(b'#')
    .add(b'%')
    .add(b'/')
    .add(b'?')
    .add(b'\\');

/// Best-effort Runtime -> CP notification. File operations stay successful
/// when the event surface is unavailable; UI will recover through snapshot
/// refresh after reconnect or a sequence gap.
///
/// PLAN-0639 M1: `root_id` is the declared root that owns this path (defaults to the
/// workspace id for the legacy single-root shape).
pub(crate) async fn report_workspace_event(
    workspace_id: &str,
    root_id: &str,
    path: &str,
    change_type: &str,
) {
    let normalized_path = path.replace('\\', "/");
    if normalized_path.starts_with('/')
        || normalized_path.contains(':')
        || normalized_path.split('/').any(|part| part == "..")
    {
        warn!(
            "workspace event skipped due to invalid relative path workspaceId={} errorCode=INVALID_WORKSPACE_PATH",
            workspace_id
        );
        return;
    }
    post_workspace_event(
        workspace_id,
        serde_json::json!({
            "kind": FILE_CHANGED.key,
            "path": normalized_path,
            "changeType": change_type,
            "rootId": root_id,
            "source": "runtime",
        }),
    )
    .await;
}

/// PLAN-0639 M7 (VM14 / D39-5b③): report a file event with deepest-root attribution.
///
/// The workspace watcher is installed on one root (normally the primary one) but a
/// declared root may be **nested** inside it. Emitting such a path as a change of
/// the parent root would (a) route the UI refresh to the wrong tree group and
/// (b) claim files the parent root's slice deliberately excludes (VM13). So the
/// absolute host path is matched against every declared root and the **longest**
/// match wins; the emitted `path` is then relative to that root, which is the
/// only shape CP accepts (`report_workspace_event` validates it as relative).
///
/// `fallback_root` is the watcher's own root, used when no declared root matches
/// (legacy specs where the declared set is synthesized to just the primary root).
pub(crate) async fn report_workspace_event_attributed(
    workspace_id: &str,
    spec_roots: &[(String, PathBuf)],
    fallback_root: (&str, &FsPath),
    absolute_path: &FsPath,
    change_type: &str,
) {
    let target = normalized_host_path(absolute_path);
    let (root_id, relative) = match deepest_declared_root(spec_roots, &target) {
        Some(attributed) => attributed,
        None => {
            let fallback = normalized_host_path(fallback_root.1);
            match path_relative_to(&fallback, &target) {
                Some(relative) => (fallback_root.0.to_string(), relative),
                None => {
                    warn!(
                        "workspace event dropped: no matching declared root workspaceId={} path={}",
                        workspace_id, target
                    );
                    return;
                }
            }
        }
    };
    report_workspace_event(workspace_id, &root_id, &relative, change_type).await;
}

/// PLAN-0639 M7 (VM14): the declared root that owns `target`, i.e. the **deepest**
/// root whose normalized path strictly contains it. `None` when no declared root
/// matches (the caller then falls back to the watcher's own root).
///
/// Pure (no IO, no async) so the attribution rule is unit-testable without a
/// watcher, a workspace or a CP stub.
fn deepest_declared_root(
    spec_roots: &[(String, PathBuf)],
    target: &str,
) -> Option<(String, String)> {
    let mut best: Option<(String, String, usize)> = None;
    for (root_id, root_path) in spec_roots {
        let root = normalized_host_path(root_path);
        let Some(relative) = path_relative_to(&root, target) else {
            continue;
        };
        let depth = root.len();
        if best
            .as_ref()
            .map(|(_, _, current)| depth > *current)
            .unwrap_or(true)
        {
            best = Some((root_id.clone(), relative, depth));
        }
    }
    best.map(|(root_id, relative, _)| (root_id, relative))
}

/// Host path → normalized POSIX form used only for comparisons and for the
/// workspace-relative `path` field (Windows canonicalize emits `\\?\`; the
/// contract never carries host paths).
fn normalized_host_path(path: &FsPath) -> String {
    let raw = path.to_string_lossy();
    let stripped = raw.strip_prefix(r"\\?\").unwrap_or(&raw);
    stripped.replace('\\', "/")
}

/// `target` relative to `root`, or `None` when `target` is not strictly inside
/// `root`. Comparison is case-insensitive (Windows); the returned slice keeps the
/// original casing/separators of `target`.
fn path_relative_to(root: &str, target: &str) -> Option<String> {
    if root.is_empty() || target.len() <= root.len() {
        return None;
    }
    let root_lower = root.to_ascii_lowercase();
    let target_lower = target.to_ascii_lowercase();
    if !target_lower.starts_with(&root_lower) {
        return None;
    }
    let rest = &target[root.len()..];
    let rest = rest.strip_prefix('/')?;
    if rest.is_empty() {
        None
    } else {
        Some(rest.to_string())
    }
}

pub(crate) async fn report_workspace_snapshot_required(workspace_id: &str) {
    post_workspace_event(workspace_id, snapshot_required_payload()).await;
}

fn snapshot_required_payload() -> serde_json::Value {
    serde_json::json!({
        "kind": SNAPSHOT_REQUIRED.key,
        "source": "runtime",
        "reason": "overflow",
    })
}

async fn post_workspace_event(workspace_id: &str, payload: serde_json::Value) {
    let cp_url = std::env::var("XIHE_CP_URL")
        .unwrap_or_else(|_| "http://127.0.0.1:12631".to_string())
        .trim_end_matches('/')
        .to_string();
    let token =
        std::env::var("XIHE_CP_API_TOKEN").unwrap_or_else(|_| "dev-token-not-secure".to_string());
    let client = EVENT_CLIENT.get_or_init(|| {
        reqwest::Client::builder()
            .timeout(Duration::from_secs(2))
            .build()
            .expect("workspace event client should build")
    });
    let result = client
        .post(format!(
            "{cp_url}/internal/v1/runtime/workspaces/{}/events",
            utf8_percent_encode(workspace_id, PATH_SEGMENT_ENCODE_SET)
        ))
        .bearer_auth(token)
        .json(&payload)
        .send()
        .await;
    match result {
        Ok(response) if response.status().is_success() => {}
        Ok(response) => warn!(
            "workspace event publish rejected workspaceId={} status={}",
            workspace_id,
            response.status()
        ),
        Err(error) => warn!(
            "workspace event publish failed workspaceId={} reason={}",
            workspace_id, error
        ),
    }
}

#[cfg(test)]
mod event_contract_tests {
    use super::snapshot_required_payload;
    use super::{deepest_declared_root, normalized_host_path, path_relative_to};
    use std::path::{Path, PathBuf};

    #[test]
    fn overflow_event_uses_reason_not_snapshot_version() {
        let payload = snapshot_required_payload();
        assert_eq!(payload["kind"], "snapshot_required");
        assert_eq!(payload["reason"], "overflow");
        assert!(payload.get("snapshotVersion").is_none());
    }

    fn roots() -> Vec<(String, PathBuf)> {
        vec![
            ("ws-1".to_string(), PathBuf::from("H:/ws/primary")),
            (
                "root-b".to_string(),
                PathBuf::from("H:/ws/primary/vendor/lib"),
            ),
        ]
    }

    /// PLAN-0639 M7 (VM14): an event under the nested declared root is attributed to
    /// that root, and the emitted path is relative to it — not to the primary root.
    #[test]
    fn deepest_declared_root_wins_for_a_nested_path() {
        let attributed =
            deepest_declared_root(&roots(), "H:/ws/primary/vendor/lib/src/a.rs").unwrap();
        assert_eq!(attributed.0, "root-b");
        assert_eq!(attributed.1, "src/a.rs");
    }

    /// A path only under the primary root keeps the primary attribution.
    #[test]
    fn primary_root_keeps_paths_outside_nested_roots() {
        let attributed = deepest_declared_root(&roots(), "H:/ws/primary/src/main.ts").unwrap();
        assert_eq!(attributed.0, "ws-1");
        assert_eq!(attributed.1, "src/main.ts");
    }

    /// Windows canonicalize prefixes `\\?\`; comparison must not depend on it.
    #[test]
    fn normalized_paths_strip_the_windows_extended_prefix() {
        assert_eq!(
            normalized_host_path(Path::new(r"\\?\H:\ws\primary\a.txt")),
            "H:/ws/primary/a.txt"
        );
    }

    /// Sibling-prefix must not be treated as containment (`/a/bc` is not inside `/a/b`).
    #[test]
    fn path_relative_to_requires_a_segment_boundary() {
        assert!(path_relative_to("H:/ws/primary", "H:/ws/primary-b/a.txt").is_none());
        assert_eq!(
            path_relative_to("H:/ws/primary", "H:/ws/primary/a.txt").as_deref(),
            Some("a.txt")
        );
    }

    /// Out-of-tree paths get no attribution, so the caller falls back (and otherwise
    /// drops the event) instead of inventing a root.
    #[test]
    fn unrelated_paths_have_no_declared_root() {
        assert!(deepest_declared_root(&roots(), "H:/elsewhere/a.txt").is_none());
        assert!(deepest_declared_root(&[], "H:/ws/primary/a.txt").is_none());
    }
}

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
    /// PLAN-0639 D39-5: declared root that owns `path`. Absent = primary root
    /// (root[0].id == workspaceId, legacy callers).
    #[serde(default, rename = "rootId")]
    pub root_id: Option<String>,
}

/// PLAN-0639 D39-5: shared REST wire shape for single-path file endpoints
/// (list / delete / mkdir / stat). `rootId` selects the declared root; absent
/// = primary root (legacy callers). These are the REST twins of the MCP tool
/// request structs in `main.rs`, extended with the optional rootId.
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
/// * No `rootId` → primary root: the boundary is the materialized workspace
///   path, no extra spec fetch, byte-identical to pre-0639 behavior.
/// * `rootId` present → declared roots are read from the ExecutionSpec and the
///   requested root selected; unknown ids fail closed (`400`, via
///   `fs::select_root_boundary`).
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
    let instance = app.registry.get(ws_id).await.ok_or_else(|| {
        problem(
            StatusCode::NOT_FOUND,
            "WORKSPACE_NOT_FOUND",
            "workspace is not materialized in this runtime",
        )
    })?;
    let roots = if root_id.is_none() {
        Vec::new()
    } else {
        app.workspace_ensurer
            .declared_roots(ws_id)
            .await
            .map_err(map_error)?
    };
    fs::select_root_boundary(&instance.workspace_path, &roots, root_id).map_err(map_error)
}

/// PLAN-0639 M7 (VM12): a routed read hit a mode that cannot address the declared
/// root (docker/MXC container-path mapping). Fail closed with the same 501 shape
/// as the write gate instead of letting it surface as a generic 500.
fn per_root_read_unsupported(
    workspace_id: &str,
    boundary: &fs::RootBoundary,
    error: &RuntimeError,
) -> (StatusCode, Json<Value>) {
    let root_id = boundary.root_id.as_deref().unwrap_or("");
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
    let root_id = boundary.root_id.as_deref().unwrap_or("");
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
        boundary.root_id.as_deref(),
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
        boundary.root_id.as_deref(),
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
            "requestId": uuid::Uuid::new_v4().to_string(),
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
        | RuntimeError::Docker(_) => StatusCode::SERVICE_UNAVAILABLE,
        RuntimeError::InvalidExecutionSpec { .. } => StatusCode::UNPROCESSABLE_ENTITY,
        RuntimeError::PayloadTooLarge { .. } => StatusCode::PAYLOAD_TOO_LARGE,
        RuntimeError::PartialRollbackFailed { .. } => StatusCode::CONFLICT,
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
    // PLAN-0639 D39-5: rootId (absent = primary root) selects the declared
    // root boundary; the per-root two-stage check runs here, authoritatively,
    // before the executor dispatch.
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
                    "requestId": uuid::Uuid::new_v4().to_string(),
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
mod tests {
    use super::*;
    use crate::AppState;
    use std::sync::Arc;
    use std::sync::atomic::AtomicBool;
    use tempfile::TempDir;
    use tokio::sync::Mutex;
    use tokio::task::JoinHandle;
    use xihe_runtime::executor::WorkspaceExecutionRouter;
    use xihe_runtime::gateway::WorkspaceRegistry;
    use xihe_runtime::hydrate::{ExecutionSpecClient, WorkspaceEnsurer};
    use xihe_runtime::workspace::WorkspaceManager;

    include!("ws_file_handler/tests_handlers.rs");
}
