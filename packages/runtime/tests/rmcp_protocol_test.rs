use std::path::PathBuf;
use std::process::{Child, Command, Stdio};
use std::sync::Mutex;
use std::time::{Duration, Instant};

use rmcp::model::{ProtocolVersion, RequestStateCodec, SealOptions};
use xihe_runtime::mcp_protocol::{
    LEGACY_INITIALIZE_VERSION, STATELESS_PROTOCOL_VERSION, server_supported_versions,
};

use axum::Router;
use axum::extract::State;
use axum::http::StatusCode;
use axum::http::Uri;
use axum::http::header::CONTENT_TYPE;
use axum::response::{IntoResponse, Response};
use axum::routing::any;
use serde_json::{Value, json};
use tempfile::TempDir;
use tokio::net::TcpListener;
use tokio::sync::oneshot;
use uuid::Uuid;

#[test]
fn request_state_round_trips_with_associated_data() {
    let codec = RequestStateCodec::try_new(b"xihe-test-request-state-key-32-bytes!!")
        .expect("test key meets the minimum length");
    let sealed = codec.seal_with(
        b"workspace=ws-1;step=2",
        &SealOptions::new().associated_data(b"user=u-1|server=remote"),
    );

    let payload = codec
        .open_with(&sealed, b"user=u-1|server=remote")
        .expect("matching associated data should open");
    assert_eq!(payload, b"workspace=ws-1;step=2");
}

#[test]
fn request_state_rejects_tampering_and_wrong_associated_data() {
    let codec = RequestStateCodec::try_new(b"xihe-test-request-state-key-32-bytes!!")
        .expect("test key meets the minimum length");
    let sealed = codec.seal_with(
        b"state",
        &SealOptions::new()
            .associated_data(b"workspace=ws-1")
            .ttl(Duration::from_secs(60)),
    );

    assert!(
        codec
            .open_with(&format!("{sealed}x"), b"workspace=ws-1")
            .is_err()
    );
    assert!(codec.open_with(&sealed, b"workspace=ws-2").is_err());
}

#[test]
fn runtime_protocol_target_is_mcp_2026_07_28() {
    assert_eq!(ProtocolVersion::V_2026_07_28.as_str(), "2026-07-28");
}

#[test]
fn server_advertises_the_stateless_generation_first() {
    let versions = server_supported_versions();
    assert_eq!(
        versions.first().map(ProtocolVersion::as_str),
        Some(STATELESS_PROTOCOL_VERSION),
        "the newest advertised generation must be the stateless one"
    );
    assert!(
        versions
            .iter()
            .any(|version| version.as_str() == LEGACY_INITIALIZE_VERSION),
        "legacy clients still negotiate 2025-11-25 over initialize"
    );
}

#[test]
fn initialize_negotiation_cannot_name_the_stateless_generation() {
    // rmcp echoes the requested version only when it still has an initialize
    // handshake; 2026-07-28 moved the lifecycle into per-request `_meta`
    // (SEP-2567), so an initialize request always falls back to 2025-11-25.
    assert!(!ProtocolVersion::V_2026_07_28.has_initialize());
    assert_eq!(
        ProtocolVersion::LATEST_WITH_INITIALIZE.as_str(),
        LEGACY_INITIALIZE_VERSION
    );
    assert!(ProtocolVersion::V_2025_11_25.has_initialize());
}

// ---------------------------------------------------------------------------
// Proof that rmcp 3.11 rejects undeclared capabilities by default (real path,
// zero protocol mocks).
// Topology (tests must not enable rmcp's `client` feature):
//   * `env!("CARGO_BIN_EXE_xihe-runtime")` — the real product binary, a real process.
//     `env!` is used instead of a hard-coded target dir: a hard-coded
//     `packages/runtime/target/debug/` starts a stale artifact whose older rmcp
//     returns an empty 200 list for `prompts/list`; the real target lives outside
//     the package directory.
//   * axum fake CP — serves only a targeted ExecutionSpec with
//     `storageMode=direct_attach` + `executionMode=windows-host`, taking the
//     materialization branch that never touches Docker.
//   * reqwest — sends raw JSON-RPC 2.0 to the real streamable-HTTP endpoint.
// Every assertion is on the JSON-RPC envelope on the wire, not on internal returns.
// ---------------------------------------------------------------------------

