use super::*;

impl WorkspaceEnsurer {
    pub fn new(
        lifecycle: Arc<Lifecycle>,
        manager: Arc<Mutex<WorkspaceManager>>,
        client: ExecutionSpecClient,
        host_root: Option<PathBuf>,
    ) -> Self {
        let registry = lifecycle.registry().clone();
        // Total materialization bound (queue wait excluded).
        let default_timeout = Duration::from_secs(600);
        let (materialize_timeout, materialize_timeout_source) = match std::env::var(
            "XIHE_WORKSPACE_MATERIALIZE_TIMEOUT_SECS",
        ) {
            Ok(raw) => match raw.trim().parse::<u64>() {
                Ok(secs) if secs > 0 => (Duration::from_secs(secs), "env"),
                _ => {
                    warn!(
                        value = %raw,
                        "XIHE_WORKSPACE_MATERIALIZE_TIMEOUT_SECS is invalid; falling back to default"
                    );
                    (default_timeout, "default")
                }
            },
            Err(_) => (default_timeout, "default"),
        };
        Self {
            registry,
            lifecycle,
            manager,
            client,
            host_root: host_root.map(|root| storage::absolutize_path(&root)),
            default_image: std::env::var("XIHE_WORKSPACE_IMAGE")
                .unwrap_or_else(|_| DEFAULT_IMAGE.to_string()),
            materialize_timeout,
            materialize_timeout_source,
        }
    }

    /// Test/embedding hook: override the materialization timeout (source=injected).
    #[cfg(test)]
    pub fn with_materialize_timeout(mut self, timeout: Duration) -> Self {
        self.materialize_timeout = timeout;
        self.materialize_timeout_source = "injected";
        self
    }

    /// 当前缓存实例是否为暂停态（用于 unpause 激活前判定，
    /// 恢复后折算 job 暂停时长）。纯内存查询，不触发任何 Docker 调用。
    pub async fn workspace_is_paused(&self, workspace_id: &str) -> bool {
        self.registry
            .get(workspace_id)
            .await
            .is_some_and(|instance| instance.state == InstanceState::Paused)
    }

    /// The declared roots from the targeted ExecutionSpec. Missing roots fail
    /// closed; there is no hostPath-derived primary-root synthesis.
    pub async fn declared_roots(&self, workspace_id: &str) -> Result<ResolvedRoots> {
        let spec = self.client.fetch_for_workspace(workspace_id).await?;
        let declared = declared_root_list(&spec)?;
        match crate::run_scope::current_root_grants() {
            Some(grants) => crate::run_scope::apply(&grants, declared).map_err(|detail| {
                RuntimeError::InvalidExecutionSpec {
                    workspace_id: workspace_id.to_string(),
                    detail,
                }
            }),
            None => Ok(declared),
        }
    }

    pub fn from_env(lifecycle: Arc<Lifecycle>, manager: Arc<Mutex<WorkspaceManager>>) -> Self {
        let host_root = read_host_root();
        Self::new(
            lifecycle,
            manager,
            ExecutionSpecClient::from_env(),
            host_root,
        )
    }

    /// Test/embedding entry point: explicit spec client (no env reads).
    pub fn from_env_with_client(
        lifecycle: Arc<Lifecycle>,
        manager: Arc<Mutex<WorkspaceManager>>,
        client: ExecutionSpecClient,
    ) -> Self {
        let host_root = read_host_root();
        Self::new(lifecycle, manager, client, host_root)
    }

    pub(crate) async fn failure<T>(&self, workspace_id: &str, error: RuntimeError) -> Result<T> {
        let detail = error.to_string();
        let deleted_after_destroy = matches!(&error, RuntimeError::ExecutionSpecNotFound(_))
            && self
                .registry
                .status(workspace_id)
                .await
                .is_some_and(|status| status.state == MaterializationState::Released);
        if !deleted_after_destroy {
            self.lifecycle
                .fail_materialization(workspace_id, &detail)
                .await;
        }
        error!(workspace_id, error = %detail, "workspace materialization failed");
        Err(error)
    }

    /// Identity-only check for remote MCP calls. Fetches the
    /// targeted ExecutionSpec (fail-closed on unknown id) without creating
    /// any container or host directory.
    pub async fn ensure_workspace_identity(&self, workspace_id: &str) -> Result<()> {
        if !is_safe_workspace_id(workspace_id) {
            return self
                .failure(
                    workspace_id,
                    RuntimeError::InvalidExecutionSpec {
                        workspace_id: workspace_id.to_string(),
                        detail: "workspaceId contains invalid route characters".to_string(),
                    },
                )
                .await;
        }
        let _guard = self.lifecycle.operation_lock().lock(workspace_id).await;
        self.client
            .fetch_for_workspace(workspace_id)
            .await
            .map(|_| ())
    }

    pub async fn ensure_workspace_materialized(
        &self,
        workspace_id: &str,
    ) -> Result<XiheRuntimeInstance> {
        let guard = self.lifecycle.operation_lock().lock(workspace_id).await;
        self.ensure_workspace_materialized_with_guard(&guard).await
    }

    /// Materialize while the caller owns the workspace operation guard. This
    /// lets the HTTP handler hold one guard across its state write and the
    /// materialization/watcher setup without recursively acquiring the lock.
    pub async fn ensure_workspace_materialized_with_guard(
        &self,
        guard: &WorkspaceOperationGuard,
    ) -> Result<XiheRuntimeInstance> {
        let workspace_id = guard.workspace_id();
        if !is_safe_workspace_id(workspace_id) {
            return self
                .failure(
                    workspace_id,
                    RuntimeError::InvalidExecutionSpec {
                        workspace_id: workspace_id.to_string(),
                        detail: "workspaceId contains invalid route characters".to_string(),
                    },
                )
                .await;
        }

        // Bound materialization work so a stuck Docker
        // create/start cannot leave the workspace in `materializing` forever.
        // The timer starts after the per-workspace lock is acquired so queued
        // callers are not charged for a peer's in-flight work. Partial
        // containers are left to the next ensure's pre-create cleanup.
        let timeout = self.materialize_timeout;
        match tokio::time::timeout(timeout, self.materialize_locked(workspace_id)).await {
        Ok(result) => result,
        Err(_) => {
            self.failure(
                workspace_id,
                RuntimeError::WorkspaceMaterializationFailed {
                    workspace_id: workspace_id.to_string(),
                    detail: format!(
                        "workspace materialization timed out after {timeout:?} (layer=runtime.materialize, source={})",
                        self.materialize_timeout_source
                    ),
                },
            )
            .await
        }
    }
    }
}
