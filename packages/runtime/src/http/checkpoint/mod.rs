//! checkpoint / git / nested-repo 路由族（自 `main.rs` 原样搬移，task-1262 刀 5）。
//!
//! 含 capture/gc/cleanup、revert preview/execute、blob 读取、workspace git status/diff/log/facts、
//! nested-repo 判定与分类，以及该族的请求类型与 CP 投影函数。函数体零改动。

use std::sync::Arc;

use axum::Json as AxumJson;
use axum::body::Bytes;
use axum::extract::rejection::QueryRejection;
use axum::extract::{Path, Query, RawQuery, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use serde::{Deserialize, Serialize};

use xihe_runtime::checkpoint::{GIT_LOG_DEFAULT_LIMIT, WorkspaceGitFacts};
use xihe_runtime::checkpoint_api::{CaptureFailure, CleanupFailure, GcFailure};
use xihe_runtime::checkpoint_revert_api::{BlobFailure, GitStatusFailure, RestoreFailure};

use crate::AppState;
pub(crate) use xihe_runtime::checkpoint_api::C0_RUN_ID;

#[cfg(test)]
mod routes_tests_a;
#[cfg(test)]
mod routes_tests_b;
#[cfg(test)]
mod support;

/// PLAN-0338: Run-checkpoint slice host API (capture / preview / restore / blob / gc).
///
/// The service lives in `xihe_runtime::checkpoint_api` and
/// `xihe_runtime::checkpoint_revert_api`; these handlers only map its outcomes to
/// the frozen contract (200 / 400 / 404 / 409 / 413 / 503 Problem+JSON).
#[derive(Debug, Deserialize)]
pub(crate) struct CaptureCheckpointRequest {
    #[serde(rename = "runId")]
    run_id: String,
    actor: String,
    #[serde(rename = "callId")]
    call_id: String,
    #[serde(default)]
    abnormal: bool,
    /// Declared root to capture. Required on every Run checkpoint request.
    #[serde(default, rename = "rootId")]
    root_id: Option<String>,
}

pub(crate) fn checkpoint_problem_response(
    status: StatusCode,
    code: &'static str,
    reason: Option<&str>,
    detail: &str,
) -> Response {
    checkpoint_problem_response_with(status, code, reason, detail, serde_json::Map::new())
}

fn root_id_required_response() -> Response {
    checkpoint_problem_response(
        StatusCode::BAD_REQUEST,
        "ROOT_ID_REQUIRED",
        None,
        "rootId is required",
    )
}

/// Single busy token for capture/restore/GC/cleanup contention. The operation
/// is a separate Problem field so callers can retry/back off uniformly.
pub(crate) fn checkpoint_busy_response(operation: &str) -> Response {
    let mut extra = serde_json::Map::new();
    extra.insert("operation".to_string(), serde_json::json!(operation));
    checkpoint_problem_response_with(
        StatusCode::CONFLICT,
        "CHECKPOINT_BUSY",
        Some("STORE_BUSY"),
        "a checkpoint operation currently owns the store/workspace",
        extra,
    )
}

/// Same frozen Problem+JSON shape with additional contract fields (e.g. the
/// unacknowledged type-change paths).
pub(crate) fn checkpoint_problem_response_with(
    status: StatusCode,
    code: &'static str,
    reason: Option<&str>,
    detail: &str,
    extra: serde_json::Map<String, serde_json::Value>,
) -> Response {
    let mut body = serde_json::json!({
        "type": format!("https://xihe.dev/problems/{}", code.to_ascii_lowercase()),
        "title": status.canonical_reason().unwrap_or("Run checkpoint request failed"),
        "status": status.as_u16(),
        "code": code,
        "detail": detail,
        "requestId": xihe_runtime::request_id::current(),
    });
    if let Some(reason) = reason {
        body["reason"] = serde_json::Value::String(reason.to_string());
    }
    if let Some(object) = body.as_object_mut() {
        for (key, value) in extra {
            object.insert(key, value);
        }
    }
    (
        status,
        [(axum::http::header::CONTENT_TYPE, "application/problem+json")],
        AxumJson(body),
    )
        .into_response()
}

/// `POST .../checkpoints/capture` — the single capture point (Run terminal,
/// abnormal re-capture and the C0 baseline). `noChange` responses carry no ref.
///
/// task-2089: `rootId` is required and names the declared root to capture.
/// Missing/blank values fail closed; there is no `workspaceId` fallback.
pub(crate) async fn capture_checkpoint_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
    AxumJson(request): AxumJson<CaptureCheckpointRequest>,
) -> Response {
    app.refresh_checkpoint_work_tree(&ws_id).await;
    let Some(root_id) = request
        .root_id
        .as_deref()
        .map(str::trim)
        .filter(|root_id| !root_id.is_empty())
    else {
        return root_id_required_response();
    };
    match app
        .checkpoints
        .capture_for_root(
            &ws_id,
            root_id,
            &request.run_id,
            &request.actor,
            &request.call_id,
            request.abnormal,
        )
        .await
    {
        Ok(outcome) => AxumJson(outcome).into_response(),
        Err(CaptureFailure::Validation { detail }) => checkpoint_problem_response(
            StatusCode::BAD_REQUEST,
            "CHECKPOINT_INVALID_REQUEST",
            None,
            &detail,
        ),
        Err(CaptureFailure::Unavailable { reason, detail }) => checkpoint_problem_response(
            StatusCode::SERVICE_UNAVAILABLE,
            "CHECKPOINT_UNAVAILABLE",
            Some(reason.as_ref()),
            &detail,
        ),
    }
}

