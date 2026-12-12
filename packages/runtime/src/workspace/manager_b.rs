use super::*;

impl WorkspaceManager {
    /// 容器就绪探针（不依赖 `xihe-container-runtime` HTTP daemon
    /// 的 `/health` 创建门）。oneshot exec `true`：退出码 0 即就绪；失败 fail-closed。
    pub(crate) async fn probe_container_ready(&self, state: &WorkspaceState) -> Result<()> {
        let docker = self
            .docker
            .as_ref()
            .ok_or_else(|| RuntimeError::Docker("Docker not connected".to_string()))?;
        let deadline = Instant::now() + Duration::from_secs(10);
        let mut last_error = String::from("probe exec never ran");
        while Instant::now() < deadline {
            let exec = match docker
                .create_exec(
                    &state.container_name,
                    CreateExecOptions {
                        cmd: Some(vec!["sh".to_string(), "-c".to_string(), "true".to_string()]),
                        attach_stdout: Some(true),
                        attach_stderr: Some(true),
                        ..Default::default()
                    },
                )
                .await
            {
                Ok(exec) => exec,
                Err(error) => {
                    last_error = format!("create_exec: {error}");
                    tokio::time::sleep(Duration::from_millis(250)).await;
                    continue;
                }
            };
            match docker
                .start_exec(
                    &exec.id,
                    Some(StartExecOptions {
                        detach: false,
                        tty: false,
                        output_capacity: Some(64),
                    }),
                )
                .await
            {
                Ok(StartExecResults::Attached { mut output, .. }) => {
                    while output.next().await.is_some() {}
                }
                Ok(StartExecResults::Detached) => {
                    warn!(
                        workspace_id = %state.ws_id,
                        "probe exec unexpectedly detached"
                    );
                }
                Err(error) => {
                    warn!(
                        workspace_id = %state.ws_id,
                        error = %error,
                        "probe start_exec failed"
                    );
                }
            }
            match docker.inspect_exec(&exec.id).await {
                Ok(info) if info.exit_code == Some(0) => {
                    info!(
                        workspace_id = %state.ws_id,
                        "workspace container ready (exec probe)"
                    );
                    return Ok(());
                }
                Ok(info) => {
                    last_error = format!(
                        "probe exit_code={:?} running={:?}",
                        info.exit_code, info.running
                    );
                }
                Err(error) => {
                    last_error = format!("inspect_exec: {error}");
                }
            }
            tokio::time::sleep(Duration::from_millis(250)).await;
        }
        Err(RuntimeError::Docker(format!(
            "workspace container not ready for {}: {last_error}",
            state.ws_id
        )))
    }

