// remote_handler_tests, first segment: spliced with `include!` inside the
// `mod remote_handler_tests` block, so the scope is unchanged and `use super::*`
// still resolves to the crate root.

use super::*;
use axum::body::{Body, to_bytes};
use axum::http::Request;
use std::collections::VecDeque;
use std::sync::atomic::AtomicUsize;
use tokio::net::TcpListener;
use tokio::sync::oneshot;

const TEST_WS: &str = "ws-test";

// test-global-state: allow — 豁免理由（不变量）：写入值恒定（恒为 "true"），读者
// `remote_mcp.rs:527/597` 只按值比较 ⇒ 任意并发顺序下该变量都不会出现第三种状态，也不存在
// 「本测试结束后残留影响后续测试」的情形（无测试依赖它未设置）。复核点 = 若改写入值或新增
// 读者，须重新论证该不变量，否则本豁免失效。
#[allow(unsafe_code)]
fn allow_local_http() {
    // Edition 2024: env mutation is unsafe; confined to this test binary,
    // which has no other readers of this flag.
    unsafe {
        std::env::set_var("XIHE_REMOTE_MCP_ALLOW_INSECURE_LOCAL", "true");
    }
}

/// `XIHE_CP_URL` is read by the OAuth-mode handler under test, so one test
/// pins it to its own fake control plane. Serialise the mutators, and restore on
/// drop: a dead stub URL would otherwise leak into every *later* test in the
/// process.
static PROCESS_LOCK: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

struct CpUrlPin {
    previous: Option<std::ffi::OsString>,
}

#[allow(unsafe_code)]
impl CpUrlPin {
    // test-global-state: allow — every caller holds PROCESS_LOCK; drop restores the old value.
    fn set(url: &str) -> Self {
        let previous = std::env::var_os("XIHE_CP_URL");
        // Edition 2024: env mutation is unsafe; see the PROCESS_LOCK contract above.
        unsafe {
            std::env::set_var("XIHE_CP_URL", url);
        }
        Self { previous }
    }
}

#[allow(unsafe_code)]
impl Drop for CpUrlPin {
    // test-global-state: allow — restoration half of `set`, same lock contract.
    fn drop(&mut self) {
        // Edition 2024: env mutation is unsafe (see `set`).
        unsafe {
            match self.previous.take() {
                Some(previous) => std::env::set_var("XIHE_CP_URL", previous),
                None => std::env::remove_var("XIHE_CP_URL"),
            }
        }
    }
}

/// The storageRef create branch reads `XIHE_WORKSPACE_HOST_ROOT`.
/// Pin it for the regression that storageRef-only registration still returns 200.
struct HostRootPin {
    previous: Option<std::ffi::OsString>,
}

#[allow(unsafe_code)]
impl HostRootPin {
    // test-global-state: allow — every caller holds PROCESS_LOCK; drop restores the old value.
    fn set(path: &std::path::Path) -> Self {
        let previous = std::env::var_os("XIHE_WORKSPACE_HOST_ROOT");
        unsafe {
            std::env::set_var("XIHE_WORKSPACE_HOST_ROOT", path);
        }
        Self { previous }
    }
}

#[allow(unsafe_code)]
impl Drop for HostRootPin {
    // test-global-state: allow — restoration half of `set`, same PROCESS_LOCK contract.
    fn drop(&mut self) {
        unsafe {
            match self.previous.take() {
                Some(previous) => std::env::set_var("XIHE_WORKSPACE_HOST_ROOT", previous),
                None => std::env::remove_var("XIHE_WORKSPACE_HOST_ROOT"),
            }
        }
    }
}

fn spec_json(ws_id: &str) -> serde_json::Value {
    serde_json::json!({
        "workspaceId": ws_id,
        "generation": 1,
        "sandboxSpecHash": "a".repeat(64),
        "sandboxSpec": {"profile": "strict"},
        "storageBackend": "host_directory",
        "storageRef": ws_id,
        "storageMode": "direct_attach",
        "hostPath": std::env::temp_dir().to_string_lossy(),
        "executionMode": "windows-host",
        "roots": [{
            "rootId": ws_id,
            "hostPath": std::env::temp_dir().to_string_lossy(),
            "access": "write",
        }],
    })
}

enum FakeDestroyResult {
    Error(String),
    NotFound,
}

#[derive(Default)]
struct FakeSandboxBackend {
    destroy_calls: AtomicUsize,
    destroy_results: Mutex<VecDeque<FakeDestroyResult>>,
    destroy_started: Mutex<Option<oneshot::Sender<()>>>,
    destroy_gate: Mutex<Option<oneshot::Receiver<()>>>,
}

impl FakeSandboxBackend {
    fn with_destroy_result(result: FakeDestroyResult) -> Self {
        Self {
            destroy_results: Mutex::new(VecDeque::from([result])),
            ..Self::default()
        }
    }

    fn blocked_once(started: oneshot::Sender<()>, gate: oneshot::Receiver<()>) -> Self {
        Self {
            destroy_started: Mutex::new(Some(started)),
            destroy_gate: Mutex::new(Some(gate)),
            ..Self::default()
        }
    }
}