pub(crate) async fn checkpoint_gc_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
) -> Response {
    app.refresh_checkpoint_work_tree(&ws_id).await;
    match app.checkpoints.gc(&ws_id).await {
        Ok(outcome) => AxumJson(outcome).into_response(),
        Err(GcFailure::Validation { detail }) => checkpoint_problem_response(
            StatusCode::BAD_REQUEST,
            "CHECKPOINT_INVALID_REQUEST",
            None,
            &detail,
        ),
        Err(GcFailure::Disabled { detail }) => checkpoint_problem_response(
            StatusCode::CONFLICT,
            "CHECKPOINT_GC_DISABLED",
            Some("STORE_GC_DISABLED"),
            &detail,
        ),
        Err(GcFailure::Unavailable { reason, detail }) => {
            // STORE_BUSY keeps the frozen 409 contract (P2.4 token table);
            // every other GC failure stays 503.
            let status = if reason.as_ref() == "STORE_BUSY" {
                StatusCode::CONFLICT
            } else {
                StatusCode::SERVICE_UNAVAILABLE
            };
            checkpoint_problem_response(
                status,
                "CHECKPOINT_UNAVAILABLE",
                Some(reason.as_ref()),
                &detail,
            )
        }
    }
}

/// `POST .../checkpoints/cleanup` — explicit plan-B cleanup (Runtime side):
/// removes the whole shadow repository of one workspace; a capture or restore
/// in progress answers 409 `CHECKPOINT_BUSY` (no queueing). CP-side projection
/// invalidation and the user confirmation flow are PLAN-0339.
pub(crate) fn checkpoint_cleanup_failure_response(failure: CleanupFailure) -> Response {
    match failure {
        CleanupFailure::Validation { detail } => checkpoint_problem_response(
            StatusCode::BAD_REQUEST,
            "CHECKPOINT_INVALID_REQUEST",
            None,
            &detail,
        ),
        CleanupFailure::Busy => checkpoint_busy_response("cleanup"),
        CleanupFailure::Unavailable { reason, detail } => checkpoint_problem_response(
            StatusCode::SERVICE_UNAVAILABLE,
            "CHECKPOINT_UNAVAILABLE",
            Some(reason.as_ref()),
            &detail,
        ),
    }
}

pub(crate) async fn checkpoint_cleanup_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
    body: Bytes,
) -> Response {
    let request = if body.is_empty() {
        CleanupRequest::default()
    } else {
        match serde_json::from_slice::<CleanupRequest>(&body) {
            Ok(request) => request,
            Err(error) => {
                return checkpoint_problem_response(
                    StatusCode::BAD_REQUEST,
                    "CHECKPOINT_INVALID_REQUEST",
                    None,
                    &format!("invalid cleanup request body: {error}"),
                );
            }
        }
    };
    match app.checkpoints.cleanup(&ws_id, &request.root_ids).await {
        Ok(outcome) => AxumJson(outcome).into_response(),
        Err(failure) => checkpoint_cleanup_failure_response(failure),
    }
}

