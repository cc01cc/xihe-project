//! `tool_router` 回归用例（自 `main.rs` 的 `mod tool_router_regression_tests` 原样搬移）。
use super::*;
use crate::resolve_runtime_log_filter_with;

/// PLAN-0308 T1.2：自定义 `call_tool` 不得影响宏生成的其余方法
/// （宏按方法名逐个判断，见 rmcp-macros tool_handler.rs:44/64/88/98）。
#[test]
fn tool_router_lists_builtin_tools() {
    let tools = XiheRuntime::tool_router().list_all();
    assert!(
        tools.iter().any(|tool| tool.name == "read_file"),
        "read_file missing from tool surface"
    );
    assert!(
        tools.len() >= 20,
        "expected the built-in tool surface, got {}",
        tools.len()
    );
    assert!(
        tools.iter().any(|tool| tool.name == "apply_patch"),
        "apply_patch missing from public tool surface"
    );
}

/// D-1985: the PTY face is independent from `execute_command` and must be
/// visible even when the backend is unavailable; the call itself fails closed.
#[test]
fn tool_router_lists_the_six_terminal_tools() {
    let tools = XiheRuntime::tool_router().list_all();
    let names: Vec<String> = tools.iter().map(|tool| tool.name.to_string()).collect();
    for expected in [
        "terminal_start",
        "terminal_write",
        "terminal_read",
        "terminal_resize",
        "terminal_close",
        "terminal_wait",
    ] {
        assert!(
            names.iter().any(|name| name == expected),
            "{expected} missing from the tool surface"
        );
    }
    assert!(
        !names.iter().any(|name| name == "execute_command_terminal"),
        "the terminal face must not be folded into execute_command"
    );
}

/// task-993: the browser slice is exactly the four native tools; the unsafe ones stay absent.
#[test]
fn tool_router_exposes_exactly_the_four_browser_tools() {
    let tools = XiheRuntime::tool_router().list_all();
    let names: Vec<String> = tools.iter().map(|tool| tool.name.to_string()).collect();
    for expected in browser_tools::BROWSER_TOOL_NAMES {
        assert!(
            names.iter().any(|name| name == expected),
            "{expected} missing from the tool surface"
        );
    }
    for forbidden in [
        "browser_evaluate",
        "browser_run_code_unsafe",
        "browser_cookie_set",
        "browser_tabs",
        "browser_route",
        "browser_upload",
    ] {
        assert!(
            !names.iter().any(|name| name == forbidden),
            "{forbidden} must never be registered"
        );
    }
}

#[test]
fn apply_patch_tool_exposes_structured_patch_schema() {
    let tools = XiheRuntime::tool_router().list_all();
    let tool = tools
        .iter()
        .find(|tool| tool.name.as_ref() == "apply_patch")
        .expect("apply_patch present");
    let json = serde_json::to_value(tool).expect("tool serializes");
    let props = json
        .get("inputSchema")
        .and_then(|schema| schema.get("properties"))
        .and_then(|properties| properties.as_object())
        .expect("apply_patch input schema missing");
    assert!(
        props.contains_key("patches"),
        "patches must be structured input"
    );
    let schema = json.to_string();
    assert!(
        schema.contains("\"expectedHash\""),
        "expectedHash must be in the wire schema"
    );
    assert!(
        schema.contains("\"hunks\""),
        "hunks must be in the wire schema"
    );
    assert!(
        !props.contains_key("snapshotId"),
        "snapshotId must not remain in the apply_patch wire schema"
    );
}

#[test]
fn file_mutation_tools_advertise_expected_sha256() {
    let tools = XiheRuntime::tool_router().list_all();
    for name in ["write_file", "edit_file"] {
        let tool = tools
            .iter()
            .find(|tool| tool.name.as_ref() == name)
            .unwrap_or_else(|| panic!("{name} present"));
        let json = serde_json::to_value(tool).expect("tool serializes");
        let props = json
            .get("inputSchema")
            .and_then(|schema| schema.get("properties"))
            .and_then(|properties| properties.as_object())
            .unwrap_or_else(|| panic!("{name} input schema missing"));
        assert!(
            props.contains_key("expectedSha256"),
            "{name} must advertise the optional expectedSha256 guard: {props:?}"
        );
    }
}

