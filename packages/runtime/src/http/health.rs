//! `/ready` readiness 探针（自 `main.rs` 原样搬移，task-1262 刀 8）。
//!
//! `/health` 与 `/metrics` 由 `xihe_runtime::observability` 提供；本模块只放 `/ready`。
//! `ready` 标志为真才 200，否则 503。函数体零改动。

use std::sync::Arc;
use std::sync::atomic::Ordering;

use axum::Json as AxumJson;
use axum::extract::State;
use axum::http::StatusCode;
use axum::response::IntoResponse;

use xihe_runtime::build_info;

use crate::AppState;

/// M2-3.5: readiness probe — grill B double endpoint.
/// `/health` is always 200 (liveness), `/ready` is 200 only after `ready` flag true.
pub(crate) async fn ready(State(app): State<Arc<AppState>>) -> impl IntoResponse {
    let version = env!("CARGO_PKG_VERSION");
    // task-238/BL-324：值来自构建期埋点（`build.rs`），见 `xihe_runtime::build_info`。
    // 读不到时是 `unknown` 而不是空串/null，见该模块文档「为什么不是空串」。
    let commit = build_info::build_commit();
    if app.ready.load(Ordering::Relaxed) {
        (
            StatusCode::OK,
            AxumJson(serde_json::json!({
                "status": "ready",
                "deviceId": app.device_id,
                "version": version,
                "commit": commit,
            })),
        )
            .into_response()
    } else {
        (
            StatusCode::SERVICE_UNAVAILABLE,
            AxumJson(serde_json::json!({
                "status": "not_ready",
                "deviceId": app.device_id,
                "version": version,
                "commit": commit,
            })),
        )
            .into_response()
    }
}
