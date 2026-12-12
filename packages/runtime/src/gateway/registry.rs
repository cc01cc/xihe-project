use super::*;

/// Concurrent-safe registry of per-workspace runtime instances.
///
/// All access goes through `Arc<RwLock<HashMap>>` so the registry
/// can be shared across tokio tasks (e.g. axum router + idle reaper).
#[derive(Debug, Default)]
pub struct WorkspaceRegistry {
    pub(crate) instances: Arc<RwLock<HashMap<String, XiheRuntimeInstance>>>,
    pub(crate) statuses: Arc<RwLock<HashMap<String, WorkspaceStatus>>>,
}

impl WorkspaceRegistry {
    pub fn new() -> Self {
        Self::default()
    }

    // State-mutating methods are crate-private; every write
    // goes through `Lifecycle` (single authoritative write path).
    #[cfg(test)]
    pub(crate) async fn register(&self, ws_id: &str, workspace_path: &str) {
        self.register_with_spec(ws_id, workspace_path, SecurityProfile::Strict, 0, "")
            .await;
    }

    #[cfg(test)]
    pub(crate) async fn register_with_spec(
        &self,
        ws_id: &str,
        workspace_path: &str,
        profile: SecurityProfile,
        generation: u64,
        spec_hash: &str,
    ) {
        self.register_with_spec_and_mode(
            ws_id,
            workspace_path,
            profile,
            generation,
            spec_hash,
            "docker",
        )
        .await;
    }

    pub(crate) async fn register_with_spec_and_mode(
        &self,
        ws_id: &str,
        workspace_path: &str,
        profile: SecurityProfile,
        generation: u64,
        spec_hash: &str,
        execution_mode: &str,
    ) {
        let instance = XiheRuntimeInstance::new_with_spec_and_mode(
            ws_id,
            workspace_path,
            profile,
            generation,
            spec_hash,
            execution_mode,
        );
        self.instances
            .write()
            .await
            .insert(ws_id.to_string(), instance);
        self.mark_ready(ws_id, generation, spec_hash).await;
    }

    /// CP 推送的 direct_attach 注册。
    ///
    /// 只记录 `workspaceId → hostPath`（+ 执行模式）映射，让发现/切片面解析真实宿主目录，
    /// 而不是回退到托管布局 `<hostRoot>/<workspaceId>`。**不是** lifecycle 迁移、**不**
    /// materialize 沙盒；重复注册覆盖（HashMap 按 workspace id 键）。模式由调用方
    /// （CP）按 workspace 既有类型派生，handler 已校验与路径形态一致。
    pub async fn register_external(&self, ws_id: &str, workspace_path: &str, execution_mode: &str) {
        self.register_with_spec_and_mode(
            ws_id,
            workspace_path,
            SecurityProfile::Strict,
            0,
            "",
            execution_mode,
        )
        .await;
    }

    pub(crate) async fn mark_materializing(&self, ws_id: &str) {
        let mut statuses = self.statuses.write().await;
        let previous_generation = statuses.get(ws_id).and_then(|status| status.generation);
        let previous_hash = statuses
            .get(ws_id)
            .and_then(|status| status.spec_hash.clone());
        statuses.insert(
            ws_id.to_string(),
            WorkspaceStatus {
                workspace_id: ws_id.to_string(),
                state: MaterializationState::Materializing,
                generation: previous_generation,
                spec_hash: previous_hash,
                last_error: None,
                release_reason: None,
            },
        );
    }

    pub(crate) async fn mark_ready(&self, ws_id: &str, generation: u64, spec_hash: &str) {
        self.statuses.write().await.insert(
            ws_id.to_string(),
            WorkspaceStatus {
                workspace_id: ws_id.to_string(),
                state: MaterializationState::Ready,
                generation: (generation != 0).then_some(generation),
                spec_hash: (!spec_hash.is_empty()).then_some(spec_hash.to_string()),
                last_error: None,
                release_reason: None,
            },
        );
    }

    pub(crate) async fn mark_failed(&self, ws_id: &str, error: &str) {
        let mut statuses = self.statuses.write().await;
        let previous_generation = statuses.get(ws_id).and_then(|status| status.generation);
        let previous_hash = statuses
            .get(ws_id)
            .and_then(|status| status.spec_hash.clone());
        statuses.insert(
            ws_id.to_string(),
            WorkspaceStatus {
                workspace_id: ws_id.to_string(),
                state: MaterializationState::Failed,
                generation: previous_generation,
                spec_hash: previous_hash,
                last_error: Some(error.to_string()),
                release_reason: None,
            },
        );
    }

