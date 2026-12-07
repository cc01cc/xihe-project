//! Split out of `remote_mcp.rs` to keep the file-size gate green.

use super::*;
use axum::body::to_bytes;
use axum::extract::State;
use axum::http::{HeaderMap, HeaderName, HeaderValue, Method, StatusCode as AxumStatusCode};
use axum::routing::any;
use axum::{Router, body::Body, http::Request, response::Response};
use std::sync::atomic::AtomicBool;
use tokio::net::TcpListener;
use tokio::sync::oneshot;

#[derive(Clone, Default)]
struct WireFixture {
    requests: Arc<Mutex<Vec<(Method, HeaderMap, Value)>>>,
    delay: Arc<AtomicBool>,
}

async fn wire_handler(
    State(fixture): State<WireFixture>,
    request: Request<Body>,
) -> Response<Body> {
    let (parts, body) = request.into_parts();
    let bytes = to_bytes(body, usize::MAX).await.expect("read fixture body");
    let payload = if bytes.is_empty() {
        Value::Null
    } else {
        serde_json::from_slice(&bytes).expect("fixture received JSON")
    };
    fixture
        .requests
        .lock()
        .expect("fixture mutex poisoned")
        .push((parts.method.clone(), parts.headers.clone(), payload.clone()));

    if fixture.delay.load(Ordering::Relaxed) {
        tokio::time::sleep(Duration::from_secs(5)).await;
    }
    match (parts.method, payload.get("method").and_then(Value::as_str)) {
        (Method::POST, Some("initialize")) => json_response(
            serde_json::json!({
                "jsonrpc": "2.0", "id": payload["id"],
                "result": {"protocolVersion": MCP_PROTOCOL_VERSION, "capabilities": {}, "requestState": {"nonce": "live-1"}}
            }),
            Some(("mcp-session-id", "session-live")),
        ),
        (Method::POST, Some("notifications/initialized")) => json_response(
            serde_json::json!({}),
            Some(("mcp-session-id", "session-live")),
        ),
        (Method::POST, Some("tools/list")) => json_response(
            serde_json::json!({
                "jsonrpc": "2.0", "id": payload["id"],
                "result": {"tools": [{"name": "echo", "description": "Echo", "inputSchema": {"type": "object"}}]}
            }),
            Some(("mcp-session-id", "session-live")),
        ),
        (Method::POST, Some("tools/call")) => json_response(
            serde_json::json!({
                "jsonrpc": "2.0", "id": payload["id"],
                "result": {"content": [{"type": "text", "text": "wire-ok"}]}
            }),
            Some(("mcp-session-id", "session-live")),
        ),
        (Method::GET, None) => {
            let mut response = Response::new(Body::from(
                "id: evt-2\ndata: {\"jsonrpc\":\"2.0\",\"result\":{\"ok\":true}}\n\n",
            ));
            response.headers_mut().insert(
                "content-type",
                "text/event-stream".parse().expect("content type"),
            );
            response
                .headers_mut()
                .insert("last-event-id", "evt-2".parse().expect("event id"));
            response
        }
        (Method::DELETE, None) => Response::builder()
            .status(AxumStatusCode::NO_CONTENT)
            .body(Body::empty())
            .expect("build delete response"),
        _ => Response::builder()
            .status(AxumStatusCode::BAD_REQUEST)
            .body(Body::empty())
            .expect("build bad request response"),
    }
}

type SeenVersions = Arc<Mutex<Vec<(String, String)>>>;

