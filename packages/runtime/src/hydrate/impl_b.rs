use super::*;

impl WorkspaceEnsurer {
    pub(crate) async fn materialize_locked(
        &self,
        workspace_id: &str,
    ) -> Result<XiheRuntimeInstance> {
        // A cache hit must still be checked against CP. Comparing the Registry with
        // itself cannot detect a changed ExecutionSpec.
        let cached_instance = self.registry.get(workspace_id).await;
        let spec = match self.client.fetch_for_workspace(workspace_id).await {
            Ok(spec) => spec,
            Err(error) => return self.failure(workspace_id, error).await,
        };
        let profile = match spec.security_profile(workspace_id) {
            Ok(profile) => profile,
            Err(error) => return self.failure(workspace_id, error).await,
        };
        let workspace_path = if spec.storage_mode == "direct_attach" {
            let declared = match declared_root_list(&spec) {
                Ok(declared) => declared,
                Err(error) => return self.failure(workspace_id, error).await,
            };
            let default_root = match direct_attach_default_root(&spec, &declared) {
                Ok(root) => root,
                Err(error) => return self.failure(workspace_id, error).await,
            };
            let default_root_path = PathBuf::from(&default_root.host_path);
            match tokio::fs::canonicalize(&default_root_path).await {
                Ok(path) if path.is_dir() => path,
                Ok(_) => {
                    return self
                        .failure(
                            workspace_id,
                            RuntimeError::InvalidPath(
                                "direct-attach default root is not a directory".to_string(),
                            ),
                        )
                        .await;
                }
                Err(error) => {
                    return self
                        .failure(
                            workspace_id,
                            RuntimeError::InvalidPath(format!(
                                "direct-attach default root is not accessible: {error}"
                            )),
                        )
                        .await;
                }
            }
        } else {
            let host_root = match self.host_root.as_deref() {
                Some(host_root) => host_root,
                None => {
                    return self
                        .failure(
                            workspace_id,
                            RuntimeError::WorkspaceMaterializationFailed {
                                workspace_id: workspace_id.to_string(),
                                detail: "XIHE_WORKSPACE_HOST_ROOT is not configured".to_string(),
                            },
                        )
                        .await;
                }
            };
            match storage::resolve_host_path(
                &host_root.to_string_lossy(),
                &spec.storage_ref,
                workspace_id,
            )
            .await
            {
                Ok(path) => path,
                Err(error) => return self.failure(workspace_id, error).await,
            }
        };
        let workspace_path_string = workspace_path.to_string_lossy().to_string();
        let image = spec.image(&self.default_image).to_string();

        if let Some(instance) = cached_instance.as_ref()
        && instance.generation == spec.generation
        && instance.spec_hash == spec.sandbox_spec_hash
        && instance.profile == profile
        && instance.workspace_path == workspace_path_string
        && instance.state == InstanceState::Active
        // CP bumps generation on a mode switch, so this is
        // defense-in-depth — a stale mode must never satisfy a cache hit.
        && instance.execution_mode == spec.execution_mode
        {
            self.registry.update_last_active(workspace_id).await;
            if let Err(error) = self
                .lifecycle
                .mark_ready(workspace_id, spec.generation, &spec.sandbox_spec_hash)
                .await
            {
                warn!(workspace_id, error = %error, "cache-hit revalidation: mark_ready failed");
            }
            info!(
                workspace_id,
                generation = spec.generation,
                spec_hash = %spec.sandbox_spec_hash,
                "workspace materialization cache hit validated against targeted ExecutionSpec"
            );
            return Ok(instance.clone());
        }

        if let Some(instance) = cached_instance.as_ref() {
            if !matches!(instance.state, InstanceState::Active) {
                info!(
                    workspace_id,
                    cached_state = ?instance.state,
                    "workspace cache skipped: container not active (reaper or external stop); reconciling"
                );
            } else if instance.generation != spec.generation {
                info!(
                    workspace_id,
                    cached_generation = instance.generation,
                    live_generation = spec.generation,
                    "workspace stale generation detected (fencing); reconciling"
                );
            } else {
                info!(
                    workspace_id,
                    cached_spec_hash = %instance.spec_hash,
                    live_spec_hash = %spec.sandbox_spec_hash,
                    "workspace spec hash drift detected; reconciling"
                );
            }
        }

        self.lifecycle.begin_materialize(workspace_id).await;

        if spec.storage_mode == "direct_attach" {
            self.lifecycle
                .register_ready_with_mode(
                    workspace_id,
                    &workspace_path_string,
                    profile,
                    spec.generation,
                    &spec.sandbox_spec_hash,
                    &spec.execution_mode,
                )
                .await?;
            return self.registry.get(workspace_id).await.ok_or_else(|| {
                RuntimeError::WorkspaceMaterializationFailed {
                    workspace_id: workspace_id.to_string(),
                    detail: "direct-attach registration did not create a runtime instance"
                        .to_string(),
                }
            });
        }

        // A Paused container must be
        // unpaused, never force-recreated — recreation would destroy process
        // state that Docker pause explicitly preserves. Unpause failure is
        // fail-closed: no silent fallback to recreate.
        if cached_instance
            .as_ref()
            .is_some_and(|i| i.state == InstanceState::Paused)
        {
            let unpause_result = {
                let manager = self.manager.lock().await;
                manager.unpause_container(workspace_id).await
            };
            match unpause_result {
                Ok(()) => {
                    info!(
                        workspace_id,
                        "paused workspace unpaused during materialization (M-2 activation path)"
                    );
                    if let Err(error) = self
                        .lifecycle
                        .mark_ready(workspace_id, spec.generation, &spec.sandbox_spec_hash)
                        .await
                    {
                        return self.failure(workspace_id, error).await;
                    }
                    return Ok(cached_instance.expect("paused instance checked above"));
                }
                Err(error) => {
                    return self
                        .failure(
                            workspace_id,
                            RuntimeError::WorkspaceMaterializationFailed {
                                workspace_id: workspace_id.to_string(),
                                detail: format!(
                                    "unpause failed (fail-closed, no recreate fallback): {error}"
                                ),
                            },
                        )
                        .await;
                }
            }
        }

        let force_recreate = cached_instance.is_some();

        let container_state = {
            let mut manager = self.manager.lock().await;
            let result = if force_recreate {
                manager
                    .recreate_workspace(workspace_id, &workspace_path_string, profile, &image)
                    .await
            } else if let Some(existing) = manager.get_state(workspace_id).cloned() {
                if existing.workspace_path == workspace_path_string && existing.profile == profile {
                    Ok(existing)
                } else {
                    manager
                        .recreate_workspace(workspace_id, &workspace_path_string, profile, &image)
                        .await
                }
            } else {
                manager
                    .create_workspace(workspace_id, &workspace_path_string, profile, &image)
                    .await
            };
            match result {
                Ok(state) => Some(state),
                Err(error) => return self.failure(workspace_id, error).await,
            }
        };

        if let Err(error) = self
            .lifecycle
            .register_ready(
                workspace_id,
                &workspace_path_string,
                profile,
                spec.generation,
                &spec.sandbox_spec_hash,
            )
            .await
        {
            return self.failure(workspace_id, error).await;
        }
        let instance = self
            .registry
            .get(workspace_id)
            .await
            .expect("workspace registry entry must exist after materialization");
        info!(
            workspace_id,
            generation = spec.generation,
            spec_hash = %spec.sandbox_spec_hash,
            container = container_state
                .as_ref()
                .map(|state: &WorkspaceState| state.container_name.as_str())
                .unwrap_or("none"),
            "workspace materialization cache miss completed"
        );
        Ok(instance)
    }
}
