use super::*;

pub(crate) fn found_default() -> bool {
    // Deserialize default: content-bearing bodies are treated as found; empty
    // bodies set it explicitly in tests.
    true
}

// ---- Error mapping ----

pub(crate) fn problem(status: StatusCode, code: &str, detail: &str) -> (StatusCode, Json<Value>) {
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

pub(crate) fn serde_map_error(e: serde_json::Error) -> (StatusCode, Json<Value>) {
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