    /// Verify the host -> container mount via a fixed sentinel.
    /// Writes `.xihe-sentinel` on host, then `cat | grep -q` inside container.
    pub(crate) async fn verify_mount(&self, state: &WorkspaceState) -> Result<()> {
        let docker = self
            .docker
            .as_ref()
            .ok_or_else(|| RuntimeError::Docker("Docker not connected".to_string()))?;
        let sentinel_path = PathBuf::from(&state.workspace_path).join(".xihe-sentinel");
        let expected = format!("sentinel-{}", state.ws_id);
        // Write sentinel on host (fixed single file per workspace)
        fs::write(&sentinel_path, expected.as_bytes())
            .await
            .map_err(|e| {
                RuntimeError::Io(std::io::Error::new(
                    std::io::ErrorKind::PermissionDenied,
                    format!(
                        "STORAGE_UNAVAILABLE: sentinel write failed for {}: {}",
                        state.workspace_path, e
                    ),
                ))
            })?;
        // Verify inside container: cat + grep
        let check_cmd = format!("cat /workspace/.xihe-sentinel | grep -q \"{expected}\"");
        let exec = docker
            .create_exec(
                &state.container_name,
                CreateExecOptions {
                    cmd: Some(vec!["sh".to_string(), "-c".to_string(), check_cmd]),
                    attach_stdout: Some(false),
                    attach_stderr: Some(false),
                    ..Default::default()
                },
            )
            .await
            .map_err(|e| RuntimeError::Docker(format!("verify mount create exec: {e}")))?;
        docker
            .start_exec(
                &exec.id,
                Some(bollard::exec::StartExecOptions {
                    detach: false,
                    tty: false,
                    output_capacity: Some(128),
                }),
            )
            .await
            .map_err(|e| RuntimeError::Docker(format!("verify mount start exec: {e}")))?;
        // Small delay to let inspect populate exit_code (bollard quirk on Windows)
        tokio::time::sleep(std::time::Duration::from_millis(200)).await;
        // Check exit code via inspect
        let info = docker
            .inspect_exec(&exec.id)
            .await
            .map_err(|e| RuntimeError::Docker(format!("verify mount inspect: {e}")))?;
        match info.exit_code {
            Some(0) => {
                info!("mount verified via sentinel for workspace {}", state.ws_id);
                Ok(())
            }
            Some(code) => Err(RuntimeError::Io(std::io::Error::other(format!(
                "STORAGE_UNAVAILABLE: sentinel mismatch for {}: expected {:?}, exit code {}",
                state.ws_id, expected, code
            )))),
            None => Err(RuntimeError::Docker(format!(
                "verify mount: no exit code for {}",
                state.ws_id
            ))),
        }
    }

    /// Strict isolation probes: external egress and lateral access must be blocked.
    /// Verifies external egress and lateral access are blocked via `curl`/`wget`.
    pub(crate) async fn verify_strict_isolation(&self, state: &WorkspaceState) -> Result<()> {
        let docker = self
            .docker
            .as_ref()
            .ok_or_else(|| RuntimeError::Docker("Docker not connected".to_string()))?;
        // Probes: (label, shell command that exits 0 when isolated (blocked), 1 when not isolated)
        let probes = [
            (
                "external_egress",
                "curl --connect-timeout 2 -s http://1.1.1.1:80 > /dev/null 2>&1 && exit 1; wget -qO- --timeout=2 http://1.1.1.1:80 > /dev/null 2>&1 && exit 1; exit 0",
            ),
            (
                "lateral_postgres",
                "curl --connect-timeout 2 -s http://postgres:5432 > /dev/null 2>&1 && exit 1; wget -qO- --timeout=2 http://postgres:5432 > /dev/null 2>&1 && exit 1; exit 0",
            ),
        ];
        for (label, cmd) in probes {
            let exec = docker
                .create_exec(
                    &state.container_name,
                    CreateExecOptions {
                        cmd: Some(vec!["sh".to_string(), "-c".to_string(), cmd.to_string()]),
                        attach_stdout: Some(false),
                        attach_stderr: Some(false),
                        ..Default::default()
                    },
                )
                .await
                .map_err(|e| {
                    RuntimeError::Docker(format!("strict probe {label} create exec: {e}"))
                })?;
            docker
                .start_exec(
                    &exec.id,
                    Some(bollard::exec::StartExecOptions {
                        detach: false,
                        tty: false,
                        output_capacity: Some(64),
                    }),
                )
                .await
                .map_err(|e| {
                    RuntimeError::Docker(format!("strict probe {label} start exec: {e}"))
                })?;
            let deadline = tokio::time::Instant::now() + std::time::Duration::from_secs(5);
            let exit_code = loop {
                let info = docker.inspect_exec(&exec.id).await.map_err(|e| {
                    RuntimeError::Docker(format!("strict probe {label} inspect: {e}"))
                })?;
                if let Some(code) = info.exit_code {
                    break code;
                }
                if tokio::time::Instant::now() >= deadline {
                    return Err(RuntimeError::Docker(format!(
                        "strict probe {label}: no exit code for {} within 5s",
                        state.ws_id
                    )));
                }
                tokio::time::sleep(std::time::Duration::from_millis(50)).await;
            };
            match exit_code {
                0 => {
                    info!("strict probe passed: ws_id={} probe={}", state.ws_id, label);
                }
                code => {
                    return Err(RuntimeError::Io(std::io::Error::new(
                        std::io::ErrorKind::PermissionDenied,
                        format!(
                            "STRICT_PROBE_FAILED: {} probe failed for {}: exit code {} (isolation broken)",
                            label, state.ws_id, code
                        ),
                    )));
                }
            }
        }
        info!("strict isolation verified for workspace {}", state.ws_id);
        Ok(())
    }