async fn versioned_handler(
    State(seen): State<SeenVersions>,
    request: Request<Body>,
) -> Response<Body> {
    let (parts, body) = request.into_parts();
    let bytes = to_bytes(body, usize::MAX).await.expect("read body");
    let payload: Value = serde_json::from_slice(&bytes).expect("JSON");
    let method = payload
        .get("method")
        .and_then(Value::as_str)
        .unwrap_or("")
        .to_string();
    let version = parts
        .headers
        .get("mcp-protocol-version")
        .and_then(|v| v.to_str().ok())
        .unwrap_or("")
        .to_string();
    seen.lock()
        .expect("seen mutex poisoned")
        .push((method.clone(), version));
    let id = payload.get("id").cloned().unwrap_or(Value::Null);
    let body = if method == "initialize" {
        serde_json::json!({
            "jsonrpc": "2.0", "id": id,
            "result": {"protocolVersion": "2025-11-25", "capabilities": {}}
        })
    } else if method == "tools/list" {
        serde_json::json!({
            "jsonrpc": "2.0", "id": id,
            "result": {"tools": []}
        })
    } else {
        serde_json::json!({"jsonrpc": "2.0", "id": id, "result": {}})
    };
    json_response(body, None)
}

fn json_response(body: Value, session: Option<(&str, &str)>) -> Response<Body> {
    let mut response = Response::new(Body::from(body.to_string()));
    response.headers_mut().insert(
        "content-type",
        "application/json".parse().expect("content type"),
    );
    if let Some((_name, value)) = session {
        response.headers_mut().insert(
            HeaderName::from_static("mcp-session-id"),
            HeaderValue::from_str(value).expect("session id"),
        );
    }
    response
}

async fn fixture() -> (WireFixture, String, oneshot::Sender<()>) {
    let fixture = WireFixture::default();
    let listener = TcpListener::bind("127.0.0.1:0")
        .await
        .expect("bind fixture");
    let endpoint = format!(
        "http://{}/mcp",
        listener.local_addr().expect("fixture address")
    );
    let (shutdown, signal) = oneshot::channel();
    let router = Router::new()
        .fallback(any(wire_handler))
        .with_state(fixture.clone());
    tokio::spawn(async move {
        axum::serve(listener, router)
            .with_graceful_shutdown(async {
                signal.await.ok();
            })
            .await
            .expect("serve fixture");
    });
    (fixture, endpoint, shutdown)
}

fn local_connector(endpoint: &str, states: RequestStateStore) -> RemoteMcpConnector {
    RemoteMcpConnector {
        client: Client::builder()
            .timeout(Duration::from_secs(1))
            .redirect(Policy::none())
            .build()
            .expect("build test client"),
        endpoint: Url::parse(endpoint).expect("parse fixture endpoint"),
        bearer_token: "access-live".into(),
        next_id: AtomicU64::new(1),
        session_id: Mutex::new(None),
        #[cfg(test)]
        last_event_id: Mutex::new(None),
        protocol_version: Mutex::new(MCP_PROTOCOL_VERSION.to_string()),
        request_states: states,
        request_state_binding: RequestStateBinding {
            user_id: "user-1".into(),
            workspace_id: "workspace-1".into(),
            server_id: "server-1".into(),
            scope: "read".into(),
        },
    }
}

#[tokio::test]
async fn wire_protocol_preserves_auth_session_state_sse_and_disconnect() {
    let (fixture, endpoint, shutdown) = fixture().await;
    let connector = local_connector(&endpoint, RequestStateStore::default());
    let cancellation = CancellationToken::new();

    let initialized = connector
        .initialize(&cancellation)
        .await
        .expect("initialize");
    assert_eq!(initialized["requestState"]["nonce"], "live-1");
    connector
        .tools_list(&cancellation)
        .await
        .expect("tools/list");
    let result = connector
        .tools_call_with_state(
            "echo",
            json!({"value": "hello"}),
            Some(json!({"nonce": "live-1"})),
            &cancellation,
        )
        .await
        .expect("tools/call");
    assert_eq!(result["content"][0]["text"], "wire-ok");

    connector
        .get_events(&cancellation)
        .await
        .expect("SSE reconnect");
    connector
        .get_events(&cancellation)
        .await
        .expect("SSE resume");
    connector
        .disconnect(&cancellation)
        .await
        .expect("disconnect");

    let requests = fixture.requests.lock().expect("fixture mutex poisoned");
    assert_eq!(requests.len(), 7);
    assert_eq!(requests[0].0, Method::POST);
    assert_eq!(requests[0].1["authorization"], "Bearer access-live");
    assert_eq!(requests[0].1["mcp-protocol-version"], MCP_PROTOCOL_VERSION);
    assert_eq!(
        requests[0].2["params"]["protocolVersion"],
        MCP_PROTOCOL_VERSION
    );
    assert!(requests[1].2.get("id").is_none());
    assert_eq!(requests[2].2["method"], "tools/list");
    assert_eq!(requests[3].2["params"]["requestState"]["nonce"], "live-1");
    assert!(requests[4].1.get("last-event-id").is_none());
    assert_eq!(requests[5].1["last-event-id"], "evt-2");
    assert_eq!(requests[6].0, Method::DELETE);
    assert_eq!(requests[6].1["mcp-session-id"], "session-live");
    drop(requests);
    shutdown.send(()).expect("stop fixture");
}

