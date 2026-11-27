//! Runtime-owned Prometheus metrics (task-1151).
//!
//! The Runtime owns tool execution and job cleanup. CP owns end-to-end runs and
//! Agent owns provider attempts; none of those are duplicated here.
//!
//! Libraries: `metrics` is the facade already used by the Rust ecosystem, and
//! `metrics-exporter-prometheus` renders its global recorder as Prometheus text.
//! Rejected candidate: the `prometheus` crate directly would require every call
//! site to carry registry/collector handles through `AppState`; the facade keeps
//! instrumentation one-line and the recorder process-global.

use std::net::SocketAddr;
use std::sync::OnceLock;
use std::time::{Duration, Instant};

use axum::body::Body;
use axum::extract::ConnectInfo;
use axum::http::{Request, StatusCode, header};
use axum::middleware::Next;
use axum::response::{IntoResponse, Response};
use metrics::{counter, gauge, histogram};
use metrics_exporter_prometheus::{PrometheusBuilder, PrometheusHandle};

static HANDLE: OnceLock<Result<PrometheusHandle, String>> = OnceLock::new();

/// Install the process-global recorder once and publish build identity.
pub fn init() -> Result<(), String> {
    handle().map(|_| ())
}

fn handle() -> Result<&'static PrometheusHandle, String> {
    match HANDLE.get_or_init(|| {
        let handle = PrometheusBuilder::new()
            .install_recorder()
            .map_err(|error| format!("install prometheus recorder: {error}"))?;
        gauge!(
            "xihe_runtime_build_info",
            "commit" => crate::build_info::build_commit()
        )
        .set(1.0);
        Ok(handle)
    }) {
        Ok(handle) => Ok(handle),
        Err(error) => Err(error.clone()),
    }
}

/// Render the current registry as Prometheus text.
pub fn render() -> Result<String, String> {
    Ok(handle()?.render())
}

/// Liveness probe. The body contract (`OK`) is unchanged; it lives here with
/// the other small observability endpoints.
pub async fn health() -> &'static str {
    "OK"
}

/// Prometheus text endpoint. Access is gated by `metrics_loopback` in the
/// Runtime auth middleware, not by this handler.
pub async fn metrics_handler() -> Response {
    match render() {
        Ok(body) => (
            [(
                header::CONTENT_TYPE,
                "text/plain; version=0.0.4; charset=utf-8",
            )],
            body,
        )
            .into_response(),
        Err(error) => (StatusCode::INTERNAL_SERVER_ERROR, error).into_response(),
    }
}

/// `/metrics` is scrapeable only from the host loopback. The listener may bind
/// `0.0.0.0` for CP traffic, so the path itself cannot be the boundary.
pub fn metrics_loopback(request: &Request<Body>) -> bool {
    request.uri().path() == "/metrics"
        && request
            .extensions()
            .get::<ConnectInfo<SocketAddr>>()
            .is_some_and(|ConnectInfo(addr)| addr.ip().is_loopback())
}

/// Unauthenticated probes: liveness/readiness, plus loopback-only metrics.
pub fn is_public_probe(request: &Request<Body>) -> bool {
    matches!(request.uri().path(), "/health" | "/ready") || metrics_loopback(request)
}

/// Counts Runtime-owned HTTP tool calls and explicit job-cleanup requests.
pub async fn http_metrics_middleware(request: Request<Body>, next: Next) -> Response {
    let path = request.uri().path().to_string();
    let started = Instant::now();
    let response = next.run(request).await;
    let success = response.status().is_success();
    if path.ends_with("/mcp") || path.contains("/remote-mcp/") || path.contains("/mcp/stdio/") {
        record_tool_call(success, started.elapsed());
    }
    if path.ends_with("/jobs/cleanup") && success {
        record_jobs_cleaned(1);
    }
    response
}

/// One completed tool call. `success` is the transport-level fact the handler
/// can see: an error response is an error, regardless of the tool's payload.
pub fn record_tool_call(success: bool, elapsed: Duration) {
    let _ = init();
    counter!(
        "xihe_runtime_tool_calls_total",
        "outcome" => if success { "success" } else { "error" }
    )
    .increment(1);
    histogram!("xihe_runtime_tool_exec_seconds").record(elapsed.as_secs_f64());
}

/// Jobs reclaimed by one cleanup pass (periodic reaper or explicit endpoint).
pub fn record_jobs_cleaned(cleaned: u64) {
    if cleaned > 0 {
        let _ = init();
        counter!("xihe_runtime_jobs_cleaned_total").increment(cleaned);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// task-1331: the recorder is process-global, so two tests that both read-then-mutate the
    /// same counters race under the default multi-thread runner (observed 12/12 red on
    /// `zero_cleanup_does_not_move_counter`). Serialize the pair through one lock; no assertion
    /// changes, and the production path is untouched.
    static METRIC_TEST_LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());

    fn lock_metrics() -> std::sync::MutexGuard<'static, ()> {
        METRIC_TEST_LOCK
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    fn sample(text: &str, name: &str, label: &str) -> f64 {
        text.lines()
            .find(|line| line.starts_with(name) && line.contains(label))
            .and_then(|line| line.split_whitespace().last())
            .and_then(|value| value.parse::<f64>().ok())
            .unwrap_or(0.0)
    }

    #[test]
    fn metrics_move_on_real_events_and_hold_build_info() {
        let _guard = lock_metrics();
        let before = render().expect("init metrics");
        let before_success = sample(
            &before,
            "xihe_runtime_tool_calls_total",
            "outcome=\"success\"",
        );
        let before_cleaned = sample(&before, "xihe_runtime_jobs_cleaned_total", "");

        record_tool_call(true, Duration::from_millis(12));
        record_jobs_cleaned(2);
        let after = render().expect("render after events");

        assert_eq!(
            sample(
                &after,
                "xihe_runtime_tool_calls_total",
                "outcome=\"success\""
            ),
            before_success + 1.0
        );
        assert_eq!(
            sample(&after, "xihe_runtime_jobs_cleaned_total", ""),
            before_cleaned + 2.0
        );
        assert!(after.contains("xihe_runtime_tool_exec_seconds"));
        assert!(after.contains("xihe_runtime_build_info"));
        assert!(after.contains(crate::build_info::build_commit().as_str()));
    }

    #[test]
    fn zero_cleanup_does_not_move_counter() {
        let _guard = lock_metrics();
        let before = render().expect("init metrics");
        let before_cleaned = sample(&before, "xihe_runtime_jobs_cleaned_total", "");
        record_jobs_cleaned(0);
        let after = render().expect("render after zero cleanup");
        assert_eq!(
            sample(&after, "xihe_runtime_jobs_cleaned_total", ""),
            before_cleaned
        );
    }
}
