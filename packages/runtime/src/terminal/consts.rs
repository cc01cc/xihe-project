pub const DEFAULT_TERMINAL_ROWS: u16 = 24;

pub const DEFAULT_TERMINAL_COLS: u16 = 80;

/// The workspace default is 8 concurrent IsolationSession sandboxes.
/// Each terminal owns one sandbox; the limit is shared by all runs in a
/// workspace because MXC provisions OS accounts per sandbox.
pub const MAX_TERMINALS_PER_WORKSPACE: usize = 8;

pub const TERMINAL_OUTPUT_LIMIT_BYTES: usize = 64 * 1024;

pub const DEFAULT_TERMINAL_READ_WAIT_MS: u64 = 500;

pub const TERMINAL_READ_MAX_WAIT_MS: u64 = 30_000;

pub const TERMINAL_POLICY_FILENAME: &str = "terminal-policy.json";

pub const TERMINAL_WRITE_LIMIT_BYTES: usize = 64 * 1024;

pub const TERMINAL_WORKSPACE_LIMIT_ENV: &str = "XIHE_TERMINAL_WORKSPACE_LIMIT";

/// The workspace cap is a deployment knob, defaulting to 8. It is
/// reported by the capability surface so a caller can see the effective limit.
pub fn workspace_limit() -> usize {
    std::env::var(TERMINAL_WORKSPACE_LIMIT_ENV)
        .ok()
        .and_then(|value| value.parse::<usize>().ok())
        .filter(|value| *value > 0)
        .unwrap_or(MAX_TERMINALS_PER_WORKSPACE)
}