    pub fn get_state(&self, ws_id: &str) -> Option<&WorkspaceState> {
        self.workspaces.get(ws_id)
    }

    pub fn list_workspaces(&self) -> Vec<&WorkspaceState> {
        self.workspaces.values().collect()
    }

    pub fn workspace_count(&self) -> usize {
        self.workspaces.len()
    }

    pub async fn cleanup_orphans(&mut self) -> Result<u32> {
        let docker = self.get_docker().await?.clone();

        let mut removed = 0u32;
        let containers = docker
            .list_containers(Some(ListContainersOptions {
                all: true,
                ..Default::default()
            }))
            .await
            .map_err(|e| RuntimeError::Docker(e.to_string()))?;

        let prefix = container_prefix_from(env_lookup);
        let current_stack = sandbox_stack_id_from(env_lookup);

        for container in containers {
            let is_runtime_owned = container.names.as_ref().is_some_and(|names| {
                names.iter().any(|name| {
                    is_stack_container(name, container.labels.as_ref(), &prefix, &current_stack)
                })
            });
            let belongs_to_current_run = match std::env::var("XIHE_E2E_RUN_ID") {
                Ok(run_id) => container
                    .labels
                    .as_ref()
                    .and_then(|labels| labels.get("xihe.e2e.run-id"))
                    .is_some_and(|label| label == &run_id),
                Err(_) => container
                    .labels
                    .as_ref()
                    .is_none_or(|labels| !labels.contains_key("xihe.e2e.run-id")),
            };
            if is_runtime_owned
                && belongs_to_current_run
                && let Some(id) = &container.id
            {
                match docker
                    .remove_container(
                        id,
                        Some(RemoveContainerOptions {
                            force: true,
                            v: true,
                            link: false,
                        }),
                    )
                    .await
                {
                    Ok(_) => removed += 1,
                    Err(error) => {
                        warn!(
                            "orphan sandbox cleanup failed: container={} status={:?} error={}",
                            id, container.state, error
                        );
                    }
                }
            }
        }

        info!("Cleaned up {} orphan workspace container(s)", removed);
        Ok(removed)
    }

    pub(crate) async fn remove_ephemeral_container(&self, state: &WorkspaceState) -> Result<()> {
        let docker = self
            .docker
            .as_ref()
            .ok_or_else(|| RuntimeError::Docker("Docker not connected".to_string()))?;

        if let Err(error) = docker
            .stop_container(
                &state.container_name,
                Some(StopContainerOptions {
                    t: Some(10),
                    ..Default::default()
                }),
            )
            .await
        {
            warn!(
                "sandbox stop before delete failed: ws_id={} container={} error={}",
                state.ws_id, state.container_name, error
            );
        }

        docker
            .remove_container(
                &state.container_name,
                Some(RemoveContainerOptions {
                    force: true,
                    v: true,
                    link: false,
                }),
            )
            .await
            .map_err(|error| RuntimeError::Docker(format!("remove container: {error}")))?;
        Ok(())
    }

    pub(crate) async fn remove_container_best_effort(&self, container_name: &str) {
        let Some(docker) = self.docker.as_ref() else {
            return;
        };
        if let Err(error) = docker
            .remove_container(
                container_name,
                Some(RemoveContainerOptions {
                    force: true,
                    v: true,
                    link: false,
                }),
            )
            .await
        {
            warn!(
                "sandbox cleanup failed: container={} error={}",
                container_name, error
            );
        }
    }
}