/// rmcp 3.11.0 rejects unadvertised capability methods by default.
const GATE_MIN_RMCP_VERSION: (u32, u32, u32) = (3, 11, 0);
/// JSON-RPC 的 -32601 Method not found（`rmcp::model::ErrorCode::METHOD_NOT_FOUND`）。
const METHOD_NOT_FOUND: i64 = -32601;
const PROBE_FILE: &str = "capability-probe.txt";
const PROBE_MARKER: &str = "task-1088-capability-probe";
const PROBE_TOKEN: &str = "task-1088-test-token";
#[cfg(windows)]
const CREATE_NO_WINDOW: u32 = 0x0800_0000;

/// 一次 JSON-RPC 往返在 wire 上的读数。
struct WireCall {
    status: u16,
    envelope: Value,
    raw: String,
    session_id: Option<String>,
}

impl WireCall {
    fn describe(&self) -> String {
        format!(
            "http={} accept={} envelope={} raw={}",
            self.status,
            self.session_id.as_deref().unwrap_or("-"),
            self.envelope,
            self.raw.replace('\n', "\\n")
        )
    }
}

/// 传输层取帧：streamable-HTTP 在 `json_response=false`（runtime 用 config 默认值）
/// 时回 `text/event-stream`，也兼容纯 JSON 响应体。JSON 解码一律交给 serde_json，
/// 这里只做 SSE 的 `data:` 前缀剥离（传输封装，不是文件格式解析）。
fn parse_json_rpc_wire(body: &str) -> Value {
    let trimmed = body.trim();
    if let Ok(value) = serde_json::from_str::<Value>(trimmed)
        && value.get("jsonrpc").is_some()
    {
        return value;
    }
    for line in trimmed.lines() {
        let Some(payload) = line.strip_prefix("data:") else {
            continue;
        };
        if let Ok(value) = serde_json::from_str::<Value>(payload.trim())
            && value.get("jsonrpc").is_some()
        {
            return value;
        }
    }
    Value::Null
}

fn dotted_triple(value: &str) -> Option<(u32, u32, u32)> {
    let mut parts = value.split('.');
    let major = parts.next()?.parse().ok()?;
    let minor = parts.next()?.parse().ok()?;
    let patch = parts.next().unwrap_or("0").parse().ok()?;
    Some((major, minor, patch))
}

fn initialize_params(version: &str) -> Value {
    json!({
        "protocolVersion": version,
        "capabilities": {},
        "clientInfo": {"name": "rmcp-protocol-test", "version": "0.1.0"}
    })
}

async fn cp_handler(State(spec): State<Value>, uri: Uri) -> Response {
    if uri.path().ends_with("/execution-spec") {
        return ([(CONTENT_TYPE, "application/json")], spec.to_string()).into_response();
    }
    (StatusCode::NOT_FOUND, "{\"error\":\"stub-404\"}").into_response()
}

/// 真进程 + 假 CP 的测试夹具。Drop 里成对清理：先停假 CP，再 kill+wait 子进程。
struct CapabilityGateHarness {
    endpoint: String,
    client: reqwest::Client,
    child: Mutex<Child>,
    log_dir: PathBuf,
    cp_shutdown: Mutex<Option<oneshot::Sender<()>>>,
    workspace_root: TempDir,
    workspace_leaf: String,
}

impl Drop for CapabilityGateHarness {
    fn drop(&mut self) {
        if let Some(sender) = self
            .cp_shutdown
            .get_mut()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .take()
            && let Err(_sent) = sender.send(())
        {
            // 假 CP 任务已经结束；没有需要等待的资源。
        }
        let child = self
            .child
            .get_mut()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let _ = child.kill();
        let _ = child.wait();
    }
}

