//! checkpoint_handler_tests 的 fixture / 请求辅助（自 main.rs 原样搬移，task-1262 刀 5）。
//! 函数体零改动；仅把 fn 改为 pub(crate)，以便同族两个用例文件共用。

#![allow(dead_code)]

use std::collections::BTreeMap;
use std::sync::Arc;

use axum::body::{Body, to_bytes};
use axum::http::{Method, Request};
use tempfile::TempDir;

use xihe_runtime::checkpoint_api::CheckpointService;

#[allow(unused_imports)]
use crate::remote_handler_tests::test_state;
use crate::*;

pub(crate) use axum::http::StatusCode;

pub(crate) const WS: &str = "ws-checkpoint";
pub(crate) const AUTH: &str = xihe_runtime::runtime_auth::TEST_INBOUND_TOKEN;
pub(crate) const DIAGNOSTICS_URI: &str = "/internal/v1/runtime/diagnostics";
pub(crate) const CAPTURE_URI: &str =
    "/internal/v1/runtime/workspaces/ws-checkpoint/checkpoints/capture";

pub(crate) async fn state_with(service: CheckpointService) -> Arc<AppState> {
    let host_root = service.engine().host_root().to_path_buf();
    state_with_root(service, &host_root.join(WS)).await
}

/// Test app whose targeted ExecutionSpec declares one root for `ws-checkpoint`.
/// `refresh_checkpoint_work_tree` re-fetches the spec before every checkpoint
/// request (task-2089), so the fixture needs a reachable CP stub; otherwise it
/// clears the manually registered roots and every capture fails closed.
pub(crate) async fn state_with_root(
    service: CheckpointService,
    root_path: &std::path::Path,
) -> Arc<AppState> {
    state_for_spec_root(service, WS, root_path).await
}

async fn state_for_spec_root(
    service: CheckpointService,
    workspace: &str,
    root_path: &std::path::Path,
) -> Arc<AppState> {
    let route_path = "/internal/v1/runtime/workspaces/{ws_id}/execution-spec".to_string();
    let mut specs = BTreeMap::new();
    specs.insert(workspace.to_string(), root_path.to_path_buf());
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
        .await
        .expect("bind checkpoint spec stub");
    let address = listener.local_addr().expect("checkpoint spec stub address");
    tokio::spawn(async move {
        let router = axum::Router::new().route(
            &route_path,
            axum::routing::get(
                move |axum::extract::Path(ws_id): axum::extract::Path<String>| {
                    let specs = specs.clone();
                    async move {
                        let Some(path) = specs.get(&ws_id) else {
                            return (StatusCode::NOT_FOUND, "not found").into_response();
                        };
                        axum::Json(serde_json::json!({
                            "workspaceId": ws_id,
                            "generation": 1,
                            "sandboxSpecHash": "d".repeat(64),
                            "sandboxSpec": {"profile": "strict"},
                            "storageBackend": "host_directory",
                            "storageRef": ws_id,
                            "storageMode": "direct_attach",
                            "hostPath": path.to_string_lossy(),
                            "executionMode": "windows-host",
                            "roots": [{
                                "rootId": ws_id,
                                "hostPath": path.to_string_lossy(),
                                "access": "write"
                            }],
                        }))
                        .into_response()
                    }
                },
            ),
        );
        let _ = axum::serve(listener, router).await;
    });

    let base = crate::remote_handler_tests::test_state(&format!("http://{address}")).await;
    let mut state = (*base).clone();
    state.checkpoints = Arc::new(service);
    // refresh_checkpoint_work_tree only refreshes an instance present in the
    // registry; otherwise it clears both the work tree and declared roots.
    state
        .registry
        .register_external(workspace, &root_path.to_string_lossy(), "windows-host")
        .await;
    state.checkpoints.set_declared_roots(
        workspace,
        vec![(
            workspace.to_string(),
            root_path.to_string_lossy().into_owned(),
        )],
    );
    Arc::new(state)
}

/// Registers one declared root the way the materialization/refresh path does.
/// Checkpoint capture/restore are explicit-root operations, so every fixture
/// that exercises them must declare the root it requests.
pub(crate) fn declare_primary_root(
    state: &Arc<AppState>,
    workspace: &str,
    host_path: &std::path::Path,
) {
    state.checkpoints.set_declared_roots(
        workspace,
        vec![(
            workspace.to_string(),
            host_path.to_string_lossy().into_owned(),
        )],
    );
}

pub(crate) fn workspace_root() -> TempDir {
    let temp = TempDir::new().expect("fixture tempdir");
    std::fs::create_dir_all(temp.path().join(WS)).expect("fixture workspace");
    temp
}

