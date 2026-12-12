use super::*;

// The name constants and the census below are consumed by the tool-router regression
// tests and the evidence record, not by a runtime code path.
#[allow(dead_code)]
pub const TOOL_NAVIGATE: &str = "browser_navigate";

#[allow(dead_code)]
pub const TOOL_SNAPSHOT: &str = "browser_snapshot";

#[allow(dead_code)]
pub const TOOL_CLICK: &str = "browser_click";

#[allow(dead_code)]
pub const TOOL_SCREENSHOT: &str = "browser_take_screenshot";

/// The complete browser surface. Anything outside this list must never be exposed.
#[allow(dead_code)]
pub const BROWSER_TOOL_NAMES: [&str; 4] =
    [TOOL_NAVIGATE, TOOL_SNAPSHOT, TOOL_CLICK, TOOL_SCREENSHOT];

pub const ERROR_NOT_INSTALLED: &str = "BROWSER_NOT_INSTALLED";

pub const ERROR_ORIGIN_BLOCKED: &str = "BROWSER_ORIGIN_BLOCKED";

pub const ERROR_NAV_FAILED: &str = "BROWSER_NAV_FAILED";

pub const ERROR_TARGET_NOT_FOUND: &str = "BROWSER_TARGET_NOT_FOUND";

pub const ERROR_LAUNCH_FAILED: &str = "BROWSER_LAUNCH_FAILED";

pub const ERROR_NOT_READY: &str = "BROWSER_NOT_READY";

pub const ERROR_TIMEOUT: &str = "BROWSER_TIMEOUT";

pub const ERROR_SCREENSHOT_FAILED: &str = "BROWSER_SCREENSHOT_FAILED";

/// Env knobs (registered in evidence README; kept local to the MVP surface).
pub const ENV_EXECUTABLE: &str = "XIHE_BROWSER_EXECUTABLE";

pub const ENV_ALLOWED_ORIGINS: &str = "XIHE_BROWSER_ALLOWED_ORIGINS";

pub(crate) const ALLOWLIST_RELATIVE_PATH: &str = "browser-tools/allowed-origins.json";

pub(crate) const SNAPSHOT_MAX_CHARS: usize = 8_000;

pub(crate) const NAV_TIMEOUT: Duration = Duration::from_secs(20);

pub(crate) const OP_TIMEOUT: Duration = Duration::from_secs(10);

pub(crate) const LAUNCH_TIMEOUT: Duration = Duration::from_secs(20);

#[allow(dead_code)]
pub fn is_browser_tool(name: &str) -> bool {
    BROWSER_TOOL_NAMES.contains(&name)
}

/// Stable error rendering: `CODE: message`. The code is the first token, so callers
/// (UI, audit, tests) can match on it without parsing prose.
#[derive(Debug)]
pub struct BrowserError {
    pub code: &'static str,
    pub message: String,
}

impl BrowserError {
    pub(crate) fn new(code: &'static str, message: impl Into<String>) -> Self {
        Self {
            code,
            message: message.into(),
        }
    }

    pub fn render(&self) -> String {
        format!("{}: {}", self.code, self.message)
    }
}

pub(crate) type BrowserResult<T> = Result<T, BrowserError>;