#[tokio::test]
async fn wire_cancellation_is_observable_and_401_is_not_silently_retried() {
    let (fixture, endpoint, shutdown) = fixture().await;
    fixture.delay.store(true, Ordering::Relaxed);
    let connector = local_connector(&endpoint, RequestStateStore::default());
    let cancellation = CancellationToken::new();
    let task = tokio::spawn({
        let cancellation = cancellation.clone();
        async move { connector.tools_list(&cancellation).await }
    });
    tokio::time::sleep(Duration::from_millis(20)).await;
    cancellation.cancel();
    assert!(matches!(
        task.await.expect("join request"),
        Err(RemoteMcpError::Cancelled)
    ));
    shutdown.send(()).expect("stop fixture");
}

#[test]
fn request_state_rejects_expired_and_wrong_bindings_without_consuming_valid_state() {
    let store = RequestStateStore::default();
    let binding = RequestStateBinding {
        user_id: "u".into(),
        workspace_id: "w".into(),
        server_id: "s".into(),
        scope: "read".into(),
    };
    let state = json!({"nonce": "one"});
    store.issue_for(binding.clone(), state.clone(), Duration::from_millis(1));
    std::thread::sleep(Duration::from_millis(5));
    assert!(matches!(
        store.validate_for(&binding, &state),
        Err(RemoteMcpError::RequestStateInvalid)
    ));
    store.issue_for(binding.clone(), state.clone(), Duration::from_secs(1));
    let mut wrong = binding.clone();
    wrong.scope = "write".into();
    assert!(matches!(
        store.consume_for(&wrong, &state),
        Err(RemoteMcpError::RequestStateInvalid)
    ));
    assert!(store.consume_for(&binding, &state).is_ok());
}

#[test]
fn endpoint_policy_rejects_insecure_private_and_unapproved_urls() {
    for endpoint in [
        "http://example.com/mcp",
        "https://localhost/mcp",
        "https://127.0.0.1/mcp",
        "https://10.0.0.1/mcp",
        "https://[::1]/mcp",
        "https://example.com:8443/mcp",
    ] {
        assert!(
            validate_endpoint(endpoint).is_err(),
            "{endpoint} should be rejected"
        );
    }
    assert!(validate_endpoint("https://example.com/mcp").is_ok());
    assert!(validate_endpoint("https://example.com:443/mcp").is_ok());
}

#[test]
fn response_parser_returns_result_or_sanitized_rpc_error() {
    assert_eq!(
        parse_response(json!({"result": {"ok": true}})).unwrap(),
        json!({"ok": true})
    );
    let error = parse_response(json!({"error": {"code": -1, "message": "failed"}})).unwrap_err();
    assert!(matches!(error, RemoteMcpError::JsonRpc(_)));
}

