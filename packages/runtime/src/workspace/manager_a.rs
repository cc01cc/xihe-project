use super::*;

impl WorkspaceManager {
    pub fn new() -> Self {
        Self {
            workspaces: HashMap::new(),
            docker: None,
        }
    }

    pub(crate) async fn get_docker(&mut self) -> Result<&Docker> {
        if self.docker.is_none() {
            let docker = Docker::connect_with_local_defaults()
                .map_err(|e| RuntimeError::Docker(e.to_string()))?;
            self.docker = Some(docker);
        }
        Ok(self.docker.as_ref().unwrap())
    }

    pub async fn create_workspace(
        &mut self,
        ws_id: &str,
        workspace_path: &str,
        profile: SecurityProfile,
        image: &str,
    ) -> Result<WorkspaceState> {
        let name = container_name(ws_id);

        // Establish the Docker connection first: remove_container_best_effort is a
        // no-op when self.docker is not yet connected.
        self.get_docker().await?;
        // Sandbox containers are ephemeral; WorkspaceStorage persists. A leftover
        // container from a previous Runtime generation (unclean shutdown) must be
        // removed before creating a fresh one — never touch host storage here.
        self.remove_container_best_effort(&name).await;

        let docker = self.get_docker().await?;

        fs::create_dir_all(workspace_path)
            .await
            .map_err(RuntimeError::Io)?;

        // Host writability probe — fail with STORAGE_UNAVAILABLE if not writable.
        {
            let probe_file = PathBuf::from(workspace_path).join(".xihe-probe-writable");
            let content = format!("probe-{ws_id}");
            if let Err(e) = fs::write(&probe_file, content.as_bytes()).await {
                return Err(RuntimeError::Io(std::io::Error::new(
                    std::io::ErrorKind::PermissionDenied,
                    format!(
                        "STORAGE_UNAVAILABLE: host writability probe failed for {workspace_path}: {e}"
                    ),
                )));
            }
            let _ = fs::remove_file(&probe_file).await;
        }
        // Available space check (>64MB).
        {
            let available = fs2::available_space(workspace_path).map_err(|e| {
                RuntimeError::Io(std::io::Error::other(format!(
                    "STORAGE_UNAVAILABLE: available_space check failed for {workspace_path}: {e}"
                )))
            })?;
            if available < 64 * 1024 * 1024 {
                return Err(RuntimeError::Io(std::io::Error::new(
                    std::io::ErrorKind::StorageFull,
                    format!(
                        "STORAGE_UNAVAILABLE: insufficient space for {workspace_path}: {available} bytes available"
                    ),
                )));
            }
        }

        // No published container-runtime port; workspace
        // operations and MCP sessions flow through Docker exec, so Docker network
        // reachability is not required (and never worked on native Windows hosts).
        let mut labels = HashMap::new();
        if let Ok(run_id) = std::env::var("XIHE_E2E_RUN_ID") {
            labels.insert(String::from("xihe.e2e.run-id"), run_id);
        }
        // Every container carries its owning stack; containers
        // without the label are treated as stack-1 on cleanup.
        labels.insert(STACK_LABEL.to_string(), sandbox_stack_id_from(env_lookup));
        let labels = Some(labels);

        // Sandbox resource limits are deployment-authority env knobs
        // (XIHE_SANDBOX_MEMORY_MB / XIHE_SANDBOX_CPUS / XIHE_SANDBOX_PIDS_LIMIT);
        // defaults preserve the 512 MB / 2 CPU / 100 pids profile.
        let limits = SandboxResourceLimits::from_env();
        info!(
            "sandbox resource limits: ws_id={} memory={}MB cpus={} pids={}",
            ws_id,
            limits.memory_bytes / (1024 * 1024),
            limits.nano_cpus / 1_000_000_000,
            limits.pids_limit
        );

        let host_config = HostConfig {
            memory: Some(limits.memory_bytes),
            memory_swap: Some(limits.memory_swap_bytes),
            nano_cpus: Some(limits.nano_cpus),
            pids_limit: Some(limits.pids_limit),
            cap_drop: Some(vec!["ALL".to_string()]),
            security_opt: Some(vec!["no-new-privileges:true".to_string()]),
            binds: Some(vec![format!("{}:/workspace:rw", workspace_path)]),
            network_mode: match profile {
                SecurityProfile::Strict => Some("none".to_string()),
                SecurityProfile::Coding => Some("bridge".to_string()),
                SecurityProfile::Isolated => Some("bridge".to_string()),
            },
            readonly_rootfs: Some(matches!(
                profile,
                SecurityProfile::Strict | SecurityProfile::Isolated
            )),
            ..Default::default()
        };

        let config = ContainerCreateBody {
            image: Some(image.to_string()),
            cmd: Some(vec!["sleep".into(), "infinity".into()]),
            labels,
            host_config: Some(host_config),
            env: match profile {
                SecurityProfile::Coding => Some(vec![
                    "HTTP_PROXY=http://audit-proxy:8080".to_string(),
                    "HTTPS_PROXY=http://audit-proxy:8080".to_string(),
                ]),
                _ => None,
            },
            working_dir: Some("/workspace".to_string()),
            ..Default::default()
        };

        let opts = CreateContainerOptions {
            name: Some(name.clone()),
            ..Default::default()
        };

        let container = docker
            .create_container(Some(opts), config)
            .await
            .map_err(|e| RuntimeError::Docker(format!("create container: {e}")))?;

        docker
            .start_container(&name, None::<StartContainerOptions>)
            .await
            .map_err(|e| RuntimeError::Docker(format!("start container: {e}")))?;

        let state = WorkspaceState {
            ws_id: ws_id.to_string(),
            workspace_path: workspace_path.to_string(),
            container_name: name,
            container_id: container.id,
            profile,
        };

        // Start xihe-container-runtime inside the container.
        if let Err(error) = self.probe_container_ready(&state).await {
            self.remove_container_best_effort(&state.container_name)
                .await;
            return Err(error);
        }

        // Verify the bind mount through the sentinel file before using the container.
        if let Err(e) = self.verify_mount(&state).await {
            // Clean up container on mount verification failure to avoid orphan
            self.remove_container_best_effort(&state.container_name)
                .await;
            return Err(e);
        }

        // Strict isolation: probe egress and lateral access directly; failure is STRICT_PROBE_FAILED.
        if profile == SecurityProfile::Strict
            && let Err(e) = self.verify_strict_isolation(&state).await
        {
            self.remove_container_best_effort(&state.container_name)
                .await;
            return Err(e);
        }

        self.workspaces.insert(ws_id.to_string(), state.clone());
        info!(
            "Workspace created: ws_id={}, path={}",
            ws_id, workspace_path
        );
        Ok(state)
    }

