//! 内部取消端点（自 `main.rs` 原样搬移，task-1262 刀 8）。
//!
//! 含 `CANCEL_CONFIRM_WAIT`、`cancel_status` 纯函数与 `cancel_execution_handler`。函数体零改动。

use std::sync::Arc;
use std::time::Duration;

use axum::Json as AxumJson;
use axum::extract::{Path, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};

use xihe_runtime::executor::ExecutionEnd;
use xihe_runtime::request_id;

use crate::AppState;

/// PLAN-0317 T2.3（决策 #13）：取消的有界等待——容器回帧后 CP 才能落
/// `cancelled`；未确认则由 CP 落 `aborted` 并交给追偿（决策 #14）。
pub(crate) const CANCEL_CONFIRM_WAIT: Duration = Duration::from_secs(6);

/// 取消端点状态映射（纯函数，便于单测）。
pub(crate) fn cancel_status(end: Option<ExecutionEnd>) -> (&'static str, bool) {
    match end {
        Some(ExecutionEnd::Cancelled { confirmed: true }) => ("cancelled", true),
        Some(ExecutionEnd::Cancelled { confirmed: false }) => ("unconfirmed", false),
        // 执行在我们到达前已自然结束：取消未命中，不得覆盖既有事实。
        Some(ExecutionEnd::Completed) => ("already_finished", false),
        None => ("unconfirmed", false),
    }
}

/// 内部取消端点：按 (workspaceId, toolCallId) 定位在途执行并触发中止，
/// 有界等待容器确认。找不到 → 404（幂等，不算错误）。
pub(crate) async fn cancel_execution_handler(
    State(state): State<Arc<AppState>>,
    Path((ws_id, tool_call_id)): Path<(String, String)>,
) -> Response {
    let in_flight = state.router.in_flight();
    let Some(mut outcome) = in_flight.request_termination(&ws_id, &tool_call_id) else {
        let request_id = request_id::current();
        return (
            StatusCode::NOT_FOUND,
            [(axum::http::header::CONTENT_TYPE, "application/problem+json")],
            AxumJson(serde_json::json!({
                "type": "https://xihe.dev/problems/execution-not-found",
                "title": "Execution not found",
                "status": 404,
                "code": "EXECUTION_NOT_FOUND",
                "detail": "No in-flight execution for this workspace and tool call",
                "requestId": request_id
            })),
        )
            .into_response();
    };
    let waited = tokio::time::timeout(
        CANCEL_CONFIRM_WAIT,
        outcome.wait_for(|value| value.is_some()),
    )
    .await;
    let end = match waited {
        Ok(Ok(value)) => *value,
        _ => None,
    };
    let (status, confirmed) = cancel_status(end);
    (
        StatusCode::OK,
        AxumJson(serde_json::json!({"status": status, "confirmed": confirmed})),
    )
        .into_response()
}