impl CapabilityGateHarness {
    async fn start() -> Self {
        let workspace_root = TempDir::new().expect("workspace root temp dir");
        let workspace_id = format!("ws1088-{}", Uuid::new_v4().simple());
        let workspace_path = workspace_root.path().join(&workspace_id);
        std::fs::create_dir_all(&workspace_path).expect("workspace dir");
        std::fs::write(workspace_path.join(PROBE_FILE), format!("{PROBE_MARKER}\n"))
            .expect("probe file");
        let host_path = workspace_path.to_string_lossy().replace('\\', "/");

        let workspace_leaf = workspace_id.clone();
        let spec = json!({
            "workspaceId": workspace_id,
            "generation": 1,
            "sandboxSpecHash": "a".repeat(64),
            "sandboxSpec": {"profile": "strict"},
            "storageBackend": "host_directory",
            "storageRef": workspace_id,
            "storageMode": "direct_attach",
            "executionMode": "windows-host",
            "hostPath": host_path,
            "roots": [{"rootId": workspace_id, "hostPath": host_path}],
        });

        let (shutdown_tx, shutdown_rx) = oneshot::channel();
        let cp_listener = TcpListener::bind("127.0.0.1:0")
            .await
            .expect("bind cp stub");
        let cp_addr = cp_listener.local_addr().expect("cp stub addr");
        tokio::spawn(async move {
            let app = Router::new().fallback(any(cp_handler)).with_state(spec);
            let _ = axum::serve(cp_listener, app)
                .with_graceful_shutdown(async move {
                    let _ = shutdown_rx.await;
                })
                .await;
        });

        // 端口：先占一个再释放，然后把同一个号交给子进程。
        let port_probe = TcpListener::bind("127.0.0.1:0")
            .await
            .expect("probe runtime port");
        let runtime_port = port_probe.local_addr().expect("runtime port").port();
        drop(port_probe);

        let log_dir = workspace_root.path().join("logs");
        std::fs::create_dir_all(&log_dir).expect("log dir");
        let state_dir = workspace_root.path().join("state");

        let mut command = Command::new(env!("CARGO_BIN_EXE_xihe-runtime"));
        #[cfg(windows)]
        {
            // 同 src/checkpoint.rs:876 的既有范式：trait 只在 windows 上存在。
            use std::os::windows::process::CommandExt;
            command.creation_flags(CREATE_NO_WINDOW);
        }
        let child = command
            .current_dir(workspace_root.path())
            .env("XIHE_RUNTIME_HOST", "127.0.0.1")
            .env("XIHE_RUNTIME_PORT", runtime_port.to_string())
            .env("XIHE_CP_URL", format!("http://{cp_addr}"))
            .env("XIHE_RUNTIME_INBOUND_TOKEN", PROBE_TOKEN)
            .env("XIHE_RUNTIME_SERVICE_TOKEN", "task-1088-test-service-token")
            .env("XIHE_WORKSPACE_HOST_ROOT", workspace_root.path())
            .env("XIHE_RUNTIME_STATE_DIR", &state_dir)
            .env("XIHE_LOG_DIR", &log_dir)
            .env("XIHE_ENV", "test")
            .env("XIHE_CHANNEL_URL", "")
            .env("RUST_LOG", "warn")
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            // 日志走文件（runtime 自己写 runtime.log），不把管道攥在手里：
            // 不读的管道缓冲区写满会反过来卡住被测服务。
            .stderr(Stdio::null())
            .spawn()
            .expect("spawn the real xihe-runtime binary");

        Self {
            endpoint: format!(
                "http://127.0.0.1:{runtime_port}/internal/v1/runtime/workspaces/{workspace_id}/mcp"
            ),
            client: reqwest::Client::builder()
                .timeout(Duration::from_secs(30))
                .build()
                .expect("reqwest client"),
            child: Mutex::new(child),
            log_dir,
            cp_shutdown: Mutex::new(Some(shutdown_tx)),
            workspace_root,
            workspace_leaf,
        }
    }