pub(crate) async fn send_with_auth(
    state: &Arc<AppState>,
    method: Method,
    uri: &str,
    body: Option<serde_json::Value>,
    auth: Option<&str>,
) -> (StatusCode, serde_json::Value) {
    let mut builder = Request::builder().method(method).uri(uri);
    if let Some(auth) = auth {
        builder = builder.header(xihe_runtime::runtime_auth::INBOUND_HEADER, auth);
    }
    let request = match body {
        Some(value) => builder
            .header(axum::http::header::CONTENT_TYPE, "application/json")
            .body(Body::from(value.to_string()))
            .expect("request"),
        None => builder.body(Body::empty()).expect("request"),
    };
    let response = tower::ServiceExt::oneshot(crate::build_app_router(state), request)
        .await
        .expect("infallible router");
    let status = response.status();
    let bytes = to_bytes(response.into_body(), usize::MAX)
        .await
        .expect("response body");
    let json = if bytes.is_empty() {
        serde_json::Value::Null
    } else {
        serde_json::from_slice(&bytes).expect("JSON response body")
    };
    (status, json)
}

pub(crate) async fn send(
    state: &Arc<AppState>,
    method: Method,
    uri: &str,
    body: Option<serde_json::Value>,
) -> (StatusCode, serde_json::Value) {
    send_with_auth(state, method, uri, body, Some(AUTH)).await
}

pub(crate) async fn capture_checkpoint(
    state: &Arc<AppState>,
    workspace: &str,
    run_id: &str,
    abnormal: bool,
) -> (StatusCode, serde_json::Value) {
    send(
        state,
        Method::POST,
        &format!("/internal/v1/runtime/workspaces/{workspace}/checkpoints/capture"),
        Some(serde_json::json!({
            "runId": run_id,
            "actor": "tester",
            "callId": "call-1",
            "abnormal": abnormal,
            "rootId": workspace,
        })),
    )
    .await
}

pub(crate) async fn restore_preview(
    state: &Arc<AppState>,
    workspace: &str,
    slice_ref: &str,
) -> (StatusCode, serde_json::Value) {
    send(
        state,
        Method::POST,
        &format!("/internal/v1/runtime/workspaces/{workspace}/checkpoints/revert/preview"),
        Some(serde_json::json!({"sliceRef": slice_ref, "rootId": workspace})),
    )
    .await
}

pub(crate) async fn restore_execute(
    state: &Arc<AppState>,
    workspace: &str,
    slice_ref: &str,
    acknowledge_type_changes: Vec<String>,
) -> (StatusCode, serde_json::Value) {
    send(
        state,
        Method::POST,
        &format!("/internal/v1/runtime/workspaces/{workspace}/checkpoints/revert"),
        Some(serde_json::json!({
            "sliceRef": slice_ref,
            "acknowledgeTypeChanges": acknowledge_type_changes,
            "rootId": workspace,
        })),
    )
    .await
}

pub(crate) async fn require_git(service: &CheckpointService) -> bool {
    let diagnostics = service.diagnostics().await;
    assert!(
        diagnostics.capable,
        "checkpoint handler tests require a real host git >= 2.20 (spec/test-migration §8): {:?}",
        diagnostics.git_version
    );
    true
}

pub(crate) fn null_device() -> &'static str {
    #[cfg(windows)]
    {
        "NUL"
    }
    #[cfg(not(windows))]
    {
        "/dev/null"
    }
}

pub(crate) fn git_in(dir: &std::path::Path, args: &[&str]) {
    let output = std::process::Command::new("git")
        .args(args)
        .current_dir(dir)
        .env("GIT_CONFIG_GLOBAL", null_device())
        .env("GIT_CONFIG_SYSTEM", null_device())
        .env("GIT_AUTHOR_NAME", "handler-test")
        .env("GIT_AUTHOR_EMAIL", "handler-test@example.com")
        .env("GIT_COMMITTER_NAME", "handler-test")
        .env("GIT_COMMITTER_EMAIL", "handler-test@example.com")
        .output()
        .expect("spawn fixture git");
    assert!(
        output.status.success(),
        "git {args:?} failed in {}: {}",
        dir.display(),
        String::from_utf8_lossy(&output.stderr)
    );
}

pub(crate) async fn send_text(
    state: &Arc<AppState>,
    uri: &str,
) -> (StatusCode, Option<String>, String) {
    let request = Request::builder()
        .method(Method::GET)
        .uri(uri)
        .header(xihe_runtime::runtime_auth::INBOUND_HEADER, AUTH)
        .body(Body::empty())
        .expect("request");
    let response = tower::ServiceExt::oneshot(build_app_router(state), request)
        .await
        .expect("infallible router");
    let status = response.status();
    let content_type = response
        .headers()
        .get(axum::http::header::CONTENT_TYPE)
        .and_then(|value| value.to_str().ok())
        .map(str::to_string);
    let bytes = to_bytes(response.into_body(), usize::MAX)
        .await
        .expect("response body");
    (
        status,
        content_type,
        String::from_utf8_lossy(&bytes).into_owned(),
    )
}
