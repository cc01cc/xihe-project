//! `x-request-id` 请求号中间件。
//!
//! 透传调用方的 `x-request-id`（≤128 字符），缺失则生成 UUID；同一值写入
//! request extension、task-local、响应头与结构化访问日志，供深层错误构造器复用。

use axum::extract::Request;
use axum::http::{Method, StatusCode};
use axum::middleware::Next;
use axum::response::Response;
use std::time::Instant;

use xihe_runtime::request_id::{self, RequestId};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum AccessLevel {
    Info,
    Warn,
    Error,
}

pub(crate) fn access_level(status: StatusCode) -> AccessLevel {
    match status.as_u16() {
        500..=599 => AccessLevel::Error,
        400..=499 => AccessLevel::Warn,
        _ => AccessLevel::Info,
    }
}

fn log_access(method: &Method, path: &str, status: StatusCode, elapsed_ms: u64, request_id: &str) {
    let method = method.as_str();
    let status = status.as_u16();
    match access_level(StatusCode::from_u16(status).unwrap_or(StatusCode::INTERNAL_SERVER_ERROR)) {
        AccessLevel::Error => tracing::error!(
            target: "xihe_runtime::access",
            method,
            path,
            status,
            elapsed_ms,
            request_id,
            "request completed"
        ),
        AccessLevel::Warn => tracing::warn!(
            target: "xihe_runtime::access",
            method,
            path,
            status,
            elapsed_ms,
            request_id,
            "request completed"
        ),
        AccessLevel::Info => tracing::info!(
            target: "xihe_runtime::access",
            method,
            path,
            status,
            elapsed_ms,
            request_id,
            "request completed"
        ),
    }
}

