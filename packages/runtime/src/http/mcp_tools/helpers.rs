use super::*;

pub(crate) const FILE_CONFLICT_MESSAGE_PREFIX: &str = "FILE_CONFLICT:";

pub(crate) fn file_tool_error(error: RuntimeError) -> String {
    match error {
        RuntimeError::FileConflict { .. } => format!("{FILE_CONFLICT_MESSAGE_PREFIX} {error}"),
        other => other.to_string(),
    }
}

pub(crate) fn file_conflict_tool_result(error: &rmcp::ErrorData) -> Option<CallToolResult> {
    let message = error.message.as_ref();
    if !message.starts_with(FILE_CONFLICT_MESSAGE_PREFIX) {
        return None;
    }
    Some(CallToolResult::structured_error(serde_json::json!({
        "status": 409,
        "code": "FILE_CONFLICT",
        "detail": error.message.as_ref(),
    })))
}