#[test]
fn file_conflict_tool_result_is_structured_and_coded() {
    let error = rmcp::ErrorData::internal_error(
        "FILE_CONFLICT: File conflict: guarded.txt does not match expected SHA-256",
        None,
    );
    let result = file_conflict_tool_result(&error).expect("conflict result");
    assert_eq!(result.is_error, Some(true));
    let structured = result.structured_content.expect("structured content");
    assert_eq!(
        structured.get("status").and_then(|value| value.as_u64()),
        Some(409)
    );
    assert_eq!(
        structured.get("code").and_then(|value| value.as_str()),
        Some("FILE_CONFLICT")
    );
    assert!(file_conflict_tool_result(&rmcp::ErrorData::internal_error("other", None)).is_none());
}

/// PLAN-0317 T1.2（V2）：后台任务工具的参数与描述统一为 `jobId`；
/// 旧的 `path` 参数写法不得残留。
#[test]
fn background_job_tools_use_job_id() {
    let tools = XiheRuntime::tool_router().list_all();
    for name in ["get_background_process", "cancel_background_process"] {
        let tool = tools
            .iter()
            .find(|t| t.name.as_ref() == name)
            .unwrap_or_else(|| panic!("{name} missing from tool surface"));
        let json = serde_json::to_value(tool).expect("tool serializes");
        let props = json
            .get("inputSchema")
            .and_then(|schema| schema.get("properties"))
            .and_then(|properties| properties.as_object())
            .unwrap_or_else(|| panic!("{name} input schema missing"));
        assert!(
            props.contains_key("jobId"),
            "{name} must take jobId: {props:?}"
        );
        assert!(
            !props.contains_key("path"),
            "{name} must not expose path: {props:?}"
        );
    }
    let start = tools
        .iter()
        .find(|t| t.name.as_ref() == "start_background_process")
        .expect("start_background_process present");
    let description = start.description.as_deref().unwrap_or_default();
    assert!(
        description.contains("jobId"),
        "start description must mention jobId: {description}"
    );
    assert!(
        !description.contains("PID"),
        "start description must not mention PID: {description}"
    );
}

/// task-241：`start_background_process` 曾声明 `truncate_limit` 却把参数丢弃。后台路径
/// 不返回输出（只回 jobId），输出由 `read_command_output` 分页读、截断由 1 MiB 保留预算
/// 决定。因此该参数必须从 wire schema 消失：契约与实现一致，且调用方看得到即代表生效。
#[test]
fn start_background_process_schema_drops_the_inert_truncate_limit() {
    let tools = XiheRuntime::tool_router().list_all();
    let start = tools
        .iter()
        .find(|t| t.name.as_ref() == "start_background_process")
        .expect("start_background_process present");
    let json = serde_json::to_value(start).expect("tool serializes");
    let props = json
        .get("inputSchema")
        .and_then(|schema| schema.get("properties"))
        .and_then(|properties| properties.as_object())
        .expect("start_background_process input schema missing");
    assert!(
        !props.contains_key("truncate_limit"),
        "truncate_limit is inert on the background path and must not be advertised: {props:?}"
    );
    for kept in ["command", "args", "timeout"] {
        assert!(
            props.contains_key(kept),
            "{kept} must stay in the background schema: {props:?}"
        );
    }
    let description = start.description.as_deref().unwrap_or_default();
    assert!(
        description.contains("read_command_output") && description.contains("1 MiB"),
        "the description must point at read_command_output and the retention cap: {description}"
    );
}

/// 同一次收窄不得误伤前台：`execute_command` 的 `truncate_limit` 是**生效**的 wire 预览
/// 长度，必须继续出现在 schema 里。
#[test]
fn execute_command_schema_keeps_truncate_limit() {
    let tools = XiheRuntime::tool_router().list_all();
    let tool = tools
        .iter()
        .find(|t| t.name.as_ref() == "execute_command")
        .expect("execute_command present");
    let json = serde_json::to_value(tool).expect("tool serializes");
    let props = json
        .get("inputSchema")
        .and_then(|schema| schema.get("properties"))
        .and_then(|properties| properties.as_object())
        .expect("execute_command input schema missing");
    assert!(
        props.contains_key("truncate_limit"),
        "execute_command honors truncate_limit and must keep advertising it: {props:?}"
    );
}

