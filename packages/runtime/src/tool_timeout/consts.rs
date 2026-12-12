/// 离线 / 直连 / 单测（无下发值且无 ENV）时的兜底等待。
pub const DEFAULT_WAIT_SECS: u64 = 30;

/// 出站头：CP 下发的最终等待值（只由 CP 设置）。
pub const HEADER_TIMEOUT: &str = "x-xihe-tool-timeout-s";

/// 出站头：值的性质（`per-call` | `config`）。
pub const HEADER_ORIGIN: &str = "x-xihe-tool-timeout-origin";

/// 本模块 ENV 覆盖键（部署者本地上限）。
pub const ENV_KEY: &str = "XIHE_EXEC_COLLECT_TIMEOUT_S";

/// 关联键：CP 透传的 toolCallId / runId / requestId（同一工具调用跨三层可检索）。
pub const HEADER_TOOL_CALL_ID: &str = "x-tool-call-id";

/// CP 在 gate 分配的 `mcp_invocations.id`，供迟到终止回报定位。
pub const HEADER_INVOCATION_ID: &str = "x-mcp-invocation-id";

/// Job 场景可选关联键（当前仅透传解析，尚无生产方）。
pub const HEADER_JOB_ID: &str = "x-job-id";

pub const HEADER_RUN_ID: &str = "x-chat-run-id";

pub const HEADER_REQUEST_ID: &str = "x-request-id";

/// 出站头：CP 下发的单次工具返回字节上限（授权值；只由 CP 设置）。
pub const HEADER_OUTPUT_LIMIT: &str = "x-xihe-tool-output-limit";
