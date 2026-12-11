//! 错误映射与内部鉴权中间件（自 `main.rs` 原样搬移，task-1262 刀 8）。
//!
//! 含 `RuntimeError` → Problem+JSON 的三层映射（status / code / body）、
//! 入站凭据校验与 `internal_auth_middleware`。

use axum::Json as AxumJson;
use axum::extract::Request;
use axum::extract::State;
use axum::http::{HeaderMap, StatusCode};
use axum::middleware::Next;
use axum::response::{IntoResponse, Response};
use chrono::Utc;
use std::sync::Arc;

use xihe_runtime::error::RuntimeError;
use xihe_runtime::observability as obs;
use xihe_runtime::request_id;

use crate::AppState;

pub(crate) fn runtime_error_status(error: &RuntimeError) -> StatusCode {
    match error {
        RuntimeError::ExecutionSpecNotFound(_)
        | RuntimeError::WorkspaceNotFound(_)
        | RuntimeError::SandboxNotFound(_) => StatusCode::NOT_FOUND,
        RuntimeError::ExecutionSpecUnavailable { .. }
        | RuntimeError::WorkspaceMaterializationFailed { .. }
        | RuntimeError::McpSessionUnavailable { .. }
        | RuntimeError::McpExecutableNotFound { .. }
        | RuntimeError::Unsupported { .. }
        | RuntimeError::Docker(_) => StatusCode::SERVICE_UNAVAILABLE,
        RuntimeError::McpSessionFailed { .. } => StatusCode::BAD_GATEWAY,
        RuntimeError::McpSessionBusy { .. } => StatusCode::TOO_MANY_REQUESTS,
        RuntimeError::ProcessTimeout { .. } => StatusCode::GATEWAY_TIMEOUT,
        RuntimeError::ProcessCancelled { .. } => StatusCode::CONFLICT,
        RuntimeError::ProcessTreeCleanupFailed { .. } => StatusCode::INTERNAL_SERVER_ERROR,
        RuntimeError::InvalidExecutionSpec { .. } => StatusCode::UNPROCESSABLE_ENTITY,
        RuntimeError::PathTraversal { .. } | RuntimeError::SymlinkEscape { .. } => {
            StatusCode::FORBIDDEN
        }
        RuntimeError::FileConflict { .. } => StatusCode::CONFLICT,
        RuntimeError::InvalidPath(_) => StatusCode::BAD_REQUEST,
        // PLAN-0345 (decision #7/#11): explicit destroy conflict surfaces as 409,
        // never as 502 collapse.
        RuntimeError::WorkspaceDestroying { .. } => StatusCode::CONFLICT,
        RuntimeError::WorkspaceBusy { .. } => StatusCode::CONFLICT,
        _ => StatusCode::INTERNAL_SERVER_ERROR,
    }
}

pub(crate) fn runtime_error_code(error: &RuntimeError) -> &'static str {
    match error {
        RuntimeError::ExecutionSpecNotFound(_)
        | RuntimeError::WorkspaceNotFound(_)
        | RuntimeError::SandboxNotFound(_) => "WORKSPACE_NOT_FOUND",
        RuntimeError::ExecutionSpecUnavailable { .. } => "EXECUTION_SPEC_UNAVAILABLE",
        RuntimeError::McpSessionUnavailable { .. } => "MCP_SESSION_UNAVAILABLE",
        RuntimeError::McpExecutableNotFound { .. } => "MCP_EXECUTABLE_NOT_FOUND",
        RuntimeError::McpSessionFailed { .. } => "MCP_SESSION_FAILED",
        RuntimeError::McpSessionBusy { .. } => "MCP_SESSION_BUSY",
        RuntimeError::ProcessTimeout { .. } => "PROCESS_TIMEOUT",
        RuntimeError::ProcessCancelled { .. } => "PROCESS_CANCELLED",
        RuntimeError::ProcessTreeCleanupFailed { .. } => "PROCESS_TREE_CLEANUP_FAILED",
        RuntimeError::ProcessExited { .. } => "PROCESS_EXITED",
        RuntimeError::InvalidExecutionSpec { .. } => "EXECUTION_SPEC_INVALID",
        RuntimeError::WorkspaceMaterializationFailed { .. } => "WORKSPACE_MATERIALIZATION_FAILED",
        RuntimeError::WorkspaceDestroying { .. } => "WORKSPACE_DESTROYING",
        RuntimeError::WorkspaceBusy { .. } => "WORKSPACE_BUSY",
        RuntimeError::Unsupported { .. } => "CAPABILITY_UNAVAILABLE",
        RuntimeError::PathTraversal { .. } | RuntimeError::SymlinkEscape { .. } => "FORBIDDEN",
        RuntimeError::FileConflict { .. } => "FILE_CONFLICT",
        RuntimeError::InvalidPath(_) => "INVALID_REQUEST",
        _ => "RUNTIME_ERROR",
    }
}

