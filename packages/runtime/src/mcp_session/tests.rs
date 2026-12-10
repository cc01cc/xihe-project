//! Split out of `mcp_session.rs` to keep the file-size gate green.

use super::*;

#[test]
fn restart_policy_backoff_then_cooldown_half_open() {
    let mut policy = RestartPolicy::new();
    assert_eq!(policy.attempt(), 0);
    assert_eq!(
        policy.on_failure(),
        PolicyOutcome::RetryIn(Duration::from_secs(1))
    );
    assert_eq!(
        policy.on_failure(),
        PolicyOutcome::RetryIn(Duration::from_secs(5))
    );
    assert_eq!(
        policy.on_failure(),
        PolicyOutcome::RetryIn(Duration::from_secs(15))
    );
    assert_eq!(policy.on_failure(), PolicyOutcome::Exhausted);
    assert_eq!(policy.attempt(), 4, "budget exhausted after 4 failures");
    assert!(!policy.cooldown_elapsed());
    policy.reset_for_half_open();
    assert_eq!(policy.attempt(), 0);
    assert!(policy.cooldown_elapsed());
    policy.on_success();
    assert_eq!(policy.attempt(), 0);
}

#[test]
fn split_lines_handles_partial_and_batched_frames() {
    let mut buf = b"{\"id\":1}\n{\"id\":2}".to_vec();
    let lines = split_complete_lines(&mut buf);
    assert_eq!(lines, vec![b"{\"id\":1}".to_vec()]);
    assert_eq!(buf, b"{\"id\":2}".to_vec());
    buf.extend_from_slice(b"}\n");
    let lines = split_complete_lines(&mut buf);
    assert_eq!(lines, vec![b"{\"id\":2}}".to_vec()]);
    assert!(buf.is_empty());
}

#[test]
fn lane_selector_host_and_mxc_are_host_lanes() {
    assert_eq!(
        McpExecutionLane::from_execution_mode("windows-host"),
        McpExecutionLane::Host
    );
    assert_eq!(
        McpExecutionLane::from_execution_mode("windows-mxc"),
        McpExecutionLane::Mxc
    );
    assert!(McpExecutionLane::from_execution_mode("windows-host").is_host());
    assert!(McpExecutionLane::from_execution_mode("windows-mxc").is_host());
}

#[test]
fn host_mcp_env_keeps_os_keys_and_drops_runtime_secrets() {
    let env = mcp_host_env_from([
        ("Path".into(), "C:\\Windows\\System32".into()),
        ("USERPROFILE".into(), "C:\\Users\\test".into()),
        ("XIHE_RUNTIME_INBOUND_TOKEN".into(), "inbound-secret".into()),
        ("XIHE_RUNTIME_SERVICE_TOKEN".into(), "service-secret".into()),
        ("OPENAI_API_KEY".into(), "provider-secret".into()),
    ]);
    assert_eq!(
        env.get("PATH").map(String::as_str),
        Some("C:\\Windows\\System32")
    );
    assert_eq!(
        env.get("USERPROFILE").map(String::as_str),
        Some("C:\\Users\\test")
    );
    assert!(!env.keys().any(|key| key.contains("TOKEN")));
    assert!(!env.keys().any(|key| key.contains("API_KEY")));
}

#[test]
fn lane_selector_docker_is_frozen_and_unknown_is_unsupported() {
    assert_eq!(
        McpExecutionLane::from_execution_mode("docker"),
        McpExecutionLane::DockerFrozen
    );
    for mode in ["", "windows-sandbox", "mxc"] {
        let lane = McpExecutionLane::from_execution_mode(mode);
        assert_eq!(lane, McpExecutionLane::Unsupported, "mode={mode}");
        assert!(!lane.is_host(), "mode={mode} must not fall back to host");
        assert_eq!(lane.code(), "unsupported");
    }
    assert_eq!(
        McpExecutionLane::from_execution_mode("docker").unsupported_reason(),
        Some("UNSUPPORTED: Docker is frozen for stdio MCP; no host fallback".to_string())
    );
}

#[test]
fn match_response_requires_matching_id() {
    let request_id = serde_json::json!(7);
    let response = serde_json::json!({"jsonrpc":"2.0","id":7,"result":{"ok":true}});
    let line = serde_json::to_vec(&response).unwrap();
    assert!(match_response(&line, Some(&request_id)).is_some());
    // 通知（无 id）不计入响应。
    let notification =
        serde_json::json!({"jsonrpc":"2.0","method":"notifications/tools/list_changed"});
    let line = serde_json::to_vec(&notification).unwrap();
    assert!(match_response(&line, Some(&request_id)).is_none());
    // 不匹配的 id 不计入响应。
    let other = serde_json::json!({"jsonrpc":"2.0","id":8,"result":{}});
    let line = serde_json::to_vec(&other).unwrap();
    assert!(match_response(&line, Some(&request_id)).is_none());
}
