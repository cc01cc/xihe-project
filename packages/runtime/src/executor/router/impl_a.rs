use super::*;

impl WorkspaceExecutionRouter {
    pub(crate) async fn execute_mxc_file_operation(
        &self,
        workspace_id: &str,
        primary_path: &str,
        root_id: &str,
        operation: &str,
        mut payload: Value,
        binary: Option<&[u8]>,
    ) -> Result<Value> {
        // An MXC file-worker launch must always derive its grant from the same
        // spec as the boundary check. Primary-root requests included: skipping
        // the fetch there would leave the plan with no isolation and let the
        // workspace-wide write grant reappear under `scoped`.
        let roots = self.ensurer.declared_roots(workspace_id).await?;
        let root_paths = roots.paths();
        let boundary = fs::select_root_boundary(&root_paths, root_id)?;
        let target_path = boundary.host_path.to_string_lossy().into_owned();
        payload["rootId"] = Value::String(root_id.to_string());
        preflight_file_operation(&target_path, operation, &payload)?;
        let request_id = crate::request_id::current();
        let capability = crate::process_guard::probe_direct_attach(
            crate::process_guard::DirectAttachProbeRequest {
                storage_mode: "direct_attach".to_string(),
                host_path: primary_path.to_string(),
                execution_mode: "windows-mxc".to_string(),
            },
        )
        .await?;
        if !capability.available {
            return Err(RuntimeError::Unsupported {
                capability: "windows-mxc-file-worker".to_string(),
                reason: capability
                    .reason
                    .unwrap_or_else(|| "CAPABILITY_UNAVAILABLE".to_string()),
            });
        }
        let frame = if let Some(data) = binary {
            file_worker::encode_binary_request(
                payload.get("path").and_then(Value::as_str).unwrap_or(""),
                Some(root_id),
                data,
                Some(&request_id),
            )?
        } else {
            let request = OperationRequest {
                operation: operation.to_string(),
                payload,
                request_id: Some(request_id),
            };
            let mut frame = serde_json::to_vec(&request).map_err(|error| {
                RuntimeError::InvalidPath(format!("serialize file worker request: {error}"))
            })?;
            frame.push(b'\n');
            frame
        };
        let worker = std::env::current_exe()
            .map_err(|error| RuntimeError::Command(format!("resolve file worker: {error}")))?;
        let job_id = format!("file-worker-{workspace_id}-{}", uuid::Uuid::new_v4());
        let plan = crate::job_mxc_adapter::build_mxc_job_with_roots(
            crate::job_mxc_adapter::MxcJobRequest {
                workspace_path: primary_path.to_string(),
                command: worker.to_string_lossy().into_owned(),
                args: vec![
                    "--file-worker".to_string(),
                    "--workspace".to_string(),
                    primary_path.to_string(),
                ],
                cwd: Some(target_path),
                env: std::collections::BTreeMap::new(),
                timeout_secs: 30,
                narrowing: crate::call_scope::Narrowing::TargetPath,
            },
            &roots,
            &self.job_engine.output_dir(&job_id),
        )
        .map_err(job_engine_error)?;
        self.job_engine
            .start_in_workspace_with_stdin_capped(
                Some(workspace_id),
                &job_id,
                plan,
                Some(frame),
                FILE_WORKER_CAPTURE_CAP,
            )
            .map_err(job_engine_error)?;

        let deadline = std::time::Instant::now() + Duration::from_secs(35);
        let snapshot = loop {
            let snapshot = self
                .job_engine
                .snapshot(&job_id)
                .map_err(job_engine_error)?;
            if snapshot.status.is_terminal() {
                break snapshot;
            }
            if std::time::Instant::now() >= deadline {
                let _ = self.job_engine.cancel(&job_id);
                let _ = self.job_engine.cleanup(&job_id);
                return Err(RuntimeError::ProcessTimeout {
                    detail: "file worker exceeded 30s".to_string(),
                });
            }
            tokio::time::sleep(Duration::from_millis(20)).await;
        };
        let output = read_file_worker_stdout(&self.job_engine, &job_id)?;
        let cleanup = self.job_engine.cleanup(&job_id).map_err(job_engine_error)?;
        if cleanup.outcome != crate::job_engine::CleanupOutcome::Completed {
            return Err(RuntimeError::Command(
                cleanup
                    .reason
                    .unwrap_or_else(|| "file worker cleanup failed".to_string()),
            ));
        }
        let response: OperationResponse = output
            .lines()
            .rfind(|line| !line.trim().is_empty())
            .ok_or_else(|| RuntimeError::Command("file worker returned no response".to_string()))
            .and_then(|line| {
                serde_json::from_str(line).map_err(|error| {
                    RuntimeError::Command(format!("parse file worker response: {error}"))
                })
            })?;
        if response.ok {
            if snapshot.status == crate::job_engine::JobStatus::Succeeded {
                Ok(response.result)
            } else {
                Err(RuntimeError::Command(format!(
                    "file worker exited with {:?}",
                    snapshot.status
                )))
            }
        } else {
            let code = response
                .error_code
                .unwrap_or_else(|| "EXEC_FAILED".to_string());
            let message = response
                .error
                .map(|error| error.message)
                .unwrap_or_else(|| "file worker failed".to_string());
            Err(Self::map_sandbox_error(&code, message))
        }
    }

    pub fn new(
        ensurer: Arc<WorkspaceEnsurer>,
        manager: Arc<Mutex<WorkspaceManager>>,
        registry: Arc<WorkspaceRegistry>,
        job_engine: Arc<crate::job_engine::JobEngine>,
    ) -> Self {
        let docker = Docker::connect_with_local_defaults()
            .unwrap_or_else(|e| panic!("failed to connect Docker for executor router: {e}"));
        Self {
            ensurer,
            manager,
            registry,
            in_flight: Arc::new(InFlightExecutions::new()),
            docker,
            job_engine,
            mode_by_workspace: Arc::new(StdMutex::new(HashMap::new())),
        }
    }

    /// In-flight execution registry; cancel requests address executions
    /// through their canonical `toolCallId`.
    pub fn in_flight(&self) -> Arc<InFlightExecutions> {
        self.in_flight.clone()
    }

    /// Last materialized execution mode of this workspace
    /// in this Runtime lifetime (`None` = never materialized here → facts
    /// report `null` fields and CP maps them to `env_status=unknown`).
    pub fn execution_mode(&self, workspace_id: &str) -> Option<String> {
        self.mode_by_workspace
            .lock()
            .expect("mode map poisoned")
            .get(workspace_id)
            .cloned()
    }

    /// Materialize the workspace and return its current execution mode.
    ///
    /// `execution_mode` is intentionally a last-materialized fact; tools that
    /// need a live backend decision (the PTY face) must use this instead so the
    /// first tool call does not report a false `UNSUPPORTED`.
    pub async fn materialized_execution_mode(&self, workspace_id: &str) -> Result<String> {
        Ok(self.ensure(workspace_id).await?.execution_mode)
    }

    /// 追偿未确认终止；返回需要回调 CP 的迟到终止列表。
    pub async fn retry_unconfirmed_terminations(&self) -> Vec<LateTermination> {
        self.in_flight.retry_unconfirmed(&self.docker).await
    }
}