pub(crate) async fn request_id_middleware(
    mut request: Request<axum::body::Body>,
    next: Next,
) -> Response {
    let started = Instant::now();
    let method = request.method().clone();
    let path = request.uri().path().to_string();
    let request_id = request
        .headers()
        .get(request_id::HEADER)
        .and_then(|value| value.to_str().ok())
        .filter(|value| !value.is_empty() && value.len() <= request_id::MAX_HEADER_LEN)
        .map(|value| value.to_string())
        .unwrap_or_else(|| uuid::Uuid::new_v4().to_string());
    request
        .extensions_mut()
        .insert(RequestId(request_id.clone()));
    let span = tracing::info_span!("request", request_id = %request_id);
    let mut response = tracing::Instrument::instrument(
        request_id::scope(request_id.clone(), next.run(request)),
        span.clone(),
    )
    .await;
    if let Ok(value) = axum::http::HeaderValue::from_str(&request_id) {
        response.headers_mut().insert("x-request-id", value);
    }
    let status = response.status();
    let elapsed_ms = started.elapsed().as_millis().min(u128::from(u64::MAX)) as u64;
    span.in_scope(|| log_access(&method, &path, status, elapsed_ms, &request_id));
    response
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::Router;
    use axum::body::{Body, to_bytes};
    use axum::http::{HeaderMap, Request};
    use axum::routing::get;
    use serde_json::Value;
    use std::collections::BTreeMap;
    use std::sync::{Arc, Mutex};
    use tower::ServiceExt;
    use tracing::field::{Field, Visit};
    use tracing::{Event, Subscriber};
    use tracing_subscriber::layer::{Context, Layer};
    use tracing_subscriber::prelude::*;
    use tracing_subscriber::registry;
    use tracing_subscriber::registry::LookupSpan;

    use xihe_runtime::error::RuntimeError;

    fn problem_app() -> Router {
        Router::new()
            .route("/ok", get(|| async { "OK" }))
            .route(
                "/ext",
                get(
                    |axum::extract::Extension(id): axum::extract::Extension<RequestId>| async move {
                        id.0
                    },
                ),
            )
            .route(
                "/bad",
                get(|| async { crate::runtime_problem(RuntimeError::InvalidPath("bad".into())) }),
            )
            .route(
                "/missing",
                get(|| async {
                    crate::runtime_problem(RuntimeError::ExecutionSpecNotFound("missing".into()))
                }),
            )
            .route(
                "/boom",
                get(|| async {
                    crate::runtime_problem(RuntimeError::ProcessTreeCleanupFailed {
                        detail: "boom".into(),
                    })
                }),
            )
            .layer(axum::middleware::from_fn(request_id_middleware))
    }

    async fn send(
        app: Router,
        method: &str,
        uri: &str,
        inbound_id: Option<&str>,
    ) -> (StatusCode, HeaderMap, Value) {
        let mut builder = Request::builder().method(method).uri(uri);
        if let Some(id) = inbound_id {
            builder = builder.header(request_id::HEADER, id);
        }
        let response = app
            .oneshot(builder.body(Body::empty()).expect("request"))
            .await
            .expect("router response");
        let status = response.status();
        let headers = response.headers().clone();
        let bytes = to_bytes(response.into_body(), usize::MAX)
            .await
            .expect("response body");
        let body = if bytes.is_empty() {
            Value::Null
        } else {
            serde_json::from_slice(&bytes).unwrap_or(Value::Null)
        };
        (status, headers, body)
    }

    fn header_id(headers: &HeaderMap) -> String {
        headers
            .get(request_id::HEADER)
            .and_then(|value| value.to_str().ok())
            .unwrap_or_default()
            .to_string()
    }

    #[tokio::test]
    async fn header_and_body_share_one_id_for_400_404_and_500() {
        for (path, status, id) in [
            (
                "/bad?token=must-not-log",
                StatusCode::BAD_REQUEST,
                "req-400",
            ),
            ("/missing", StatusCode::NOT_FOUND, "req-404"),
            ("/boom", StatusCode::INTERNAL_SERVER_ERROR, "req-500"),
        ] {
            let (actual, headers, body) = send(problem_app(), "GET", path, Some(id)).await;
            assert_eq!(actual, status, "{path}");
            assert_eq!(header_id(&headers), id, "{path}");
            assert_eq!(body["requestId"], id, "{path}");
        }
    }

    #[tokio::test]
    async fn missing_header_generates_one_id_for_header_and_body() {
        let (status, headers, body) = send(problem_app(), "GET", "/missing", None).await;
        assert_eq!(status, StatusCode::NOT_FOUND);
        let id = header_id(&headers);
        assert!(!id.is_empty());
        assert_eq!(body["requestId"], id);
    }

    #[tokio::test]
    async fn request_extension_carries_the_same_id() {
        let response = problem_app()
            .oneshot(
                Request::builder()
                    .uri("/ext")
                    .header(request_id::HEADER, "req-extension")
                    .body(Body::empty())
                    .expect("request"),
            )
            .await
            .expect("router response");
        assert_eq!(header_id(response.headers()), "req-extension");
        let body = to_bytes(response.into_body(), usize::MAX)
            .await
            .expect("body");
        assert_eq!(String::from_utf8_lossy(&body), "req-extension");
    }

    #[derive(Clone, Default)]
    struct Captured(Arc<Mutex<Vec<BTreeMap<String, String>>>>);

    struct Fields<'a>(&'a mut BTreeMap<String, String>);

    impl Visit for Fields<'_> {
        fn record_str(&mut self, field: &Field, value: &str) {
            self.0.insert(field.name().to_string(), value.to_string());
        }

        fn record_i64(&mut self, field: &Field, value: i64) {
            self.0.insert(field.name().to_string(), value.to_string());
        }

        fn record_u64(&mut self, field: &Field, value: u64) {
            self.0.insert(field.name().to_string(), value.to_string());
        }

        fn record_bool(&mut self, field: &Field, value: bool) {
            self.0.insert(field.name().to_string(), value.to_string());
        }

        fn record_debug(&mut self, field: &Field, value: &dyn std::fmt::Debug) {
            self.0
                .insert(field.name().to_string(), format!("{value:?}"));
        }
    }

    impl<S> Layer<S> for Captured
    where
        S: Subscriber + for<'a> LookupSpan<'a>,
    {
        fn on_event(&self, event: &Event<'_>, _context: Context<'_, S>) {
            let mut fields = BTreeMap::new();
            fields.insert("target".to_string(), event.metadata().target().to_string());
            fields.insert("level".to_string(), event.metadata().level().to_string());
            event.record(&mut Fields(&mut fields));
            self.0.lock().expect("captured lock").push(fields);
        }
    }

    #[tokio::test]
    async fn access_log_records_safe_fields_and_levels() {
        let captured = Captured::default();
        let subscriber = registry().with(captured.clone());
        let _guard = tracing::subscriber::set_default(subscriber);
        send(problem_app(), "GET", "/ok", Some("req-info")).await;
        send(
            problem_app(),
            "GET",
            "/bad?token=super-secret&body=also-secret",
            Some("req-warn"),
        )
        .await;
        send(problem_app(), "GET", "/boom", Some("req-error")).await;

        let events = captured.0.lock().expect("captured lock");
        let access: Vec<_> = events
            .iter()
            .filter(|fields| {
                fields.get("target").map(String::as_str) == Some("xihe_runtime::access")
            })
            .collect();
        assert_eq!(access.len(), 3, "{events:?}");
        assert_eq!(access[0]["level"], "INFO");
        assert_eq!(access[0]["status"], "200");
        assert_eq!(access[1]["level"], "WARN");
        assert_eq!(access[1]["status"], "400");
        assert_eq!(access[1]["path"], "/bad");
        assert_eq!(access[1]["request_id"], "req-warn");
        assert!(!access[1]["elapsed_ms"].is_empty());
        assert_eq!(access[2]["level"], "ERROR");
        assert_eq!(access[2]["status"], "500");
        let rendered = access
            .iter()
            .flat_map(|fields| fields.values())
            .cloned()
            .collect::<Vec<_>>()
            .join(" ");
        assert!(!rendered.contains("super-secret"));
        assert!(!rendered.contains("also-secret"));
        assert!(!rendered.contains('?'));
    }
}
