use super::*;

#[derive(Debug, Serialize, Deserialize, schemars::JsonSchema)]
#[serde(rename_all = "camelCase")]
pub struct NavigateOutcome {
    pub url: String,
    pub title: String,
    pub note: String,
}

#[derive(Debug, Serialize, Deserialize, schemars::JsonSchema)]
#[serde(rename_all = "camelCase")]
pub struct SnapshotOutcome {
    pub url: String,
    pub title: String,
    pub text: String,
    pub truncated: bool,
    pub refs: usize,
}

#[derive(Debug, Serialize, Deserialize, schemars::JsonSchema)]
#[serde(rename_all = "camelCase")]
pub struct ClickOutcome {
    pub target: String,
    pub url: String,
    pub title: String,
}

#[derive(Debug, Serialize, Deserialize, schemars::JsonSchema)]
#[serde(rename_all = "camelCase")]
pub struct ScreenshotOutcome {
    pub artifact_path: String,
    pub relative_path: String,
    pub bytes: usize,
    /// Small JPEG data URL preview (bounded), never the raw PNG.
    pub preview_data_url: String,
}

pub(crate) struct Session {
    #[allow(dead_code)] // kept alive so chromiumoxide's Drop terminates the child process
    pub(crate) browser: Browser,
    pub(crate) page: chromiumoxide::page::Page,
    pub(crate) handler: tokio::task::JoinHandle<()>,
    pub(crate) refs: HashMap<String, String>,
    pub(crate) last_url: String,
}

impl Drop for Session {
    fn drop(&mut self) {
        self.handler.abort();
    }
}

/// The page belongs to the **Xihe session**, never to the MCP protocol
/// session. CP→Runtime is deliberately stateless and opens a fresh
/// MCP session per tool call, so a page owned by the per-MCP-session `XiheRuntime`
/// died between `navigate` and `snapshot` (`BROWSER_NOT_READY`). The registry keys
/// the page by `(workspaceId, X-Session-Id)` and hands out clones that share one
/// page slot.
#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub struct BrowserSessionKey {
    pub workspace_id: String,
    pub session_id: String,
}

impl BrowserSessionKey {
    pub fn new(workspace_id: impl Into<String>, session_id: impl Into<String>) -> Self {
        Self {
            workspace_id: workspace_id.into(),
            session_id: session_id.into(),
        }
    }
}

/// Env knob: upper bound on live pages (LRU eviction once exceeded). Default 16.
pub const ENV_MAX_SESSIONS: &str = "XIHE_BROWSER_MAX_SESSIONS";

/// Env knob: idle TTL in seconds for a page. Default 900 (15 min).
pub const ENV_SESSION_IDLE_SECS: &str = "XIHE_BROWSER_SESSION_IDLE_SECS";

pub(crate) const DEFAULT_MAX_SESSIONS: usize = 16;

pub(crate) const DEFAULT_SESSION_IDLE: Duration = Duration::from_secs(900);

pub(crate) struct RegistryEntry {
    pub(crate) tools: BrowserTools,
    pub(crate) last_used: Instant,
}

/// Process-level page registry. One entry per `(workspace, session)`, with a
/// bounded lifecycle: entries idle longer than the TTL, or beyond the capacity, are evicted
/// (dropping the last handle closes the chromium child via `Session::drop`).
pub struct BrowserSessionRegistry {
    pub(crate) entries: std::sync::Mutex<HashMap<BrowserSessionKey, RegistryEntry>>,
    pub(crate) max_entries: usize,
    pub(crate) idle_ttl: Duration,
}

impl Default for BrowserSessionRegistry {
    fn default() -> Self {
        Self::new()
    }
}

impl BrowserSessionRegistry {
    pub fn new() -> Self {
        let max_entries = std::env::var(ENV_MAX_SESSIONS)
            .ok()
            .and_then(|raw| raw.trim().parse::<usize>().ok())
            .filter(|value| *value > 0)
            .unwrap_or(DEFAULT_MAX_SESSIONS);
        let idle_ttl = std::env::var(ENV_SESSION_IDLE_SECS)
            .ok()
            .and_then(|raw| raw.trim().parse::<u64>().ok())
            .filter(|value| *value > 0)
            .map(Duration::from_secs)
            .unwrap_or(DEFAULT_SESSION_IDLE);
        Self::with_limits(max_entries, idle_ttl)
    }

    /// Explicit limits (tests and acceptance runs).
    pub fn with_limits(max_entries: usize, idle_ttl: Duration) -> Self {
        Self {
            entries: std::sync::Mutex::new(HashMap::new()),
            max_entries: max_entries.max(1),
            idle_ttl,
        }
    }

    /// Returns the handle for `key`, building it on first use. The returned value shares
    /// the page slot with every other handle for the same key, so navigate/snapshot/click/
    /// screenshot compose even when they arrive through different MCP protocol sessions.
    ///
    /// Lifecycle runs here (the only entry point): expired entries are swept, and if the
    /// registry is still at capacity the least-recently-used entry is evicted to make room.
    pub fn tools_for<F>(&self, key: BrowserSessionKey, build: F) -> BrowserTools
    where
        F: FnOnce() -> BrowserTools,
    {
        let now = Instant::now();
        let mut guard = self
            .entries
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        guard.retain(|_, entry| now.duration_since(entry.last_used) < self.idle_ttl);
        if let Some(entry) = guard.get_mut(&key) {
            entry.last_used = now;
            return entry.tools.clone();
        }
        if guard.len() >= self.max_entries
            && let Some(oldest) = guard
                .iter()
                .min_by_key(|(_, entry)| entry.last_used)
                .map(|(key, _)| key.clone())
        {
            guard.remove(&oldest);
        }
        let tools = build();
        guard.insert(
            key,
            RegistryEntry {
                tools: tools.clone(),
                last_used: now,
            },
        );
        tools
    }

    #[allow(dead_code)] // registry bookkeeping read in tests and the evidence run
    pub fn len(&self) -> usize {
        self.entries
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .len()
    }

    /// Force-remove one key (used by teardown/tests; dropping the last handle closes the page).
    #[allow(dead_code)]
    pub fn remove(&self, key: &BrowserSessionKey) -> bool {
        self.entries
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .remove(key)
            .is_some()
    }
}

/// The single process-wide registry. Keyed by workspace + session, so a Runtime
/// restart is the only thing that drops pages (documented residual in the evidence).
pub fn browser_sessions() -> &'static BrowserSessionRegistry {
    static REGISTRY: std::sync::OnceLock<BrowserSessionRegistry> = std::sync::OnceLock::new();
    REGISTRY.get_or_init(BrowserSessionRegistry::new)
}
