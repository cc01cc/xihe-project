//! `x-request-id` 请求号中间件（自 `main.rs` 原样搬移，task-1262 刀 8）。
//!
//! 透传调用方的 `x-request-id`（≤128 字符），缺失则生成 UUID，并回写响应头。
//! 函数体零改动。

use axum::extract::Request;
use axum::middleware::Next;
use axum::response::Response;

pub(crate) async fn request_id_middleware(
    request: Request<axum::body::Body>,
    next: Next,
) -> Response {
    let request_id = request
        .headers()
        .get("x-request-id")
        .and_then(|value| value.to_str().ok())
        .filter(|value| !value.is_empty() && value.len() <= 128)
        .map(|value| value.to_string())
        .unwrap_or_else(|| uuid::Uuid::new_v4().to_string());
    let span = tracing::info_span!("request", request_id = %request_id);
    let mut response = tracing::Instrument::instrument(next.run(request), span).await;
    if let Ok(value) = axum::http::HeaderValue::from_str(&request_id) {
        response.headers_mut().insert("x-request-id", value);
    }
    response
}