#[derive(Debug, Default, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
struct CleanupRequest {
    #[serde(default)]
    root_ids: Vec<String>,
}

/// PLAN-0338: restore + slice-blob host API.
///
/// `revert/preview` is read-only; `revert` executes per path after an explicit
/// acknowledgement of every type change and fails fast while another restore
/// runs; `blob` serves one plain-text file from the slice tree; `git-status` is
/// the read-only user-repository status for the dual-diff separation.
pub(crate) fn restore_failure_response(failure: RestoreFailure) -> Response {
    match failure {
        RestoreFailure::NotFound { detail } => checkpoint_problem_response(
            StatusCode::NOT_FOUND,
            "CHECKPOINT_NOT_FOUND",
            None,
            &detail,
        ),
        RestoreFailure::TypeChangesUnacknowledged { paths } => {
            let mut extra = serde_json::Map::new();
            extra.insert("paths".to_string(), serde_json::json!(paths));
            checkpoint_problem_response_with(
                StatusCode::CONFLICT,
                "CHECKPOINT_TYPE_CHANGES_UNACKNOWLEDGED",
                None,
                "type-change paths must be acknowledged from the preview before restoring",
                extra,
            )
        }
        RestoreFailure::RestoreLocked => checkpoint_problem_response(
            StatusCode::CONFLICT,
            "CHECKPOINT_RESTORE_LOCKED",
            None,
            "another checkpoint restore is already running for this workspace",
        ),
        // PLAN-0641 M3 (T4.2): undeclared nested-repo gates. The repo roots travel
        // in `nestedRepos` so a client can list them without parsing prose.
        RestoreFailure::NestedRepoDirty { repos } => {
            let mut extra = serde_json::Map::new();
            extra.insert("nestedRepos".to_string(), serde_json::json!(repos));
            checkpoint_problem_response_with(
                StatusCode::CONFLICT,
                "NESTED_REPO_DIRTY",
                None,
                "undeclared nested repositories have uncommitted changes; commit/stash them or repeat with force=true",
                extra,
            )
        }
        RestoreFailure::NestedReposUnacknowledged { repos } => {
            let mut extra = serde_json::Map::new();
            extra.insert("nestedRepos".to_string(), serde_json::json!(repos));
            checkpoint_problem_response_with(
                StatusCode::CONFLICT,
                "NESTED_REPO_UNCONFIRMED",
                None,
                "head-drifted nested repositories must be acknowledged in acknowledgeNestedRepos",
                extra,
            )
        }
        RestoreFailure::Unavailable { reason, detail } => checkpoint_problem_response(
            StatusCode::SERVICE_UNAVAILABLE,
            "CHECKPOINT_UNAVAILABLE",
            Some(reason.as_ref()),
            &detail,
        ),
    }
}

#[derive(Debug, Deserialize)]
pub(crate) struct RestorePreviewRequest {
    #[serde(rename = "sliceRef")]
    slice_ref: String,
    /// Slice of one explicit declared root.
    #[serde(default, rename = "rootId")]
    root_id: Option<String>,
    /// T2.2 self-only literal path/subtree scope.
    #[serde(default, rename = "pathPrefix")]
    path_prefix: Option<String>,
    /// T2.2 self-only batch literal paths; chunked at 64 by the store.
    #[serde(default)]
    paths: Vec<String>,
}

pub(crate) async fn restore_preview_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
    AxumJson(request): AxumJson<RestorePreviewRequest>,
) -> Response {
    app.refresh_checkpoint_work_tree(&ws_id).await;
    let Some(root_id) = request
        .root_id
        .as_deref()
        .map(str::trim)
        .filter(|root_id| !root_id.is_empty())
    else {
        return root_id_required_response();
    };
    if request.path_prefix.is_some() && !request.paths.is_empty() {
        return checkpoint_problem_response(
            StatusCode::BAD_REQUEST,
            "CHECKPOINT_INVALID_REQUEST",
            None,
            "pathPrefix and paths are mutually exclusive",
        );
    }
    if !request.paths.is_empty() {
        return match app
            .checkpoints
            .restore_preview_for_root_paths(&ws_id, root_id, &request.slice_ref, &request.paths)
            .await
        {
            Ok(outcome) => AxumJson(outcome).into_response(),
            Err(failure) => restore_failure_response(failure),
        };
    }
    match app
        .checkpoints
        .restore_preview_for_root_path(
            &ws_id,
            root_id,
            &request.slice_ref,
            request.path_prefix.as_deref(),
        )
        .await
    {
        Ok(outcome) => AxumJson(outcome).into_response(),
        Err(failure) => restore_failure_response(failure),
    }
}

