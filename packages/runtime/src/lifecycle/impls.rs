use super::*;

impl Lifecycle {
    pub fn new(
        registry: Arc<WorkspaceRegistry>,
        operation_lock: Arc<WorkspaceOperationLock>,
    ) -> Self {
        Self {
            registry,
            operation_lock,
            transitions: Mutex::new(()),
        }
    }

    pub fn operation_lock(&self) -> &Arc<WorkspaceOperationLock> {
        &self.operation_lock
    }

    pub fn registry(&self) -> &Arc<WorkspaceRegistry> {
        &self.registry
    }

    /// Serialised transition gate. Callers hold the guard across the Docker
    /// verb + registry write so concurrent transitions cannot interleave.
    pub async fn transition_guard(&self) -> MutexGuard<'_, ()> {
        self.transitions.lock().await
    }

    /// Apply `to` with legality checking, logging and dual-map write-through.
    /// `reason` carries the failure detail for `Failed` transitions.
    pub async fn transition(
        &self,
        ws_id: &str,
        to: LifecycleState,
        reason: Option<&str>,
    ) -> Result<(), RuntimeError> {
        let _guard = self.transitions.lock().await;
        self.transition_locked(ws_id, to, reason).await
    }

    /// Apply without re-acquiring the transition mutex (caller already holds
    /// [`Lifecycle::transition_guard`], e.g. across a Docker verb).
    pub async fn transition_locked(
        &self,
        ws_id: &str,
        to: LifecycleState,
        reason: Option<&str>,
    ) -> Result<(), RuntimeError> {
        let from = self.ensure_legal(ws_id, to).await?;
        self.write_through(ws_id, to, reason).await;
        info!(
            workspace_id = %ws_id,
            from = from.map(|s| s.as_str()).unwrap_or("none"),
            to = to.as_str(),
            reason = reason.unwrap_or(""),
            "workspace lifecycle transition"
        );
        Ok(())
    }

    /// Legality gate: same-state writes are idempotent no-ops;
    /// anything not in `allows()` fails loudly. Returns the derived from-state.
    pub(crate) async fn ensure_legal(
        &self,
        ws_id: &str,
        to: LifecycleState,
    ) -> Result<Option<LifecycleState>, RuntimeError> {
        let from = self.current(ws_id).await;
        if let Some(from) = from
            && from != to
            && !from.allows(to)
        {
            return Err(RuntimeError::InvalidTransition {
                workspace_id: ws_id.to_string(),
                from: from.as_str(),
                to: to.as_str(),
            });
        }
        Ok(from)
    }

    /// Current canonical state, deriving from the registry dual maps.
    /// `destroying` has its own map entry; otherwise instance state wins and
    /// the status map refines it.
    pub async fn current(&self, ws_id: &str) -> Option<LifecycleState> {
        let instance = self.registry.get(ws_id).await;
        let status = self.registry.status(ws_id).await;
        derive_state(instance.as_ref().map(|i| i.state), status.map(|s| s.state))
    }

    /// Terminate the workspace record: destroy finished successfully; there is
    /// no resident `destroyed` state — the instance disappears and the status map
    /// keeps a `released` marker for the UI's "已释放" presentation.
    pub async fn complete_destroy(&self, ws_id: &str) {
        let _guard = self.transitions.lock().await;
        self.registry.unregister(ws_id).await;
        self.registry
            .mark_released_with_reason(ws_id, Some("DESTROYED"))
            .await;
        info!(workspace_id = %ws_id, "workspace lifecycle: destroy complete (unregistered)");
    }

    /// Startup/periodic rebuild (the registry is a cache). Derives lifecycle
    /// state from live Docker facts; entries absent from Docker cannot be
    /// reconstructed and are simply absent (404 on later access).
    #[cfg(test)]
    pub async fn rebuild_from_instances(&self, live: Vec<(String, InstanceState)>) {
        let _guard = self.transitions.lock().await;
        for (ws_id, state) in live {
            if self.registry.get(&ws_id).await.is_some() {
                continue;
            }
            let target = match state {
                InstanceState::Active => LifecycleState::Ready,
                InstanceState::Paused => LifecycleState::Paused,
                InstanceState::Stopped => LifecycleState::Stopped,
                // Non-canonical tiers never re-enter the public enum.
                InstanceState::Suspended | InstanceState::Released => LifecycleState::Stopped,
            };
            self.registry.register(&ws_id, "").await;
            self.write_through(&ws_id, target, None).await;
            info!(workspace_id = %ws_id, to = target.as_str(), "workspace lifecycle rebuilt");
        }
    }

    /// Progress marker: materialization started. This is NOT a canonical state
    /// transition (`Creating` is derived from `instance + status=Materializing`),
    /// so it is allowed to re-enter from Ready/Paused; it exists so UI and the
    /// consistency checker can see an operation in flight.
    pub async fn begin_materialize(&self, ws_id: &str) {
        let _guard = self.transitions.lock().await;
        self.registry.mark_materializing(ws_id).await;
        info!(workspace_id = %ws_id, "workspace lifecycle: materializing");
    }

    /// Register (or replace) the instance and mark Ready with spec
    /// generation/hash. Used by the materialize success path.
    pub async fn register_ready(
        &self,
        ws_id: &str,
        workspace_path: &str,
        profile: SecurityProfile,
        generation: u64,
        spec_hash: &str,
    ) -> Result<(), RuntimeError> {
        self.register_ready_with_mode(
            ws_id,
            workspace_path,
            profile,
            generation,
            spec_hash,
            "docker",
        )
        .await
    }

    pub async fn register_ready_with_mode(
        &self,
        ws_id: &str,
        workspace_path: &str,
        profile: SecurityProfile,
        generation: u64,
        spec_hash: &str,
        execution_mode: &str,
    ) -> Result<(), RuntimeError> {
        let _guard = self.transitions.lock().await;
        self.ensure_legal(ws_id, LifecycleState::Ready).await?;
        self.registry
            .register_with_spec_and_mode(
                ws_id,
                workspace_path,
                profile,
                generation,
                spec_hash,
                execution_mode,
            )
            .await;
        info!(
            workspace_id = %ws_id,
            generation, "workspace lifecycle: registered ready"
        );
        Ok(())
    }

    /// Mark Ready without re-registering: instance flips Active + status ready
    /// carries generation/hash. Used by cache-hit revalidation and unpause.
    pub async fn mark_ready(
        &self,
        ws_id: &str,
        generation: u64,
        spec_hash: &str,
    ) -> Result<(), RuntimeError> {
        let _guard = self.transitions.lock().await;
        self.ensure_legal(ws_id, LifecycleState::Ready).await?;
        if self.registry.get(ws_id).await.is_some() {
            self.registry.set_state(ws_id, InstanceState::Active).await;
        }
        self.registry.mark_ready(ws_id, generation, spec_hash).await;
        info!(
            workspace_id = %ws_id,
            generation, "workspace lifecycle: ready"
        );
        Ok(())
    }

    /// Materialize failed midway: `Failed(reason)` + instance entry removed
    /// (the registry is a cache). Failure recording must never be interrupted by a
    /// legality check, so this writes unconditionally.
    pub async fn fail_materialization(&self, ws_id: &str, detail: &str) {
        let _guard = self.transitions.lock().await;
        self.registry.mark_failed(ws_id, detail).await;
        self.registry.unregister(ws_id).await;
        warn!(
            workspace_id = %ws_id,
            error = %detail,
            "workspace lifecycle: materialization failed"
        );
    }

    /// Reaper evict: drop the instance record and keep a `released` marker
    /// (fixes the 0345 gap where evict only unregistered, leaving stale status).
    pub async fn evict(&self, ws_id: &str) {
        let _guard = self.transitions.lock().await;
        self.registry.unregister(ws_id).await;
        self.registry
            .mark_released_with_reason(ws_id, Some("AUTO_EVICT"))
            .await;
        info!(workspace_id = %ws_id, "workspace lifecycle: evicted (record released)");
    }

    /// User-triggered release of the workspace's
    /// execution resources. Reuses the direct-attach evict primitive (stop the
    /// watcher + unregister the in-memory instance + terminate the job process
    /// tree are done by the caller) and records the release origin
    /// (`USER_RELEASED`). Docker containers are never stopped/deleted here.
    pub async fn release(&self, ws_id: &str, reason: &str) {
        let _guard = self.transitions.lock().await;
        self.registry.unregister(ws_id).await;
        self.registry
            .mark_released_with_reason(ws_id, Some(reason))
            .await;
        info!(workspace_id = %ws_id, reason = %reason, "workspace lifecycle: released");
    }

    pub(crate) async fn write_through(
        &self,
        ws_id: &str,
        to: LifecycleState,
        reason: Option<&str>,
    ) {
        let instance_state = match to {
            LifecycleState::Creating | LifecycleState::Ready => InstanceState::Active,
            LifecycleState::Paused => InstanceState::Paused,
            LifecycleState::Stopped | LifecycleState::Failed => InstanceState::Stopped,
            LifecycleState::Destroying => InstanceState::Stopped,
        };
        // Keep the instance entry's state in sync when one exists; entries are
        // created by materialize (register_with_spec), not by transitions.
        if self.registry.get(ws_id).await.is_some() {
            self.registry.set_state(ws_id, instance_state).await;
        }
        let status_state = match to {
            LifecycleState::Creating => MaterializationState::Materializing,
            LifecycleState::Ready => MaterializationState::Ready,
            LifecycleState::Paused
            | LifecycleState::Stopped
            | LifecycleState::Failed
            | LifecycleState::Destroying => MaterializationState::Ready,
        };
        match to {
            LifecycleState::Creating => self.registry.mark_materializing(ws_id).await,
            LifecycleState::Ready => {
                let (generation, hash) = self
                    .registry
                    .status(ws_id)
                    .await
                    .map_or((0, String::new()), |s| {
                        (s.generation.unwrap_or(0), s.spec_hash.unwrap_or_default())
                    });
                self.registry.mark_ready(ws_id, generation, &hash).await;
            }
            LifecycleState::Failed => {
                self.registry
                    .mark_failed(ws_id, reason.unwrap_or("workspace failed"))
                    .await;
            }
            LifecycleState::Destroying => {
                self.registry.mark_destroying(ws_id).await;
            }
            // Paused/Stopped live on the instance map; statuses stay Ready so
            // the consistency checker does not flag Ready-instance pairs.
            LifecycleState::Paused | LifecycleState::Stopped => {
                if self.registry.get(ws_id).await.is_none() {
                    // Instance entries for paused/stopped without a registry
                    // entry come from rebuild; nothing to mirror.
                }
            }
        }
        let _ = status_state;
    }
}
