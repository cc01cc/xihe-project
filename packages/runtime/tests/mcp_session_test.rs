//! Real host-lane lifecycle: host and windows-mxc share a long-lived child;
//! Docker is an explicit UNSUPPORTED state; missing executables fail fast.

use std::path::Path;
use std::sync::Arc;
use std::time::{Duration, Instant};

use serde_json::{Value, json};
use xihe_runtime::error::RuntimeError;
use xihe_runtime::mcp_session::{
    McpExecutionLane, McpSessionManager, SessionStateKind, StdioServerSpec,
};

const LIFECYCLE: &str = r#"const fs = require('fs');
const hangMarker = process.argv.length > 1 ? process.argv[process.argv.length - 1] : '';
process.stdin.setEncoding('utf8');
let buffer = '';
let seq = 0;
process.stdin.on('data', (chunk) => {
  buffer += chunk;
  for (;;) {
    const end = buffer.indexOf('\n');
    if (end < 0) break;
    const line = buffer.slice(0, end);
    buffer = buffer.slice(end + 1);
    const request = JSON.parse(line);
    process.stdout.write(JSON.stringify({
      jsonrpc: '2.0',
      method: 'notifications/progress',
      params: {}
    }) + '\n');
    if (request.method === 'hang') {
      if (hangMarker) fs.writeFileSync(hangMarker, '1');
      continue;
    }
    if (request.method === 'slow') {
      setTimeout(() => {
        seq += 1;
        process.stdout.write(JSON.stringify({
          jsonrpc: '2.0',
          id: request.id,
          result: { pid: process.pid, seq, method: request.method }
        }) + '\n');
      }, 800);
      continue;
    }
    seq += 1;
    process.stdout.write(JSON.stringify({
      jsonrpc: '2.0',
      id: request.id,
      result: { pid: process.pid, seq, method: request.method }
    }) + '\n');
  }
});"#;

const HOST_PROBE: &str = r#"const os = require('os');
const fs = require('fs');
process.stdin.setEncoding('utf8');
let buffer = '';
process.stdin.on('data', (chunk) => {
  buffer += chunk;
  for (;;) {
    const end = buffer.indexOf('\n');
    if (end < 0) break;
    const line = buffer.slice(0, end);
    buffer = buffer.slice(end + 1);
    const request = JSON.parse(line);
    process.stdout.write(JSON.stringify({
      jsonrpc: '2.0',
      id: request.id,
      result: {
        pid: process.pid,
        ppid: process.ppid,
        cwd: process.cwd(),
        platform: process.platform,
        osUser: os.userInfo().username,
        stdinIsTty: Boolean(process.stdin.isTTY),
        stdoutIsTty: Boolean(process.stdout.isTTY),
        cwdIsDirectory: fs.statSync(process.cwd()).isDirectory(),
        cargoManifestDirPresent: process.env.CARGO_MANIFEST_DIR != undefined,
        userProfilePresent: process.env.USERPROFILE != undefined,
        reservedServiceKeys: Object.keys(process.env).filter((key) =>
          /^XIHE_.*_(TOKEN|SECRET)$/i.test(key)),
      }
    }) + '\n');
  }
});"#;

fn spec(server_id: &str) -> StdioServerSpec {
    StdioServerSpec {
        server_id: server_id.to_string(),
        command: "node".to_string(),
        args: vec!["-e".to_string(), LIFECYCLE.to_string()],
        spec_hash: format!("integration-{server_id}"),
    }
}

fn spec_with_marker(server_id: &str, marker: &Path) -> StdioServerSpec {
    let mut spec = spec(server_id);
    spec.args.push(marker.to_string_lossy().to_string());
    spec
}

fn host_probe_spec(server_id: &str) -> StdioServerSpec {
    StdioServerSpec {
        server_id: server_id.to_string(),
        command: "node".to_string(),
        args: vec!["-e".to_string(), HOST_PROBE.to_string()],
        spec_hash: format!("host-probe-{server_id}"),
    }
}

fn frame(id: u64, method: &str) -> Vec<u8> {
    serde_json::to_vec(&json!({
        "jsonrpc": "2.0",
        "id": id,
        "method": method,
        "params": {}
    }))
    .expect("request frame")
}

async fn call(
    manager: &McpSessionManager,
    workspace: &str,
    spec: &StdioServerSpec,
    mode: &str,
    id: u64,
    method: &str,
    timeout: Duration,
) -> Result<Value, RuntimeError> {
    manager
        .request(
            workspace,
            spec,
            mode,
            &std::env::temp_dir(),
            frame(id, method),
            timeout,
        )
        .await
}