#[derive(Debug, Deserialize)]
pub(crate) struct RestoreExecuteRequest {
    #[serde(rename = "sliceRef")]
    slice_ref: String,
    #[serde(rename = "acknowledgeTypeChanges", default)]
    acknowledge_type_changes: Vec<String>,
    /// PLAN-0641 M3 (T4.2): dirty undeclared nested repos block unless forced.
    #[serde(default)]
    force: bool,
    /// PLAN-0641 M3 (T4.2): every head-drifted nested repo path must be listed.
    #[serde(rename = "acknowledgeNestedRepos", default)]
    acknowledge_nested_repos: Vec<String>,
    /// Slice of one explicit declared root.
    #[serde(default, rename = "rootId")]
    root_id: Option<String>,
    /// T2.2 self-only literal path/subtree scope.
    #[serde(default, rename = "pathPrefix")]
    path_prefix: Option<String>,
    /// T2.2 self-only batch literal paths; chunked at 64 by the store.
    #[serde(default)]
    paths: Vec<String>,
}

pub(crate) async fn restore_execute_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
    AxumJson(request): AxumJson<RestoreExecuteRequest>,
) -> Response {
    app.refresh_checkpoint_work_tree(&ws_id).await;
    let Some(root_id) = request
        .root_id
        .as_deref()
        .map(str::trim)
        .filter(|root_id| !root_id.is_empty())
    else {
        return root_id_required_response();
    };
    if request.path_prefix.is_some() && !request.paths.is_empty() {
        return checkpoint_problem_response(
            StatusCode::BAD_REQUEST,
            "CHECKPOINT_INVALID_REQUEST",
            None,
            "pathPrefix and paths are mutually exclusive",
        );
    }
    if !request.paths.is_empty() {
        return match app
            .checkpoints
            .restore_execute_for_root_paths(
                &ws_id,
                root_id,
                &request.slice_ref,
                &request.acknowledge_type_changes,
                request.force,
                &request.acknowledge_nested_repos,
                &request.paths,
            )
            .await
        {
            Ok(outcome) => AxumJson(outcome).into_response(),
            Err(failure) => restore_failure_response(failure),
        };
    }
    match app
        .checkpoints
        .restore_execute_for_root_path(
            &ws_id,
            root_id,
            &request.slice_ref,
            &request.acknowledge_type_changes,
            request.force,
            &request.acknowledge_nested_repos,
            request.path_prefix.as_deref(),
        )
        .await
    {
        Ok(outcome) => AxumJson(outcome).into_response(),
        Err(failure) => restore_failure_response(failure),
    }
}

#[derive(Debug, Deserialize)]
pub(crate) struct CheckpointBlobQuery {
    #[serde(rename = "sliceRef")]
    slice_ref: String,
    path: String,
    /// Slice of one explicit declared root.
    #[serde(default, rename = "rootId")]
    root_id: Option<String>,
}

pub(crate) fn blob_failure_response(failure: BlobFailure) -> Response {
    match failure {
        BlobFailure::NotFound { detail } => checkpoint_problem_response(
            StatusCode::NOT_FOUND,
            "CHECKPOINT_NOT_FOUND",
            None,
            &detail,
        ),
        BlobFailure::Invalid { detail } => checkpoint_problem_response(
            StatusCode::BAD_REQUEST,
            "CHECKPOINT_INVALID_REQUEST",
            None,
            &detail,
        ),
        BlobFailure::TooLarge { path, size, max } => {
            let mut extra = serde_json::Map::new();
            extra.insert("path".to_string(), serde_json::json!(path));
            extra.insert("size".to_string(), serde_json::json!(size));
            extra.insert("max".to_string(), serde_json::json!(max));
            checkpoint_problem_response_with(
                StatusCode::PAYLOAD_TOO_LARGE,
                "CHECKPOINT_BLOB_TOO_LARGE",
                None,
                &format!("blob {path} exceeds the {max}-byte preview cap"),
                extra,
            )
        }
        BlobFailure::Unavailable { reason, detail } => checkpoint_problem_response(
            StatusCode::SERVICE_UNAVAILABLE,
            "CHECKPOINT_UNAVAILABLE",
            Some(reason.as_ref()),
            &detail,
        ),
    }
}