pub(crate) fn runtime_problem(error: RuntimeError) -> (StatusCode, AxumJson<serde_json::Value>) {
    let status = runtime_error_status(&error);
    let code = runtime_error_code(&error);
    (
        status,
        AxumJson(serde_json::json!({
            "type": format!("https://xihe.dev/problems/{}", code.to_ascii_lowercase()),
            "title": status.canonical_reason().unwrap_or("Runtime request failed"),
            "status": status.as_u16(),
            "code": code,
            "detail": error.to_string(),
            "requestId": request_id::current(),
        })),
    )
}

pub(crate) fn runtime_problem_with_header(
    error: RuntimeError,
) -> (
    StatusCode,
    [(axum::http::HeaderName, &'static str); 1],
    AxumJson<serde_json::Value>,
) {
    let (status, body) = runtime_problem(error);
    (
        status,
        [(axum::http::header::CONTENT_TYPE, "application/problem+json")],
        body,
    )
}

pub(crate) fn has_runtime_inbound_auth(headers: &HeaderMap) -> bool {
    xihe_runtime::runtime_auth::has_inbound_auth(headers)
}

pub(crate) async fn internal_auth_middleware(
    State(app): State<Arc<AppState>>,
    request: Request<axum::body::Body>,
    next: Next,
) -> Response {
    if xihe_runtime::runtime_auth::inbound_token().is_err() {
        let request_id = request_id::current();
        return (
            StatusCode::INTERNAL_SERVER_ERROR,
            [(axum::http::header::CONTENT_TYPE, "application/problem+json")],
            AxumJson(serde_json::json!({
                "type": "https://xihe.dev/problems/runtime-credential-missing",
                "title": "Runtime credential missing",
                "status": 500,
                "code": "RUNTIME_CREDENTIAL_MISSING",
                "detail": "Runtime inbound credential is not configured",
                "requestId": request_id
            })),
        )
            .into_response();
    }
    if obs::is_public_probe(&request) || has_runtime_inbound_auth(request.headers()) {
        if let Err(error) = enforce_run_lease(&app, &request) {
            return run_lease_problem(error);
        }
        return next.run(request).await;
    }
    let request_id = request_id::current();
    (
        StatusCode::UNAUTHORIZED,
        [(axum::http::header::CONTENT_TYPE, "application/problem+json")],
        AxumJson(serde_json::json!({
            "type": "https://xihe.dev/problems/authorization-required",
            "title": "Authorization required",
            "status": 401,
            "code": "AUTHORIZATION_REQUIRED",
            "detail": "X-Runtime-Inbound-Token is required",
            "requestId": request_id
        })),
    )
        .into_response()
}

fn enforce_run_lease(
    app: &AppState,
    request: &Request<axum::body::Body>,
) -> Result<(), xihe_runtime::run_lease::LeaseError> {
    let lease = request
        .headers()
        .get(xihe_runtime::run_lease::LEASE_HEADER)
        .and_then(|value| value.to_str().ok());
    let run_id = request
        .headers()
        .get("x-chat-run-id")
        .and_then(|value| value.to_str().ok())
        .filter(|value| !value.is_empty());
    match (run_id, lease) {
        (None, None) => Ok(()),
        (None, Some(_)) => Err(xihe_runtime::run_lease::LeaseError::Malformed),
        (Some(_), None) => Err(xihe_runtime::run_lease::LeaseError::MissingToken),
        (Some(run_id), Some(lease)) => {
            let workspace = workspace_id_from_path(request.uri().path());
            xihe_runtime::run_lease::verify(
                lease,
                workspace.as_deref(),
                Some(run_id),
                xihe_runtime::run_lease::OP_MCP,
                Utc::now(),
                &app.lease_revocations,
            )
            .map(|_| ())
        }
    }
}

fn workspace_id_from_path(path: &str) -> Option<String> {
    let parts: Vec<&str> = path.split('/').filter(|part| !part.is_empty()).collect();
    let marker = parts
        .iter()
        .position(|part| *part == "workspaces")
        .or_else(|| parts.iter().position(|part| *part == "remote-mcp"))?;
    parts.get(marker + 1).map(|value| (*value).to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn file_conflict_maps_to_409_file_conflict() {
        let error = RuntimeError::FileConflict {
            path: "guarded.txt".to_string(),
        };
        assert_eq!(runtime_error_status(&error), StatusCode::CONFLICT);
        assert_eq!(runtime_error_code(&error), "FILE_CONFLICT");
    }
}

fn run_lease_problem(error: xihe_runtime::run_lease::LeaseError) -> Response {
    let status = if error.is_scope_denied() {
        StatusCode::FORBIDDEN
    } else {
        StatusCode::UNAUTHORIZED
    };
    let request_id = request_id::current();
    (
        status,
        [(axum::http::header::CONTENT_TYPE, "application/problem+json")],
        AxumJson(serde_json::json!({
            "type": "https://xihe.dev/problems/lease-rejected",
            "title": status.canonical_reason().unwrap_or("Lease rejected"),
            "status": status.as_u16(),
            "code": error.code(),
            "detail": "Run Lease rejected",
            "requestId": request_id
        })),
    )
        .into_response()
}