impl SandboxBackend for FakeSandboxBackend {
    fn capabilities(&self) -> xihe_runtime::backend::Capabilities {
        xihe_runtime::backend::docker_backend_capabilities()
    }

    fn ensure<'a>(
        &'a self,
        spec: &'a xihe_runtime::backend::SandboxSpec,
    ) -> xihe_runtime::backend::BoxFuture<'a, std::result::Result<SandboxHandle, RuntimeError>>
    {
        Box::pin(async move {
            Ok(SandboxHandle {
                workspace_id: spec.workspace_id.clone(),
            })
        })
    }

    fn destroy<'a>(
        &'a self,
        handle: &'a SandboxHandle,
    ) -> xihe_runtime::backend::BoxFuture<'a, std::result::Result<(), RuntimeError>> {
        Box::pin(async move {
            self.destroy_calls.fetch_add(1, Ordering::SeqCst);
            let started = self.destroy_started.lock().await.take();
            if let Some(started) = started {
                let _ = started.send(());
            }
            let gate = self.destroy_gate.lock().await.take();
            if let Some(gate) = gate {
                let _ = gate.await;
            }
            match self.destroy_results.lock().await.pop_front() {
                Some(FakeDestroyResult::Error(detail)) => Err(RuntimeError::Docker(detail)),
                Some(FakeDestroyResult::NotFound) => {
                    Err(RuntimeError::SandboxNotFound(handle.workspace_id.clone()))
                }
                None => Ok(()),
            }
        })
    }

    fn execute<'a>(
        &'a self,
        _handle: &'a SandboxHandle,
        _operation: &'a str,
        _payload: serde_json::Value,
    ) -> xihe_runtime::backend::BoxFuture<'a, std::result::Result<serde_json::Value, RuntimeError>>
    {
        Box::pin(async { Ok(serde_json::Value::Null) })
    }
}

async fn cp_stub() -> String {
    async fn handler(Path(ws_id): Path<String>) -> impl IntoResponse {
        if ws_id == "ws-missing" {
            return (StatusCode::NOT_FOUND, "not found").into_response();
        }
        AxumJson(spec_json(&ws_id)).into_response()
    }
    let listener = TcpListener::bind("127.0.0.1:0")
        .await
        .expect("bind cp stub");
    let addr = listener.local_addr().expect("cp stub addr").to_string();
    let app = Router::new().route(
        "/internal/v1/runtime/workspaces/{ws_id}/execution-spec",
        get(handler),
    );
    tokio::spawn(async move {
        axum::serve(listener, app).await.expect("serve cp stub");
    });
    format!("http://{addr}")
}

async fn fake_mcp() -> String {
    async fn handler(request: Request<Body>) -> impl IntoResponse {
        let (_parts, body) = request.into_parts();
        let bytes = to_bytes(body, usize::MAX).await.expect("read fake body");
        let payload: serde_json::Value =
            serde_json::from_slice(&bytes).expect("fake received JSON");
        let id = payload
            .get("id")
            .cloned()
            .unwrap_or(serde_json::Value::Null);
        let response = match payload.get("method").and_then(|m| m.as_str()) {
            Some("initialize") => serde_json::json!({
                "jsonrpc": "2.0", "id": id,
                "result": {"protocolVersion": "2026-07-28", "capabilities": {}}
            }),
            Some("tools/list") => serde_json::json!({
                "jsonrpc": "2.0", "id": id,
                "result": {"tools": [
                    {"name": "fake_echo", "description": "Echo",
                     "inputSchema": {"type": "object"}}
                ]}
            }),
            Some("tools/call") => serde_json::json!({
                "jsonrpc": "2.0", "id": id,
                "result": {"content": [{"type": "text", "text": "wire-ok"}]}
            }),
            _ => serde_json::json!({"jsonrpc": "2.0", "id": id, "result": {}}),
        };
        (
            [(axum::http::header::CONTENT_TYPE, "application/json")],
            response.to_string(),
        )
    }
    let listener = TcpListener::bind("127.0.0.1:0")
        .await
        .expect("bind fake mcp");
    let addr = listener.local_addr().expect("fake mcp addr").to_string();
    let app = Router::new().fallback(any(handler));
    tokio::spawn(async move {
        axum::serve(listener, app).await.expect("serve fake mcp");
    });
    format!("http://{addr}/mcp")
}

// CP 推送的 direct_attach 注册。
fn registration_request(
    ws_id: &str,
    workspace_path: Option<String>,
    storage_ref: Option<&str>,
    execution_mode: Option<&str>,
    roots: Option<Vec<RegisterRoot>>,
) -> CreateWorkspaceRequest {
    CreateWorkspaceRequest {
        ws_id: ws_id.to_string(),
        workspace_path,
        storage_ref: storage_ref.map(str::to_string),
        profile: None,
        execution_mode: execution_mode.map(str::to_string),
        roots,
    }
}