pub(crate) async fn checkpoint_blob_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
    query: Result<Query<CheckpointBlobQuery>, QueryRejection>,
) -> Response {
    let Ok(Query(query)) = query else {
        return checkpoint_problem_response(
            StatusCode::BAD_REQUEST,
            "CHECKPOINT_INVALID_REQUEST",
            None,
            "blob query requires sliceRef and path",
        );
    };
    app.refresh_checkpoint_work_tree(&ws_id).await;
    let Some(root_id) = query
        .root_id
        .as_deref()
        .map(str::trim)
        .filter(|root_id| !root_id.is_empty())
    else {
        return root_id_required_response();
    };
    match app
        .checkpoints
        .slice_blob_for_root(&ws_id, root_id, &query.slice_ref, &query.path)
        .await
    {
        Ok(blob) => {
            // Only regular text previews are served: binaries are rejected here so
            // the response is always a valid plain-text document.
            match std::str::from_utf8(&blob.content) {
                Ok(text) if !text.as_bytes().contains(&0) => (
                    StatusCode::OK,
                    [(
                        axum::http::header::CONTENT_TYPE,
                        "text/plain; charset=utf-8",
                    )],
                    text.to_string(),
                )
                    .into_response(),
                _ => checkpoint_problem_response(
                    StatusCode::BAD_REQUEST,
                    "CHECKPOINT_INVALID_REQUEST",
                    None,
                    &format!("blob {} is not valid plain text", blob.path),
                ),
            }
        }
        Err(failure) => blob_failure_response(failure),
    }
}

pub(crate) fn git_status_failure_response(failure: GitStatusFailure) -> Response {
    match failure {
        GitStatusFailure::Validation { detail } => checkpoint_problem_response(
            StatusCode::BAD_REQUEST,
            "CHECKPOINT_INVALID_REQUEST",
            None,
            &detail,
        ),
        GitStatusFailure::Unavailable { reason, detail } => checkpoint_problem_response(
            StatusCode::SERVICE_UNAVAILABLE,
            "CHECKPOINT_UNAVAILABLE",
            Some(reason.as_ref()),
            &detail,
        ),
    }
}

pub(crate) async fn workspace_git_status_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
) -> Response {
    app.refresh_checkpoint_work_tree(&ws_id).await;
    match app.checkpoints.git_status(&ws_id).await {
        Ok(status) => AxumJson(status).into_response(),
        Err(failure) => git_status_failure_response(failure),
    }
}

/// Parse repeated `?path=` values for the read-only G8 git tools (PLAN-0686).
///
/// Repeated keys are the agreed wire shape (no comma-joined list); unknown query
/// keys are rejected so a typo cannot be silently ignored. Validation of each
/// pathspec happens in the checkpoint engine before git runs.
pub(crate) fn parse_git_read_paths(raw: &RawQuery) -> Result<Vec<String>, String> {
    let Some(query) = raw.0.as_deref() else {
        return Ok(Vec::new());
    };
    let mut paths = Vec::new();
    for (key, value) in url::form_urlencoded::parse(query.as_bytes()) {
        match key.as_ref() {
            "path" => paths.push(value.into_owned()),
            other => return Err(format!("unsupported query parameter {other:?}")),
        }
    }
    Ok(paths)
}

pub(crate) async fn workspace_git_diff_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
    raw: RawQuery,
) -> Response {
    let paths = match parse_git_read_paths(&raw) {
        Ok(paths) => paths,
        Err(detail) => {
            return checkpoint_problem_response(
                StatusCode::BAD_REQUEST,
                "CHECKPOINT_INVALID_REQUEST",
                None,
                &detail,
            );
        }
    };
    app.refresh_checkpoint_work_tree(&ws_id).await;
    match app.checkpoints.git_diff(&ws_id, &paths).await {
        Ok(diff) => AxumJson(diff).into_response(),
        Err(failure) => git_status_failure_response(failure),
    }
}