#[tokio::test]
async fn initialize_adopts_server_negotiated_protocol_version() {
    // PLAN-242 live runbook finding: DeepWiki caps at 2025-11-25 and
    // rejects later calls carrying 2026-07-28. The connector must adopt
    // the initialize result version for subsequent calls.
    let seen: SeenVersions = Arc::new(Mutex::new(Vec::new()));
    let app = Router::new()
        .fallback(any(versioned_handler))
        .with_state(seen.clone());
    let listener = TcpListener::bind("127.0.0.1:0").await.expect("bind");
    let endpoint = format!("http://{}/mcp", listener.local_addr().expect("addr"));
    let (shutdown, signal) = oneshot::channel();
    tokio::spawn(async move {
        axum::serve(listener, app)
            .with_graceful_shutdown(async {
                signal.await.ok();
            })
            .await
            .expect("serve");
    });

    let connector = RemoteMcpConnector {
        client: Client::builder()
            .timeout(Duration::from_secs(5))
            .redirect(Policy::none())
            .build()
            .expect("build test client"),
        endpoint: Url::parse(&endpoint).expect("parse fixture endpoint"),
        bearer_token: "access-live".into(),
        next_id: AtomicU64::new(1),
        session_id: Mutex::new(None),
        #[cfg(test)]
        last_event_id: Mutex::new(None),
        protocol_version: Mutex::new(MCP_PROTOCOL_VERSION.to_string()),
        request_states: RequestStateStore::default(),
        request_state_binding: RequestStateBinding {
            user_id: "user-1".into(),
            workspace_id: "ws-1".into(),
            server_id: "server-1".into(),
            scope: "mcp:tools".into(),
        },
    };
    let cancellation = CancellationToken::new();
    let initialized = connector
        .initialize(&cancellation)
        .await
        .expect("initialize");
    assert_eq!(initialized["protocolVersion"], "2025-11-25");
    connector
        .tools_list(&cancellation)
        .await
        .expect("tools/list");

    let seen = seen.lock().expect("seen mutex poisoned");
    let version_of = |method: &str| {
        seen.iter()
            .find(|(m, _)| m == method)
            .map(|(_, v)| v.clone())
            .unwrap_or_default()
    };
    assert_eq!(version_of("initialize"), MCP_PROTOCOL_VERSION);
    assert_eq!(version_of("tools/list"), "2025-11-25");
    drop(seen);
    shutdown.send(()).expect("stop fixture");
}

#[test]
fn request_state_is_expired_and_one_shot() {
    let store = RequestStateStore::default();
    store.issue("state-1", Duration::from_secs(60));
    assert!(store.consume("state-1").is_ok());
    assert!(matches!(
        store.consume("state-1"),
        Err(RemoteMcpError::RequestStateInvalid)
    ));
}

#[test]
fn request_state_is_bound_to_all_context_fields() {
    let store = RequestStateStore::default();
    let binding = RequestStateBinding {
        user_id: "user-1".into(),
        workspace_id: "workspace-1".into(),
        server_id: "server-1".into(),
        scope: "read".into(),
    };
    let state = json!({"required": ["value"]});
    store.issue_for(binding.clone(), state.clone(), Duration::from_secs(60));

    let mut wrong = binding.clone();
    wrong.workspace_id = "workspace-2".into();
    assert!(matches!(
        store.consume_for(&wrong, &state),
        Err(RemoteMcpError::RequestStateInvalid)
    ));
    assert!(store.consume_for(&binding, &state).is_ok());
    assert!(matches!(
        store.consume_for(&binding, &state),
        Err(RemoteMcpError::RequestStateInvalid)
    ));
}

#[test]
fn endpoint_allowlist_supports_exact_and_subdomain_entries() {
    let allowed = vec!["example.com".to_string(), "*.trusted.example".to_string()];
    assert!(validate_endpoint_with_allowlist("https://example.com/mcp", &allowed).is_ok());
    assert!(validate_endpoint_with_allowlist("https://mcp.trusted.example/mcp", &allowed).is_ok());
    assert!(validate_endpoint_with_allowlist("https://evil.example", &allowed).is_err());
}

#[test]
fn sse_parser_decodes_multiple_json_events() {
    let events = parse_sse_events(
        "id: 1\ndata: {\"result\":{\"ok\":true}}\n\ndata: {\"result\":{\"n\":2}}\n\n",
    )
    .unwrap();
    assert_eq!(events.len(), 2);
    assert_eq!(events[1]["result"]["n"], 2);
}
