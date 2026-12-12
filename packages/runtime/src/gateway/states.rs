use super::*;

/// Lifecycle state of a per-workspace runtime instance.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum InstanceState {
    Active,
    Paused,
    Stopped,
    Suspended,
    Released,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum MaterializationState {
    Materializing,
    Ready,
    Failed,
    Released,
    /// Explicit destroy in flight; late ensure gets
    /// 409 `WORKSPACE_DESTROYING` while this marker is live.
    Destroying,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct WorkspaceStatus {
    #[serde(rename = "workspaceId")]
    pub workspace_id: String,
    pub state: MaterializationState,
    pub generation: Option<u64>,
    #[serde(rename = "specHash")]
    pub spec_hash: Option<String>,
    #[serde(rename = "lastError")]
    pub last_error: Option<String>,
    /// Why the workspace was released — `USER_RELEASED`
    /// / `AUTO_EVICT` / `DESTROYED`. Distinguishes a user release from an idle
    /// reaper evict (all three write `MaterializationState::Released`).
    #[serde(rename = "reason", skip_serializing_if = "Option::is_none")]
    pub release_reason: Option<String>,
}

impl InstanceState {
    pub fn is_running(&self) -> bool {
        matches!(self, Self::Active)
    }
}
