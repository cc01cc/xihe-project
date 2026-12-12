use super::*;
use axum::body::Body;
use axum::http::Request;
use std::ffi::OsString;
use tower::ServiceExt;

const TOKEN: &str = "xhlease.v1.eyJ2IjoxLCJqdGkiOiIxMTExMTExMS0xMTExLTQxMTEtODExMS0xMTExMTExMTExMTEiLCJydW5JZCI6IjIyMjIyMjIyLTIyMjItNDIyMi04MjIyLTIyMjIyMjIyMjIyMiIsInNlc3Npb25JZCI6IjMzMzMzMzMzLTMzMzMtNDMzMy04MzMzLTMzMzMzMzMzMzMzMyIsIndvcmtzcGFjZUlkIjoiNDQ0NDQ0NDQtNDQ0NC00NDQ0LTg0NDQtNDQ0NDQ0NDQ0NDQ0IiwiYXVkIjoieGloZS1ydW4tYm91bmQiLCJvcHMiOjIwNDcsImlhdCI6IjIwMjUtMDEtMDFUMDA6MDA6MDBaIiwiZXhwIjoiMjAzMC0xMi0xMVQwMDowMDowMFoifQ.glM-0U4ovd1eN-q7SlNJphg_TR94mO7_7OKMBlA8Ovg";
const RUN: &str = "22222222-2222-4222-8222-222222222222";
const WS: &str = "44444444-4444-4444-8444-444444444444";

static ENV_LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());

struct InboundTokenPin {
    previous: Option<OsString>,
}

#[allow(unsafe_code)]
impl InboundTokenPin {
    fn set(value: &str) -> Self {
        let previous = std::env::var_os(xihe_runtime::runtime_auth::INBOUND_ENV);
        unsafe {
            std::env::set_var(xihe_runtime::runtime_auth::INBOUND_ENV, value);
        }
        Self { previous }
    }
}

#[allow(unsafe_code)]
impl Drop for InboundTokenPin {
    fn drop(&mut self) {
        unsafe {
            match self.previous.take() {
                Some(previous) => {
                    std::env::set_var(xihe_runtime::runtime_auth::INBOUND_ENV, previous)
                }
                None => std::env::remove_var(xihe_runtime::runtime_auth::INBOUND_ENV),
            }
        }
    }
}

fn request(path: &str, lease: Option<&str>, run: Option<&str>) -> Request<Body> {
    let mut builder = Request::builder().method("GET").uri(path).header(
        xihe_runtime::runtime_auth::INBOUND_HEADER,
        xihe_runtime::runtime_auth::TEST_INBOUND_TOKEN,
    );
    if let Some(lease) = lease {
        builder = builder.header(xihe_runtime::run_lease::LEASE_HEADER, lease);
    }
    if let Some(run) = run {
        builder = builder.header("x-chat-run-id", run);
    }
    builder.body(Body::empty()).expect("request")
}

async fn status(state: &std::sync::Arc<AppState>, request: Request<Body>) -> u16 {
    build_app_router(state)
        .oneshot(request)
        .await
        .expect("router response")
        .status()
        .as_u16()
}

#[tokio::test]
async fn run_bound_request_requires_a_lease_and_matching_scope() {
    let state = super::remote_handler_tests::test_state("http://127.0.0.1:1").await;
    let path = format!("/internal/v1/runtime/workspaces/{WS}/status");

    assert_eq!(401, status(&state, request(&path, None, Some(RUN))).await);
    assert_eq!(
        404,
        status(&state, request(&path, Some(TOKEN), Some(RUN))).await,
        "valid lease passes the middleware; unknown workspace is the handler's 404"
    );
    assert_eq!(
        403,
        status(&state, request(&path, Some(TOKEN), Some("other-run"))).await
    );
    let other_ws = "/internal/v1/runtime/workspaces/other-ws/status";
    assert_eq!(
        403,
        status(&state, request(other_ws, Some(TOKEN), Some(RUN))).await
    );
}

#[tokio::test]
async fn revoked_lease_is_refused_locally() {
    let state = super::remote_handler_tests::test_state("http://127.0.0.1:1").await;
    state
        .lease_revocations
        .revoke(
            "11111111-1111-4111-8111-111111111111",
            chrono::Utc::now() + chrono::Duration::hours(1),
        )
        .expect("revoke");
    let path = format!("/internal/v1/runtime/workspaces/{WS}/status");
    assert_eq!(
        401,
        status(&state, request(&path, Some(TOKEN), Some(RUN))).await
    );
}

#[tokio::test]
#[expect(
    clippy::await_holding_lock,
    reason = "Env isolation must span the whole async test body: the lock serializes process-wide env mutation read by the spawned child, so it cannot be released before later awaits."
)]
async fn auth_rejection_reuses_the_request_id_header_and_body() {
    let _env = ENV_LOCK.lock().expect("env lock");
    let _pin = InboundTokenPin::set(xihe_runtime::runtime_auth::TEST_INBOUND_TOKEN);
    let state = super::remote_handler_tests::test_state("http://127.0.0.1:1").await;
    let response = build_app_router(&state)
        .oneshot(
            Request::builder()
                .method("GET")
                .uri("/internal/v1/runtime/workspaces/ws-auth/status")
                .header("x-request-id", "req-auth-401")
                .body(Body::empty())
                .expect("request"),
        )
        .await
        .expect("router response");
    assert_eq!(response.status().as_u16(), 401);
    assert_eq!(
        response
            .headers()
            .get("x-request-id")
            .and_then(|value| value.to_str().ok()),
        Some("req-auth-401")
    );
    let body = axum::body::to_bytes(response.into_body(), usize::MAX)
        .await
        .expect("body");
    let body: serde_json::Value = serde_json::from_slice(&body).expect("json");
    assert_eq!(body["requestId"], "req-auth-401");
}
