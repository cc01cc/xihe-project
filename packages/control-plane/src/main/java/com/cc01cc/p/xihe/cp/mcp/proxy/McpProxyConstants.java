package com.cc01cc.p.xihe.cp.mcp.proxy;

import com.cc01cc.p.xihe.cp.chat.ChatSubmissionService;

import java.util.List;
import java.util.Set;
import com.cc01cc.p.xihe.cp.chat.ApprovalService;

/** task-1264：拆分后各段共享的静态常量（工具名 / 策略键 / 头名 / 依赖原因）。 */
public final class McpProxyConstants {

    public static final String CP_MCP_SERVER_ID = "__cp__";

    public static final String SPAWN_AGENT_TOOL = ChatSubmissionService.SPAWN_TOOL_NAME;

    public static final String ACQUIRE_CREDENTIAL_TOOL = "acquire_credential";

    public static final String SKILL_READ_TOOL = "skill_read";

    public static final String GIT_STATUS_TOOL = "git_status";

    public static final String GIT_DIFF_TOOL = "git_diff";

    public static final String GIT_LOG_TOOL = "git_log";

    public static final Set<String> CP_OWNED_GIT_TOOLS =
            Set.of(GIT_STATUS_TOOL, GIT_DIFF_TOOL, GIT_LOG_TOOL);

    public static final String TEAM_TASK_CREATE_TOOL = "team_task_create";

    public static final String TEAM_TASK_LIST_TOOL = "team_task_list";

    public static final String TEAM_TASK_GET_TOOL = "team_task_get";

    public static final String TEAM_TASK_UPDATE_TOOL = "team_task_update";

    public static final Set<String> CP_OWNED_TEAM_TASK_TOOLS = Set.of(
            TEAM_TASK_CREATE_TOOL, TEAM_TASK_LIST_TOOL, TEAM_TASK_GET_TOOL, TEAM_TASK_UPDATE_TOOL);

    public static final String SCRATCHPAD_APPEND_TOOL = "scratchpad_append";

    public static final String SCRATCHPAD_CREATE_TOOL = "scratchpad_create";

    public static final String SCRATCHPAD_IMPORT_TOOL = "scratchpad_import";

    public static final String SCRATCHPAD_REPLACE_RANGE_TOOL = "scratchpad_replace_range";

    public static final String SCRATCHPAD_CLEAR_TOOL = "scratchpad_clear";

    public static final String SCRATCHPAD_READ_TOOL = "scratchpad_read";

    public static final String SCRATCHPAD_OVERVIEW_TOOL = "scratchpad_overview";

    /** task-2205: one container, many notebooks; every notebook verb names its notebook. */
    public static final Set<String> CP_OWNED_SCRATCHPAD_TOOLS = Set.of(
            SCRATCHPAD_CREATE_TOOL, SCRATCHPAD_APPEND_TOOL,
            SCRATCHPAD_IMPORT_TOOL, SCRATCHPAD_REPLACE_RANGE_TOOL,
            SCRATCHPAD_CLEAR_TOOL, SCRATCHPAD_READ_TOOL, SCRATCHPAD_OVERVIEW_TOOL);

    public static final String TOOLS_LIST_PROBE_BODY =
            "{\"jsonrpc\":\"2.0\",\"method\":\"tools/list\",\"id\":1,\"params\":{}}";

    public static final int GIT_LOG_MIN_LIMIT = 1;

    public static final int GIT_LOG_MAX_LIMIT = 200;

    public static final int GIT_LOG_DEFAULT_LIMIT = 20;

    public static final String STATELESS_PROTOCOL_VERSION = "2026-07-28";

    public static final String JOB_TIMEOUT_TOOL = "start_background_process";

    public static final String REMOTE_SCOPE = "mcp:tools";

    public static final List<String> OUTBOUND_POLICY_HEADERS = List.of(
            "X-Xihe-Tool-Timeout-S", "X-Xihe-Tool-Timeout-Origin", "X-Xihe-Tool-Output-Limit",
            "X-Xihe-Web-Fetch-Allowed-Hosts");

    public static final Set<String> JOB_TOOLS = Set.of(
            "start_background_process", "get_background_process", "cancel_background_process");

    public static final String TERMINAL_START_TOOL = "terminal_start";
    public static final String TERMINAL_CLOSE_TOOL = "terminal_close";
    public static final Set<String> TERMINAL_TOOLS = Set.of(
            TERMINAL_START_TOOL, "terminal_write", "terminal_read", "terminal_resize",
            TERMINAL_CLOSE_TOOL, "terminal_wait");

    public static final Set<String> AGENT_EXECUTION_CONTEXT_HEADERS = Set.of(
            "X-Chat-Run-Id", "X-Tool-Call-Id", "X-Mcp-Invocation-Id");

    public static final long APPROVAL_REQUEST_TTL_SECONDS = ApprovalService.DEFAULT_GATE_TTL_SECONDS;

    public static final int APPROVAL_REJECTED_JSONRPC_CODE = -32004;

    public static final String APPROVAL_REJECTED_CODE = "APPROVAL_REJECTED";

    private McpProxyConstants() {
    }
}