    pub async fn delete_workspace(&mut self, ws_id: &str) -> Result<()> {
        let state = self
            .workspaces
            .get(ws_id)
            .cloned()
            .ok_or_else(|| RuntimeError::SandboxNotFound(ws_id.to_string()))?;

        self.remove_ephemeral_container(&state).await?;
        self.workspaces.remove(ws_id);

        info!(
            "Sandbox deleted: ws_id={} container={} WorkspaceStorage preserved at {}",
            ws_id, state.container_name, state.workspace_path
        );
        Ok(())
    }

    /// Recreate only the ephemeral Sandbox Container while preserving WorkspaceStorage.
    pub async fn recreate_workspace(
        &mut self,
        ws_id: &str,
        workspace_path: &str,
        profile: SecurityProfile,
        image: &str,
    ) -> Result<WorkspaceState> {
        if let Some(previous) = self.workspaces.get(ws_id).cloned() {
            self.remove_ephemeral_container(&previous).await?;
            self.workspaces.remove(ws_id);
            info!(
                "Sandbox container removed for reconcile: ws_id={} storage_preserved={}",
                ws_id, previous.workspace_path
            );
        }

        self.create_workspace(ws_id, workspace_path, profile, image)
            .await
    }

    pub async fn pause_container(&self, ws_id: &str) -> Result<()> {
        let state = self
            .workspaces
            .get(ws_id)
            .ok_or_else(|| RuntimeError::SandboxNotFound(ws_id.to_string()))?;
        let docker = self
            .docker
            .as_ref()
            .ok_or_else(|| RuntimeError::Docker("Docker not connected".to_string()))?;
        docker
            .pause_container(&state.container_name)
            .await
            .map_err(|e| RuntimeError::Docker(format!("pause container: {e}")))?;
        info!("Container paused: ws_id={}", ws_id);
        Ok(())
    }

    pub async fn unpause_container(&self, ws_id: &str) -> Result<()> {
        let state = self
            .workspaces
            .get(ws_id)
            .ok_or_else(|| RuntimeError::SandboxNotFound(ws_id.to_string()))?;
        let docker = self
            .docker
            .as_ref()
            .ok_or_else(|| RuntimeError::Docker("Docker not connected".to_string()))?;
        docker
            .unpause_container(&state.container_name)
            .await
            .map_err(|e| RuntimeError::Docker(format!("unpause container: {e}")))?;
        info!("Container unpaused: ws_id={}", ws_id);
        Ok(())
    }

    pub async fn stop_container(&self, ws_id: &str) -> Result<()> {
        let state = self
            .workspaces
            .get(ws_id)
            .ok_or_else(|| RuntimeError::SandboxNotFound(ws_id.to_string()))?;
        let docker = self
            .docker
            .as_ref()
            .ok_or_else(|| RuntimeError::Docker("Docker not connected".to_string()))?;
        docker
            .stop_container(
                &state.container_name,
                Some(StopContainerOptions {
                    t: Some(10),
                    ..Default::default()
                }),
            )
            .await
            .map_err(|e| RuntimeError::Docker(format!("stop container: {e}")))?;
        info!("Container stopped: ws_id={}", ws_id);
        Ok(())
    }
}