/// Parse the `git_log` query: repeated `?path=`, single `?limit=` (1..=200,
/// default 20) and single optional `?range=A..B`. Unknown keys, repeated
/// non-path keys and non-integer limits are client errors; range/limit bounds
/// are validated in the checkpoint engine before any git process runs.
pub(crate) fn parse_git_log_query(
    raw: &RawQuery,
) -> Result<(Vec<String>, usize, Option<String>), String> {
    let mut paths = Vec::new();
    let mut limit: Option<usize> = None;
    let mut range: Option<String> = None;
    if let Some(query) = raw.0.as_deref() {
        for (key, value) in url::form_urlencoded::parse(query.as_bytes()) {
            match key.as_ref() {
                "path" => paths.push(value.into_owned()),
                "limit" => {
                    if limit.is_some() {
                        return Err("limit must not be repeated".to_string());
                    }
                    let parsed = value.parse::<usize>().map_err(|_| {
                        format!("limit must be an integer, got {:?}", value.as_ref())
                    })?;
                    limit = Some(parsed);
                }
                "range" => {
                    if range.is_some() {
                        return Err("range must not be repeated".to_string());
                    }
                    range = Some(value.into_owned());
                }
                other => return Err(format!("unsupported query parameter {other:?}")),
            }
        }
    }
    Ok((paths, limit.unwrap_or(GIT_LOG_DEFAULT_LIMIT), range))
}

pub(crate) async fn workspace_git_log_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
    raw: RawQuery,
) -> Response {
    let (paths, limit, range) = match parse_git_log_query(&raw) {
        Ok(query) => query,
        Err(detail) => {
            return checkpoint_problem_response(
                StatusCode::BAD_REQUEST,
                "CHECKPOINT_INVALID_REQUEST",
                None,
                &detail,
            );
        }
    };
    app.refresh_checkpoint_work_tree(&ws_id).await;
    match app
        .checkpoints
        .git_log(&ws_id, limit, &paths, range.as_deref())
        .await
    {
        Ok(log) => AxumJson(log).into_response(),
        Err(failure) => git_status_failure_response(failure),
    }
}

/// PLAN-0641 T2.3 (contract F3): discovery response body `{items:[…]}`.
#[derive(serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct NestedReposBody {
    items: Vec<xihe_runtime::nested_repo_kind::NestedRepoItem>,
}

/// T2.3 classify-only request (contract F1 warm path): explicit paths, no staging.
#[derive(serde::Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct ClassifyNestedReposRequest {
    paths: Vec<String>,
}

pub(crate) fn nested_repos_failure_response(
    failure: xihe_runtime::checkpoint::CheckpointError,
) -> Response {
    match failure {
        xihe_runtime::checkpoint::CheckpointError::WorkspaceMissing(path) => {
            checkpoint_problem_response(
                StatusCode::NOT_FOUND,
                "WORKSPACE_NOT_FOUND",
                None,
                &format!("workspace directory is unavailable: {}", path),
            )
        }
        xihe_runtime::checkpoint::CheckpointError::InvalidIdentifier { detail, .. } => {
            checkpoint_problem_response(
                StatusCode::BAD_REQUEST,
                "CHECKPOINT_INVALID_REQUEST",
                None,
                &detail,
            )
        }
        other => checkpoint_problem_response(
            StatusCode::SERVICE_UNAVAILABLE,
            "CHECKPOINT_UNAVAILABLE",
            None,
            &other.to_string(),
        ),
    }
}

/// PLAN-0641 T2.3: cold probe — one throwaway staging pass + bare readdir,
/// five-kind classification. The TTL cache lives CP-side (contract §3).
pub(crate) async fn nested_repos_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
) -> Response {
    app.refresh_checkpoint_work_tree(&ws_id).await;
    match app.checkpoints.detect_nested_repos(&ws_id).await {
        Ok(items) => AxumJson(NestedReposBody { items }).into_response(),
        Err(failure) => nested_repos_failure_response(failure),
    }
}

/// T2.3 classify-only: warm the CP cache from a capture's `nestedRepos`
/// without staging (contract F1 + §3.1).
pub(crate) async fn classify_nested_repos_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
    AxumJson(request): AxumJson<ClassifyNestedReposRequest>,
) -> Response {
    app.refresh_checkpoint_work_tree(&ws_id).await;
    match app
        .checkpoints
        .classify_nested_repos(&ws_id, &request.paths)
    {
        Ok(items) => AxumJson(NestedReposBody { items }).into_response(),
        Err(failure) => nested_repos_failure_response(failure),
    }
}