    /// Release marker that records the origin
    /// (`USER_RELEASED` / `AUTO_EVICT` / `DESTROYED`) so the UI can tell a user
    /// release from an idle reaper evict.
    pub(crate) async fn mark_released_with_reason(&self, ws_id: &str, reason: Option<&str>) {
        let mut statuses = self.statuses.write().await;
        let previous_generation = statuses.get(ws_id).and_then(|status| status.generation);
        let previous_hash = statuses
            .get(ws_id)
            .and_then(|status| status.spec_hash.clone());
        statuses.insert(
            ws_id.to_string(),
            WorkspaceStatus {
                workspace_id: ws_id.to_string(),
                state: MaterializationState::Released,
                generation: previous_generation,
                spec_hash: previous_hash,
                last_error: None,
                release_reason: reason.map(|value| value.to_string()),
            },
        );
    }

    pub async fn status(&self, ws_id: &str) -> Option<WorkspaceStatus> {
        self.statuses.read().await.get(ws_id).cloned()
    }

    /// Explicit destroy in flight. Late ensure sees
    /// this marker and rejects with 409 `WORKSPACE_DESTROYING`.
    pub(crate) async fn mark_destroying(&self, ws_id: &str) {
        let mut statuses = self.statuses.write().await;
        let previous_generation = statuses.get(ws_id).and_then(|status| status.generation);
        let previous_hash = statuses
            .get(ws_id)
            .and_then(|status| status.spec_hash.clone());
        statuses.insert(
            ws_id.to_string(),
            WorkspaceStatus {
                workspace_id: ws_id.to_string(),
                state: MaterializationState::Destroying,
                generation: previous_generation,
                spec_hash: previous_hash,
                last_error: None,
                release_reason: None,
            },
        );
    }

    pub(crate) async fn unregister(&self, ws_id: &str) {
        self.instances.write().await.remove(ws_id);
    }

    pub async fn get(&self, ws_id: &str) -> Option<XiheRuntimeInstance> {
        self.instances.read().await.get(ws_id).cloned()
    }

    pub fn try_get(&self, ws_id: &str) -> Option<XiheRuntimeInstance> {
        self.instances.try_read().ok()?.get(ws_id).cloned()
    }

    pub async fn contains(&self, ws_id: &str) -> bool {
        self.instances.read().await.contains_key(ws_id)
    }

    pub(crate) async fn update_last_active(&self, ws_id: &str) {
        if let Some(instance) = self.instances.write().await.get_mut(ws_id) {
            instance.last_active = SystemTime::now();
        }
    }

    pub async fn is_idle(&self, ws_id: &str, threshold: Duration) -> bool {
        self.instances
            .read()
            .await
            .get(ws_id)
            .map(|instance| instance.is_idle(threshold))
            .unwrap_or(false)
    }

    pub(crate) async fn set_state(&self, ws_id: &str, state: InstanceState) {
        if let Some(instance) = self.instances.write().await.get_mut(ws_id) {
            instance.state = state;
        }
    }

    pub async fn all_instances(&self) -> Vec<XiheRuntimeInstance> {
        self.instances.read().await.values().cloned().collect()
    }

    /// Per-workspace fail-closed consistency gate.
    /// Returns the subset of cross-map issues affecting `ws_id`. Mutation
    /// handlers must reject when this is non-empty instead of only logging.
    pub async fn check_workspace_consistency(&self, ws_id: &str) -> Vec<String> {
        let instances = self.instances.read().await;
        let statuses = self.statuses.read().await;
        collect_consistency_issues(&instances, &statuses)
            .into_iter()
            .filter(|issue| issue.starts_with(&format!("{ws_id}:")))
            .collect()
    }

    /// Cross-map consistency check: detect and log cases where InstanceState
    /// and MaterializationState are contradictory. Called at key transition
    /// points to catch dual-map divergence early.
    pub async fn check_consistency(&self) -> Vec<String> {
        let instances = self.instances.read().await;
        let statuses = self.statuses.read().await;
        let issues = collect_consistency_issues(&instances, &statuses);

        if !issues.is_empty() {
            tracing::warn!(
                consistency_issue_count = issues.len(),
                consistency_issues = ?issues,
                "cross-map consistency issues detected"
            );
        }
        issues
    }
}
