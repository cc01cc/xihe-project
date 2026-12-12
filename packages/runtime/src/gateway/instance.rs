use super::*;

/// Minimal routing and lifecycle handle for a workspace runtime.
///
/// This does NOT duplicate `XiheRuntime` (the MCP tool handler).
/// It holds only the configuration and lifecycle metadata needed
/// by the gateway layer — the actual `XiheRuntime` is constructed
/// on demand from these fields when a request is routed.
#[derive(Debug, Clone)]
pub struct XiheRuntimeInstance {
    pub ws_id: String,
    pub workspace_path: String,
    pub profile: SecurityProfile,
    pub generation: u64,
    pub spec_hash: String,
    pub execution_mode: String,
    pub file_service_pid: Option<u32>,
    pub last_active: SystemTime,
    pub state: InstanceState,
}

impl XiheRuntimeInstance {
    pub fn new(ws_id: &str, workspace_path: &str, profile: SecurityProfile) -> Self {
        Self::new_with_spec(ws_id, workspace_path, profile, 0, "")
    }

    pub fn new_with_spec(
        ws_id: &str,
        workspace_path: &str,
        profile: SecurityProfile,
        generation: u64,
        spec_hash: &str,
    ) -> Self {
        Self::new_with_spec_and_mode(
            ws_id,
            workspace_path,
            profile,
            generation,
            spec_hash,
            "docker",
        )
    }

    pub fn new_with_spec_and_mode(
        ws_id: &str,
        workspace_path: &str,
        profile: SecurityProfile,
        generation: u64,
        spec_hash: &str,
        execution_mode: &str,
    ) -> Self {
        Self {
            ws_id: ws_id.to_string(),
            workspace_path: workspace_path.to_string(),
            profile,
            generation,
            spec_hash: spec_hash.to_string(),
            execution_mode: execution_mode.to_string(),
            file_service_pid: None,
            last_active: SystemTime::now(),
            state: InstanceState::Active,
        }
    }

    pub fn update_last_active(&mut self) {
        self.last_active = SystemTime::now();
    }

    pub fn is_idle(&self, threshold: Duration) -> bool {
        self.last_active
            .elapsed()
            .map(|elapsed| elapsed >= threshold)
            .unwrap_or(false)
    }
}