/// PLAN-0382 T1.1: workspace facts = git half (owned by the checkpoint
/// engine) + execution env half composed here per the frozen value-source
/// table (spec §2.1). `null` env fields mean "unknown, do not guess":
/// host/mxc modes never report a host-absolute `cwd` or a shell layer that
/// does not exist; an unknown mode (never materialized in this Runtime
/// lifetime) reports all three as unknown. `observedAt` is report-time only
/// and never an idempotency key (spec §2.1 double rule).
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct WorkspaceFactsResult {
    #[serde(flatten)]
    git: WorkspaceGitFacts,
    /// Logical in-sandbox cwd; `null` = unknown (host/mxc must not leak a
    /// host-absolute path — §4 model-visible boundary).
    cwd: Option<String>,
    /// Execution-face platform (container OS / Runtime host OS).
    platform: Option<String>,
    /// Tool-exec shell entry; `null` = no shell layer (host direct) or unknown.
    shell: Option<String>,
    /// RFC3339 UTC time this facts response was composed.
    observed_at: String,
}

/// PLAN-0382 T1.1 value-source table (spec §2.1): mode → (cwd, platform, shell).
pub(crate) fn facts_env_half(
    mode: Option<&str>,
) -> (Option<String>, Option<String>, Option<String>) {
    match mode {
        Some("docker") => (
            Some("/workspace".to_string()),
            Some("linux".to_string()),
            Some("xihe-shell".to_string()),
        ),
        Some("windows-host") | Some("windows-mxc") => (
            // Host-absolute cwd is model-invisible (§4) → unknown; platform is
            // the real execution face (no path involved); host direct launch
            // has no shell layer → unknown.
            None,
            Some(std::env::consts::OS.to_string()),
            None,
        ),
        _ => (None, None, None),
    }
}

/// PLAN-0340 L1b: branch + short HEAD (no dirty); PLAN-0382 T1.1 extends the
/// response with execution env facts (cwd/platform/shell/observedAt).
pub(crate) async fn workspace_git_facts_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
) -> Response {
    app.refresh_checkpoint_work_tree(&ws_id).await;
    match app.checkpoints.git_facts(&ws_id).await {
        Ok(git) => {
            let (cwd, platform, shell) =
                facts_env_half(app.router.execution_mode(&ws_id).as_deref());
            AxumJson(WorkspaceFactsResult {
                git,
                cwd,
                platform,
                shell,
                observed_at: chrono::Utc::now().to_rfc3339_opts(chrono::SecondsFormat::Secs, true),
            })
            .into_response()
        }
        Err(failure) => git_status_failure_response(failure),
    }
}

#[cfg(test)]
mod workspace_facts_tests {
    use super::facts_env_half;

    // spec §2.1 value-source table: docker reports the three container facts.
    #[test]
    fn docker_mode_reports_container_facts() {
        let (cwd, platform, shell) = facts_env_half(Some("docker"));
        assert_eq!(cwd.as_deref(), Some("/workspace"));
        assert_eq!(platform.as_deref(), Some("linux"));
        assert_eq!(shell.as_deref(), Some("xihe-shell"));
    }

    // host/mxc: never leak a host-absolute cwd; no shell layer; platform is
    // the real execution face (std::env::consts::OS of this Runtime).
    #[test]
    fn host_modes_never_report_cwd_or_shell() {
        for mode in ["windows-host", "windows-mxc"] {
            let (cwd, platform, shell) = facts_env_half(Some(mode));
            assert_eq!(cwd, None, "{mode} must not report cwd");
            assert_eq!(shell, None, "{mode} has no shell layer");
            assert_eq!(platform.as_deref(), Some(std::env::consts::OS));
        }
    }

    // Unknown/absent mode (never materialized in this Runtime lifetime):
    // all three fields unknown — CP maps absent/null to env_status=unknown.
    #[test]
    fn unknown_mode_reports_all_unknown() {
        assert_eq!(facts_env_half(None), (None, None, None));
        assert_eq!(facts_env_half(Some("someday")), (None, None, None));
    }
}
