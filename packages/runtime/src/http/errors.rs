//! 错误映射与内部鉴权中间件（自 `main.rs` 原样搬移，task-1262 刀 8）。
//!
//! 含 `RuntimeError` → Problem+JSON 的三层映射（status / code / body）、
//! 入站凭据校验与 `internal_auth_middleware`。

use axum::Json as AxumJson;
use axum::extract::Request;
use axum::http::{HeaderMap, StatusCode};
use axum::middleware::Next;
use axum::response::{IntoResponse, Response};

use xihe_runtime::error::RuntimeError;
use xihe_runtime::observability as obs;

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
            "requestId": uuid::Uuid::new_v4().to_string(),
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
    request: Request<axum::body::Body>,
    next: Next,
) -> Response {
    if xihe_runtime::runtime_auth::inbound_token().is_err() {
        let request_id = uuid::Uuid::new_v4().to_string();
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
        return next.run(request).await;
    }
    let request_id = uuid::Uuid::new_v4().to_string();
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
