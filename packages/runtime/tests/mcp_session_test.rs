//! D-1983 integration boundary: stdio MCP runs on the Windows host lane and
//! the retired Docker lane fails closed without falling back to the host.

use std::time::Duration;

use serde_json::json;
use xihe_runtime::error::RuntimeError;
use xihe_runtime::mcp_session::{McpSessionManager, StdioServerSpec};

const ECHO: &str = r#"process.stdin.setEncoding('utf8');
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
      result: { ok: true, method: request.method }
    }) + '\n');
  }
});"#;

fn node_echo_spec() -> StdioServerSpec {
    StdioServerSpec {
        server_id: "node-echo".to_string(),
        command: "node".to_string(),
        args: vec!["-e".to_string(), ECHO.to_string()],
        spec_hash: "integration".to_string(),
    }
}

#[tokio::test]
async fn host_lane_roundtrips_and_docker_lane_fails_closed() {
    let manager = McpSessionManager::new().expect("session manager");
    let spec = node_echo_spec();
    let workspace = std::env::temp_dir();
    let frame = serde_json::to_vec(&json!({
        "jsonrpc": "2.0",
        "id": 1,
        "method": "initialize",
        "params": {}
    }))
    .expect("request frame");

    let response = manager
        .request(
            "ws-mcp-host",
            &spec,
            "windows-host",
            &workspace,
            frame.clone(),
            Duration::from_secs(20),
        )
        .await
        .expect("host lane must round-trip");
    assert_eq!(response["id"], 1);
    assert_eq!(response["result"]["ok"], true);

    let retired = manager
        .request(
            "ws-mcp-host",
            &spec,
            "docker",
            &workspace,
            frame,
            Duration::from_secs(20),
        )
        .await;
    match retired {
        Err(RuntimeError::McpSessionFailed { reason, .. }) => {
            assert!(
                reason.contains("docker lane is retired"),
                "unexpected reason: {reason}"
            );
        }
        other => panic!("docker lane must fail closed, got {other:?}"),
    }

    manager.shutdown_all().await;
}