/// 旧 schema 声明过 `truncate_limit`，老调用方可能还在传：未知字段必须被忽略而不是报错，
/// 否则这次收窄就成了破坏性变更。
#[test]
fn background_request_tolerates_historical_truncate_limit_argument() {
    let parsed: StartBackgroundProcessRequest = serde_json::from_value(serde_json::json!({
        "command": "sleep 1",
        "args": ["a"],
        "timeout": 5,
        "truncate_limit": 4096,
    }))
    .expect("a historical caller passing truncate_limit must still deserialize");
    assert_eq!(parsed.command, "sleep 1");
    assert_eq!(parsed.args, vec!["a".to_string()]);
    assert_eq!(parsed.timeout, Some(5));
}

/// 反向（卡面要求的「不传」那一半）：收窄之后**唯一**合法形态是只传 `command`——`args`
/// 缺省为空 vec、`timeout` 缺省为 `None`。与上一条合起来覆盖「传 / 不传」两种行为。
#[test]
fn background_request_accepts_the_minimal_wire_form() {
    let parsed: StartBackgroundProcessRequest =
        serde_json::from_value(serde_json::json!({ "command": "sleep 1" }))
            .expect("the minimal wire form must deserialize");
    assert_eq!(parsed.command, "sleep 1");
    assert!(
        parsed.args.is_empty(),
        "omitted args default to an empty vec: {:?}",
        parsed.args
    );
    assert_eq!(parsed.timeout, None);
}

/// PLAN-0308 M1（V10）：超时署名日志的 `timeout` target 必须在默认过滤器内可见，
/// 否则三跳时间线缺 Runtime 一层（预存缺陷：过滤器只放行 xihe_runtime/rmcp 前缀）。
#[test]
fn timeout_log_target_is_always_enabled() {
    let default_filter = resolve_runtime_log_filter_with(None, None, None);
    assert!(
        default_filter.to_string().contains("timeout=info"),
        "default filter must enable the timeout target: {default_filter}"
    );

    let custom = resolve_runtime_log_filter_with(Some("xihe_runtime=debug"), None, None);
    assert!(
        custom.to_string().contains("timeout=info"),
        "custom filter must keep the timeout target: {custom}"
    );

    let explicit =
        resolve_runtime_log_filter_with(Some("xihe_runtime=debug,timeout=warn"), None, None);
    assert_eq!(explicit.to_string().matches("timeout=").count(), 1);
}

#[test]
fn terminal_run_identity_requires_the_trusted_header() {
    let correlation = tool_timeout::Correlation::default();
    let error = terminal_run_id_with(&correlation, Some("body-run"))
        .expect_err("body runId must never be accepted without x-chat-run-id");
    assert!(error.starts_with("TERMINAL_RUN_ID_REQUIRED"), "{error}");
}

#[test]
fn terminal_run_identity_rejects_a_body_header_conflict() {
    let correlation = tool_timeout::Correlation {
        run_id: Some("trusted-run".to_string()),
        invocation_id: Some("inv-1".to_string()),
        ..tool_timeout::Correlation::default()
    };
    let error = terminal_run_id_with(&correlation, Some("forged-run"))
        .expect_err("body runId must not override the trusted header");
    assert!(error.starts_with("TERMINAL_RUN_ID_MISMATCH"), "{error}");
}

#[test]
fn terminal_run_identity_uses_the_header_without_echoing_an_empty_body() {
    let correlation = tool_timeout::Correlation {
        run_id: Some("trusted-run".to_string()),
        ..tool_timeout::Correlation::default()
    };
    assert_eq!(
        terminal_run_id_with(&correlation, Some(" ")).expect("trusted header"),
        "trusted-run"
    );
    assert_eq!(
        trusted_terminal_run_id_with(&correlation).expect("trusted header"),
        "trusted-run"
    );
}

fn trusted_terminal_run_id_with(correlation: &tool_timeout::Correlation) -> Result<String, String> {
    terminal_run_id_with(correlation, None)
}