    fn is_alive(&self) -> bool {
        let mut child = self
            .child
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        !matches!(child.try_wait(), Ok(Some(_status)))
    }

    /// 宿主侧独立读一次探针文件（不经服务端）：`tools/call` 的返回必须与它逐字相同，
    /// 否则「读到了探针」这句话就只是服务端自己说的。TempDir 由本结构持有，
    /// 因此在 harness 存活期间必然可读。
    fn probe_file_on_host(&self) -> String {
        std::fs::read_to_string(
            self.workspace_root
                .path()
                .join(&self.workspace_leaf)
                .join(PROBE_FILE),
        )
        .expect("probe file must stay readable while the harness owns the temp dir")
    }

    /// 失败诊断用：runtime 自己的 JSON 日志尾部（不是 sleep 猜出来的读数）。
    fn boot_log_tail(&self) -> String {
        let Ok(entries) = std::fs::read_dir(&self.log_dir) else {
            return "(no log dir)".to_string();
        };
        let mut text = String::new();
        for entry in entries.flatten() {
            let name = entry.file_name().to_string_lossy().to_string();
            if !name.starts_with("runtime.log") {
                continue;
            }
            if let Ok(chunk) = std::fs::read_to_string(entry.path()) {
                text.push_str(&chunk);
            }
        }
        text.lines()
            .rev()
            .take(12)
            .collect::<Vec<_>>()
            .into_iter()
            .rev()
            .collect::<Vec<_>>()
            .join("\n")
    }

    async fn post_raw(&self, body: Value, session: Option<&str>) -> WireCall {
        let mut request = self
            .client
            .post(&self.endpoint)
            .header(CONTENT_TYPE, "application/json")
            // spec 要求同时接受两种媒体，否则 rmcp 直接 406。
            .header("accept", "application/json, text/event-stream")
            .header("x-runtime-inbound-token", PROBE_TOKEN);
        if let Some(session_id) = session {
            request = request.header("mcp-session-id", session_id);
        }
        let response = request
            .body(body.to_string())
            .send()
            .await
            .unwrap_or_else(|error| {
                panic!(
                    "{} request did not reach the server: {error}",
                    body["method"]
                )
            });
        let status = response.status().as_u16();
        let session_id = response
            .headers()
            .get("mcp-session-id")
            .and_then(|value| value.to_str().ok())
            .map(str::to_string);
        let raw = response.text().await.unwrap_or_default();
        WireCall {
            status,
            envelope: parse_json_rpc_wire(&raw),
            raw,
            session_id,
        }
    }

    async fn rpc(&self, id: u64, method: &str, params: Value, session: Option<&str>) -> WireCall {
        self.post_raw(
            json!({"jsonrpc":"2.0","id":id,"method":method,"params":params}),
            session,
        )
        .await
    }

    /// readiness 探针（不是固定 sleep）：轮询 `initialize` 直到成功，
    /// 子进程先死或超过 deadline 就把 boot log 原样抛出来。
    async fn wait_until_ready(&self) -> (String, Value) {
        let deadline = Instant::now() + Duration::from_secs(60);
        let mut attempts = 0_u32;
        loop {
            attempts += 1;
            let call = self
                .rpc(
                    1,
                    "initialize",
                    initialize_params(LEGACY_INITIALIZE_VERSION),
                    None,
                )
                .await;
            let last = call.describe();
            if call.status == 200 && call.envelope["result"].is_object() {
                let session_id = call.session_id.clone().unwrap_or_else(|| {
                    panic!("initialize returned no session id: {}", call.describe())
                });
                println!(
                    "READY attempts={attempts} protocolVersion={} rmcp={}",
                    call.envelope["result"]["protocolVersion"],
                    call.envelope["result"]["serverInfo"]["version"]
                );
                return (session_id, call.envelope["result"].clone());
            }
            if !self.is_alive() {
                panic!(
                    "runtime exited before readiness after {attempts} probes; last={last}\nboot:\n{}",
                    self.boot_log_tail()
                );
            }
            if Instant::now() >= deadline {
                panic!(
                    "runtime not ready within 60s after {attempts} probes; last={last}\nboot:\n{}",
                    self.boot_log_tail()
                );
            }
            tokio::time::sleep(Duration::from_millis(50)).await;
        }
    }