#[tokio::test]
#[allow(unsafe_code)]
#[expect(
    clippy::await_holding_lock,
    reason = "Env isolation must span the whole async test body: the lock serializes process-wide env mutation read by the spawned child, so it cannot be released before later awaits."
)]
async fn windows_mxc_stdio_child_is_a_host_child_with_os_pipes_and_filtered_env() {
    static ENV_LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());
    let _guard = ENV_LOCK.lock().expect("env lock");
    struct Restore(Vec<(&'static str, Option<std::ffi::OsString>)>);
    impl Drop for Restore {
        #[allow(unsafe_code)]
        fn drop(&mut self) {
            for (key, value) in self.0.drain(..) {
                unsafe {
                    match value {
                        Some(value) => std::env::set_var(key, value),
                        None => std::env::remove_var(key),
                    }
                }
            }
        }
    }
    let sentinels = ["XIHE_RUNTIME_SERVICE_TOKEN", "XIHE_OPERATOR_TOKEN"];
    let _restore = Restore(
        sentinels
            .iter()
            .map(|key| (*key, std::env::var_os(key)))
            .collect(),
    );
    for key in sentinels {
        unsafe { std::env::set_var(key, "mcp-test-sentinel-not-a-secret") };
    }

    let manager = McpSessionManager::new().expect("session manager");
    let spec = host_probe_spec("host-probe-mxc");
    let workspace = tempfile::tempdir().expect("workspace");
    let request_timeout = Duration::from_secs(10);

    let response = manager
        .request(
            "ws-host-probe-mxc",
            &spec,
            "windows-mxc",
            workspace.path(),
            frame(1, "initialize"),
            request_timeout,
        )
        .await
        .expect("host probe initialize");
    let result = &response["result"];

    assert_eq!(result["platform"], "win32", "probe must run on Windows");
    assert_eq!(result["stdinIsTty"], false, "MCP stdio is piped, not a TTY");
    assert_eq!(
        result["stdoutIsTty"], false,
        "MCP stdio is piped, not a TTY"
    );
    assert_eq!(
        result["cwdIsDirectory"], true,
        "the child cwd must be a real host directory"
    );
    let cwd = result["cwd"].as_str().expect("probe cwd");
    let workspace = workspace
        .path()
        .canonicalize()
        .expect("canonical workspace");
    let reported = Path::new(cwd)
        .canonicalize()
        .expect("canonical reported cwd");
    assert_eq!(
        reported, workspace,
        "MCP child cwd must stay on the host workspace path"
    );
    assert_eq!(
        result["cargoManifestDirPresent"], false,
        "non-allowlisted Runtime env must not leak into the child"
    );
    assert_eq!(
        result["userProfilePresent"], true,
        "OS discovery keys must survive"
    );
    assert_eq!(
        result["reservedServiceKeys"],
        json!([]),
        "stdio MCP child must not inherit XIHE_*_TOKEN / XIHE_*_SECRET"
    );
    let host_user = result["osUser"].as_str().expect("host user");
    assert!(
        !host_user.is_empty(),
        "the probe must see a host Windows user"
    );
    let ppid = result["ppid"].as_u64().expect("parent pid");
    assert_eq!(
        ppid,
        u64::from(std::process::id()),
        "the stdio MCP child must be spawned directly by the host Runtime process"
    );
    let pid = result["pid"].as_u64().expect("child pid");
    assert!(pid > 0, "the child must have a host pid");

    manager.shutdown_all().await;
}

#[tokio::test]
async fn host_and_mxc_keep_one_long_lived_stdio_child() {
    let manager = McpSessionManager::new().expect("session manager");
    for (mode, workspace) in [
        ("windows-host", "ws-host-lifecycle"),
        ("windows-mxc", "ws-mxc-lifecycle"),
    ] {
        let spec = spec("lifecycle");
        let initialize = call(
            &manager,
            workspace,
            &spec,
            mode,
            1,
            "initialize",
            Duration::from_secs(10),
        )
        .await
        .expect("initialize");
        let list = call(
            &manager,
            workspace,
            &spec,
            mode,
            2,
            "tools/list",
            Duration::from_secs(10),
        )
        .await
        .expect("tools/list");
        let invoke = call(
            &manager,
            workspace,
            &spec,
            mode,
            3,
            "tools/call",
            Duration::from_secs(10),
        )
        .await
        .expect("tools/call");

        assert_eq!(initialize["result"]["seq"], 1, "mode={mode}");
        assert_eq!(list["result"]["seq"], 2, "mode={mode}");
        assert_eq!(invoke["result"]["seq"], 3, "mode={mode}");
        assert_eq!(
            initialize["result"]["pid"], list["result"]["pid"],
            "mode={mode} must reuse the same host process"
        );
        assert_eq!(
            list["result"]["pid"], invoke["result"]["pid"],
            "mode={mode} must not spawn per request"
        );
    }
    manager.shutdown_all().await;
}

/// Structural assertion: both Windows execution modes select the same host
/// process carrier, and no lane ever selects an MXC/sandbox carrier.
#[test]
fn windows_lanes_use_only_the_host_process_carrier() {
    for mode in ["windows-host", "windows-mxc"] {
        let lane = McpExecutionLane::from_execution_mode(mode);
        assert_eq!(
            lane.process_carrier(),
            Some("windows-host"),
            "mode={mode} must be carried by the host process"
        );
        let capability = lane.capability();
        assert_eq!(capability["hostProcess"], true, "mode={mode}");
        assert_eq!(
            capability["entersMxcSandbox"], false,
            "mode={mode} must not enter the MXC sandbox"
        );
    }
    assert_eq!(
        McpExecutionLane::from_execution_mode("windows-host").capability()["pathScopeAdvisoryOnly"],
        true
    );
    assert_eq!(
        McpExecutionLane::from_execution_mode("windows-mxc").capability()["pathScopeAdvisoryOnly"],
        false
    );
    for mode in ["windows-host", "windows-mxc"] {
        assert_eq!(
            McpExecutionLane::from_execution_mode(mode).capability()["hostProcess"],
            true,
            "mode={mode} must be declared as a host process"
        );
    }
    for mode in ["docker", "unsupported-mode"] {
        let lane = McpExecutionLane::from_execution_mode(mode);
        assert_eq!(lane.process_carrier(), None, "mode={mode}");
        assert_eq!(lane.capability()["available"], false, "mode={mode}");
    }
}

#[tokio::test]
async fn distinct_sessions_run_concurrently() {
    let manager = McpSessionManager::new().expect("session manager");
    let a = spec("slow-a");
    let b = spec("slow-b");
    let started = Instant::now();
    let (left, right) = tokio::join!(
        call(
            &manager,
            "ws-concurrent-a",
            &a,
            "windows-mxc",
            1,
            "slow",
            Duration::from_secs(5),
        ),
        call(
            &manager,
            "ws-concurrent-b",
            &b,
            "windows-mxc",
            1,
            "slow",
            Duration::from_secs(5),
        )
    );
    let left = left.expect("left session");
    let right = right.expect("right session");
    assert_ne!(left["result"]["pid"], right["result"]["pid"]);
    assert!(
        started.elapsed() < Duration::from_millis(1400),
        "two sessions must overlap, elapsed={:?}",
        started.elapsed()
    );
    manager.shutdown_all().await;
}

#[tokio::test]
async fn timeout_retires_the_child_and_next_call_restarts() {
    let manager = McpSessionManager::new().expect("session manager");
    let spec = spec("restart");
    let first = call(
        &manager,
        "ws-restart",
        &spec,
        "windows-mxc",
        1,
        "initialize",
        Duration::from_secs(10),
    )
    .await
    .expect("first call");
    let hung = call(
        &manager,
        "ws-restart",
        &spec,
        "windows-mxc",
        2,
        "hang",
        Duration::from_millis(250),
    )
    .await;
    assert!(
        matches!(hung, Err(RuntimeError::McpSessionBusy { .. })),
        "expected timeout, got {hung:?}"
    );
    let second = call(
        &manager,
        "ws-restart",
        &spec,
        "windows-mxc",
        3,
        "initialize",
        Duration::from_secs(10),
    )
    .await
    .expect("restarted call");
    assert_ne!(first["result"]["pid"], second["result"]["pid"]);
    assert_eq!(second["result"]["seq"], 1);
    manager.shutdown_all().await;
}

#[tokio::test]
async fn stop_server_cancels_an_in_flight_call() {
    let manager = Arc::new(McpSessionManager::new().expect("session manager"));
    let marker_dir = tempfile::tempdir().expect("marker dir");
    let marker = marker_dir.path().join("hang.marker");
    let spec = spec_with_marker("cancel", &marker);
    call(
        &manager,
        "ws-cancel",
        &spec,
        "windows-mxc",
        1,
        "initialize",
        Duration::from_secs(10),
    )
    .await
    .expect("warm session");
    let hang_manager = Arc::clone(&manager);
    let hang_spec = spec.clone();
    let hang = tokio::spawn(async move {
        call(
            &hang_manager,
            "ws-cancel",
            &hang_spec,
            "windows-mxc",
            2,
            "hang",
            Duration::from_secs(10),
        )
        .await
    });
    let deadline = Instant::now() + Duration::from_secs(3);
    while !marker.exists() {
        assert!(
            Instant::now() < deadline,
            "hung call never reached the server"
        );
        tokio::time::sleep(Duration::from_millis(20)).await;
    }
    tokio::time::timeout(
        Duration::from_secs(5),
        manager.stop_server("ws-cancel", "cancel"),
    )
    .await
    .expect("stop must interrupt the hung request");
    let result = tokio::time::timeout(Duration::from_secs(5), hang)
        .await
        .expect("hung request must finish after stop")
        .expect("join");
    assert!(result.is_err(), "cancelled request must not succeed");
    assert!(manager.servers("ws-cancel").await.is_empty());
    manager.shutdown_all().await;
}

#[tokio::test]
async fn missing_executable_fails_fast_with_a_specific_code() {
    let manager = McpSessionManager::new().expect("session manager");
    let missing = StdioServerSpec {
        server_id: "missing".to_string(),
        command: "xihe-mcp-executable-does-not-exist-1726".to_string(),
        args: Vec::new(),
        spec_hash: "missing".to_string(),
    };
    let started = Instant::now();
    let result = tokio::time::timeout(
        Duration::from_secs(2),
        call(
            &manager,
            "ws-missing",
            &missing,
            "windows-host",
            1,
            "initialize",
            Duration::from_secs(10),
        ),
    )
    .await
    .expect("missing executable must not sit in restart backoff");
    match result {
        Err(RuntimeError::McpExecutableNotFound { command, .. }) => {
            assert_eq!(command, missing.command);
        }
        other => panic!("expected MCP_EXECUTABLE_NOT_FOUND, got {other:?}"),
    }
    assert!(started.elapsed() < Duration::from_secs(2));
    let snapshots = manager.servers("ws-missing").await;
    assert_eq!(snapshots.len(), 1);
    assert_eq!(snapshots[0].state, SessionStateKind::Failed);
    assert!(
        snapshots[0]
            .last_error
            .as_deref()
            .unwrap_or_default()
            .contains("MCP executable not found")
    );
    manager.shutdown_all().await;
}

#[tokio::test]
async fn docker_is_unsupported_and_never_falls_back_to_host() {
    let manager = McpSessionManager::new().expect("session manager");
    let marker_dir = tempfile::tempdir().expect("marker dir");
    let marker = marker_dir.path().join("docker-child-started");
    let spec = spec_with_marker("docker", &marker);
    let result = call(
        &manager,
        "ws-docker",
        &spec,
        "docker",
        1,
        "initialize",
        Duration::from_secs(2),
    )
    .await;
    match result {
        Err(RuntimeError::Unsupported { capability, reason }) => {
            assert_eq!(capability, "mcp.stdio.lane");
            assert!(reason.contains("UNSUPPORTED"));
            assert!(reason.contains("Docker"));
        }
        other => panic!("expected UNSUPPORTED docker lane, got {other:?}"),
    }
    assert!(
        !marker.exists(),
        "Docker lane must not start a host child or write its marker"
    );
    assert!(manager.servers("ws-docker").await.is_empty());
    manager.shutdown_all().await;
}

#[tokio::test]
async fn host_start_failure_does_not_leave_a_running_or_retryable_session() {
    let manager = McpSessionManager::new().expect("session manager");
    let marker_dir = tempfile::tempdir().expect("marker dir");
    let marker = marker_dir.path().join("missing-executable-started");
    let missing = StdioServerSpec {
        server_id: "missing-after-spawn".to_string(),
        command: "xihe-mcp-executable-does-not-exist-1945".to_string(),
        args: vec![marker.to_string_lossy().to_string()],
        spec_hash: "missing-after-spawn".to_string(),
    };
    let result = call(
        &manager,
        "ws-missing-after-spawn",
        &missing,
        "windows-mxc",
        1,
        "initialize",
        Duration::from_secs(2),
    )
    .await;
    match result {
        Err(RuntimeError::McpExecutableNotFound { command, .. }) => {
            assert_eq!(command, missing.command);
        }
        other => panic!("expected MCP_EXECUTABLE_NOT_FOUND, got {other:?}"),
    }
    assert!(
        !marker.exists(),
        "a failed spawn must not leave a child behind"
    );
    let snapshots = manager.servers("ws-missing-after-spawn").await;
    assert_eq!(
        snapshots.len(),
        1,
        "the failed attempt keeps one diagnostic snapshot"
    );
    assert_eq!(snapshots[0].state, SessionStateKind::Failed);
    manager.shutdown_all().await;
}
