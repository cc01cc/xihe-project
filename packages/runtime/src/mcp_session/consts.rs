use super::*;

/// 双向帧上限（见 `spec/session/mcp-session.md`）。
pub const MAX_FRAME_BYTES: usize = 1024 * 1024;

/// 配置轮询周期（30s）。
pub const CONFIG_POLL_INTERVAL: Duration = Duration::from_secs(30);

/// 会话层读超时兜底；调用方（CP/Agent）工具等待值优先。
pub const DEFAULT_REQUEST_TIMEOUT: Duration = Duration::from_secs(600);

/// 同一故障周期最多重启次数。
pub const RESTART_BUDGET: u32 = 3;

/// 退避阶梯。
pub const BACKOFF_SECS: [u64; 3] = [1, 5, 15];

/// 预算耗尽后的冷却窗口。
pub const FAILURE_COOLDOWN: Duration = Duration::from_secs(300);