    async fn notify_initialized(&self, session: &str) {
        self.post_raw(
            json!({"jsonrpc":"2.0","method":"notifications/initialized"}),
            Some(session),
        )
        .await;
    }
}

fn assert_method_not_found(call: &WireCall, method: &str) {
    assert!(
        call.status < 500,
        "{method}: 未声明能力必须是协议级错误，不能是 5xx 服务端故障；{}",
        call.describe()
    );
    assert!(
        call.envelope.get("error").is_some(),
        "{method}: 期望 JSON-RPC error envelope，实得{}",
        call.describe()
    );
    assert!(
        call.envelope.get("result").is_none(),
        "{method}: 不许「成功返回空列表」蒙过去；{}",
        call.describe()
    );
    assert_eq!(
        call.envelope["error"]["code"].as_i64(),
        Some(METHOD_NOT_FOUND),
        "{method}: 错误码必须是 -32601 MethodNotFound；{}",
        call.describe()
    );
}

fn assert_tools_list_usable(call: &WireCall) -> Vec<String> {
    let tools = call.envelope["result"]["tools"]
        .as_array()
        .unwrap_or_else(|| panic!("tools/list unusable: {}", call.describe()))
        .clone();
    assert!(
        !tools.is_empty(),
        "tools/list 必须非空；{}",
        call.describe()
    );
    let names: Vec<String> = tools
        .iter()
        .filter_map(|tool| tool["name"].as_str().map(str::to_string))
        .collect();
    assert!(
        names.iter().any(|name| name == "read_file"),
        "已声明的 tools 面里必须有 read_file，实得 {} 个工具",
        names.len()
    );
    names
}

fn assert_tools_call_usable(call: &WireCall, host_content: &str) {
    assert_eq!(
        call.envelope["error"].as_str().unwrap_or(""),
        "",
        "tools/call 不能带回 JSON-RPC error；{}",
        call.describe()
    );
    assert!(
        call.envelope["result"].is_object(),
        "tools/call 必须拿到 result；{}",
        call.describe()
    );
    assert_ne!(
        call.envelope["result"]["isError"].as_bool(),
        Some(true),
        "tools/call 的业务结果不能是 isError；{}",
        call.describe()
    );
    let text = call.envelope["result"]["content"]
        .as_array()
        .map(|items| {
            items
                .iter()
                .filter_map(|item| item["text"].as_str())
                .collect::<Vec<_>>()
                .join("")
        })
        .unwrap_or_default();
    assert!(
        text.contains(PROBE_MARKER),
        "tools/call 必须真的读到临时工作区里的探针文件（证明走的是真实链路，不是替身数据）；实得文本={text:?}"
    );
    assert_eq!(
        text, host_content,
        "tools/call 的返回必须与宿主侧同一文件逐字相同（否则服务端读的不是这个工作区）"
    );
}

