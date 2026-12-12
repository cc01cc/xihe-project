use super::*;

/// Shared runtime state for Axum handlers — holds the routing registry
/// and the Docker-backed WorkspaceManager. One handler-owned state owns both:
/// every create/delete updates both, fail-closed on Docker errors.
#[derive(Clone)]
pub struct AppState {
    pub registry: Arc<WorkspaceRegistry>,
    pub manager: Arc<Mutex<WorkspaceManager>>,
    pub device_id: String,
    /// Process-boot identity, regenerated on every Runtime start
    /// (unlike the persisted `device_id`). Exposed on the probes so CP can tell
    /// a restarted Runtime from a long-lived one.
    pub boot_id: String,
    /// Windows process job engine (Job Object ownership, bounded
    /// output, timeout/cancel/cleanup) for non-Docker execution modes.
    pub job_engine: Arc<xihe_runtime::job_engine::JobEngine>,
    pub workspace_ensurer: Arc<WorkspaceEnsurer>,
    pub router: Arc<WorkspaceExecutionRouter>,
    /// stdio MCP sessions (`exec attach`); MCP traffic does not use an
    /// in-container HTTP bridge.
    pub mcp_sessions: Arc<McpSessionManager>,
    /// Independent PTY tool face (`terminal_*`).
    pub terminals: Arc<xihe_runtime::terminal::TerminalManager>,
    /// Execution seam (`SandboxBackend`) used by the
    /// destroy path; the ensure path still resolves the CP spec first.
    pub sandbox_backend: Arc<dyn SandboxBackend>,
    /// Single authoritative lifecycle write path + shared workspace operation lock.
    pub lifecycle: Arc<xihe_runtime::lifecycle::Lifecycle>,
    /// Run checkpoint slices (shadow git engine, capture/restore locks).
    pub checkpoints: Arc<CheckpointService>,
    /// Readiness describes the Runtime process, not any particular Workspace.
    pub ready: Arc<AtomicBool>,
    pub imports: Arc<ImportManager>,
    pub(crate) workspace_event_watchers: WorkspaceEventWatchers,
    /// Local verdicts for revoked run Leases (persisted across restarts).
    pub lease_revocations: Arc<xihe_runtime::run_lease::RevocationStore>,
}

impl AppState {
    pub async fn ensure_workspace(
        &self,
        workspace_id: &str,
    ) -> xihe_runtime::error::Result<xihe_runtime::gateway::XiheRuntimeInstance> {
        let operation_guard = self.lifecycle.operation_lock().lock(workspace_id).await;
        self.ensure_workspace_with_guard(operation_guard).await
    }

    pub(crate) async fn ensure_workspace_with_guard(
        &self,
        operation_guard: xihe_runtime::lifecycle::WorkspaceOperationGuard,
    ) -> xihe_runtime::error::Result<xihe_runtime::gateway::XiheRuntimeInstance> {
        let workspace_id = operation_guard.workspace_id();
        let instance = self
            .workspace_ensurer
            .ensure_workspace_materialized_with_guard(&operation_guard)
            .await?;
        let declared_roots = self
            .workspace_ensurer
            .declared_roots(workspace_id)
            .await
            .unwrap_or_default();
        let declared_paths = declared_roots.paths();
        for (root_id, host_path) in &declared_paths {
            if root_id.ends_with(":git") {
                continue;
            }
            if let Err(error) = self
                .workspace_event_watchers
                .ensure(workspace_id, root_id, host_path, declared_paths.clone())
                .await
            {
                tracing::warn!(
                    "workspace filesystem watcher unavailable workspaceId={} rootId={} error={}",
                    workspace_id,
                    root_id,
                    error
                );
            }
        }
        Ok(instance)
    }

    /// Identity-only check for remote MCP calls (no container).
    pub async fn ensure_workspace_identity(
        &self,
        workspace_id: &str,
    ) -> xihe_runtime::error::Result<()> {
        self.workspace_ensurer
            .ensure_workspace_identity(workspace_id)
            .await
    }

    /// Point the checkpoint engine at the validated
    /// ExecutionSpec/materialized path for this workspace before any checkpoint
    /// operation. An unmaterialized workspace has no checkpoint root set.
    ///
    /// Refreshes the workspace's declared roots into the same engine.
    /// A spec fetch failure clears the set instead of preserving an implicit
    /// first-root route; later checkpoint requests fail closed until it refreshes.
    pub async fn refresh_checkpoint_work_tree(&self, workspace_id: &str) {
        match self.registry.get(workspace_id).await {
            Some(instance) => {
                self.checkpoints
                    .set_work_tree(workspace_id, PathBuf::from(&instance.workspace_path));
                match self.workspace_ensurer.declared_roots(workspace_id).await {
                    Ok(roots) => self
                        .checkpoints
                        .set_declared_roots(workspace_id, roots.paths()),
                    Err(error) => {
                        tracing::warn!(
                            workspace_id,
                            error = %error,
                            "declared roots unavailable; checkpoint root routing cleared"
                        );
                        self.checkpoints.clear_declared_roots(workspace_id);
                    }
                }
            }
            None => {
                self.checkpoints.clear_work_tree(workspace_id);
                self.checkpoints.clear_declared_roots(workspace_id);
            }
        }
    }
}

pub(crate) static HTTP_CLIENT: OnceLock<reqwest::Client> = OnceLock::new();

pub(crate) static REMOTE_REQUEST_STATES: OnceLock<RequestStateStore> = OnceLock::new();

pub(crate) fn http_client() -> &'static reqwest::Client {
    HTTP_CLIENT.get_or_init(|| {
        reqwest::Client::builder()
            .timeout(std::time::Duration::from_secs(30))
            .build()
            .expect("failed to create HTTP client")
    })
}

/// Header the Agent sends on every tool call (`mcp_client.py`: `X-Session-Id`).
pub const SESSION_HEADER: &str = "x-session-id";

pub(crate) static MCP_SERVICE: OnceLock<StreamableHttpService<XiheRuntime, LocalSessionManager>> =
    OnceLock::new();