#[tokio::test]
async fn undeclared_capabilities_are_rejected_while_declared_tools_stay_usable() {
    let harness = CapabilityGateHarness::start().await;
    let (session, result) = harness.wait_until_ready().await;

    // The installed version must prove itself on the wire, not just via command exit.
    let advertised = result["serverInfo"]["version"].as_str().unwrap_or_default();
    let parsed = dotted_triple(advertised).unwrap_or((0, 0, 0));
    assert!(
        parsed >= GATE_MIN_RMCP_VERSION,
        "capability gate 的反证只有在 rmcp >= {GATE_MIN_RMCP_VERSION:?} 上才成立，wire 实报 {advertised:?}（旧产物会把未声明能力当空列表成功返回）"
    );

    // 服务端声明面：只声明 tools。未声明的 prompts/resources 必须缺席，而不是声明了空实现。
    let capabilities = &result["capabilities"];
    assert!(
        capabilities["tools"].is_object(),
        "initialize 必须声明 tools 能力，实得{}",
        capabilities
    );
    assert!(
        capabilities.get("prompts").is_none(),
        "prompts 能力不该被声明（声明了就等于本卡前提被推翻）：{}",
        capabilities
    );
    assert!(
        capabilities.get("resources").is_none(),
        "resources 能力不该被声明：{}",
        capabilities
    );

    harness.notify_initialized(&session).await;

    // 反证二：同一会话里已声明的 tools 面保持可用（放在前面，证明拒绝不是全局挡路）。
    let tools = harness
        .rpc(2, "tools/list", json!({}), Some(&session))
        .await;
    let names = assert_tools_list_usable(&tools);
    let call = harness
        .rpc(
            3,
            "tools/call",
            json!({"name": "read_file", "arguments": {"path": PROBE_FILE}}),
            Some(&session),
        )
        .await;
    assert_tools_call_usable(&call, harness.probe_file_on_host().as_str());

    // Negative proof: all four undeclared methods return -32601.
    let negatives: [(u64, &str, Value); 4] = [
        (4, "prompts/list", json!({})),
        (5, "resources/list", json!({})),
        (6, "prompts/get", json!({"name": "task-1088-absent"})),
        (
            7,
            "resources/read",
            json!({"uri": "file:///task-1088-absent.txt"}),
        ),
    ];
    for (id, method, params) in negatives {
        let rejected = harness.rpc(id, method, params, Some(&session)).await;
        assert_method_not_found(&rejected, method);
        // 逐条把 wire 原文打出来：绿读数本身也要能被下一个人核对，而不是只剩一行汇总。
        println!("REJECTED {method} {}", rejected.describe());
    }

    // 「不能 panic」也是判据：负面调用之后服务必须还活着。
    assert!(
        harness.is_alive(),
        "未声明能力调用不得让服务端崩溃；boot:\n{}",
        harness.boot_log_tail()
    );
    println!(
        "CAPABILITY_GATE_PAIRING OK tools={} rmcp={advertised} rejected=4/4",
        names.len()
    );
}

#[tokio::test]
async fn negative_capability_calls_do_not_poison_the_session_for_declared_tools() {
    // 与上一支相反的调用顺序：先挨拒绝、再用已声明能力。
    // 只有两个方向都成立，才能说「拒绝未声明」既没有挡路，也没有把会话打死。
    let harness = CapabilityGateHarness::start().await;
    let (session, _result) = harness.wait_until_ready().await;
    harness.notify_initialized(&session).await;

    let prompts = harness
        .rpc(2, "prompts/list", json!({}), Some(&session))
        .await;
    assert_method_not_found(&prompts, "prompts/list");
    let read = harness
        .rpc(
            3,
            "resources/read",
            json!({"uri": "file:///task-1088-absent.txt"}),
            Some(&session),
        )
        .await;
    assert_method_not_found(&read, "resources/read");

    let tools = harness
        .rpc(4, "tools/list", json!({}), Some(&session))
        .await;
    assert_tools_list_usable(&tools);
    let call = harness
        .rpc(
            5,
            "tools/call",
            json!({"name": "read_file", "arguments": {"path": PROBE_FILE}}),
            Some(&session),
        )
        .await;
    assert_tools_call_usable(&call, harness.probe_file_on_host().as_str());
    assert!(
        harness.is_alive(),
        "拒绝之后同一会话仍须可用，且服务不得退出；boot:\n{}",
        harness.boot_log_tail()
    );
    println!("CAPABILITY_GATE_NO_POISONING OK");
}
