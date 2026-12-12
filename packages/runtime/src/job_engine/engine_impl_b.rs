use super::*;

impl JobEngine {
    /// Reclaims one job: terminates it when needed, then removes its output
    /// directory and registry entry.
    pub fn cleanup(&self, job_id: &str) -> Result<CleanupResult, JobEngineError> {
        let entry = self.get_entry(job_id).ok_or(JobEngineError::NotFound)?;
        Ok(self.cleanup_entry(job_id, &entry))
    }

    /// Removes terminal jobs whose output outlived [`OUTPUT_TTL`].
    pub fn reap_expired(&self) -> usize {
        let expired: Vec<String> = self
            .jobs
            .lock()
            .expect("job table poisoned")
            .iter()
            .filter_map(|(job_id, entry)| {
                let state = entry.state.lock().expect("job state poisoned");
                let finished = state.finished_at?;
                if !state.status.is_terminal() {
                    return None;
                }
                match SystemTime::now().duration_since(finished) {
                    Ok(age) if age >= OUTPUT_TTL => Some(job_id.clone()),
                    _ => None,
                }
            })
            .collect();
        let mut reclaimed = 0;
        for job_id in expired {
            if let Some(entry) = self.get_entry(&job_id)
                && let CleanupOutcome::Completed = self.cleanup_entry(&job_id, &entry).outcome
            {
                reclaimed += 1;
            }
        }
        reclaimed
    }

    /// Startup hygiene: removes output directories that no live handle owns
    /// (the previous Runtime process is gone, so they are unreachable).
    pub fn reap_orphan_output_dirs(&self) -> usize {
        let known: Vec<String> = self
            .jobs
            .lock()
            .expect("job table poisoned")
            .keys()
            .map(|job_id| sanitize_job_id(job_id))
            .collect();
        let mut removed = 0;
        let Ok(entries) = fs::read_dir(&self.output_root) else {
            return 0;
        };
        for entry in entries.flatten() {
            let name = entry.file_name().to_string_lossy().to_string();
            if known.contains(&name) {
                continue;
            }
            if entry.path().is_dir() {
                match fs::remove_dir_all(entry.path()) {
                    Ok(()) => removed += 1,
                    Err(error) => tracing::warn!(
                        job_output_dir = %entry.path().display(),
                        error = %error,
                        "failed to remove orphan job output dir"
                    ),
                }
            }
        }
        removed
    }

    /// Terminates every job still owned by this engine (Runtime shutdown).
    pub fn shutdown_all(&self) -> usize {
        let entries: Vec<Arc<JobEntry>> = self
            .jobs
            .lock()
            .expect("job table poisoned")
            .values()
            .cloned()
            .collect();
        for entry in &entries {
            entry.cancel_requested.store(true, Ordering::SeqCst);
            let _ = terminate_and_confirm(entry);
            reap_child(entry);
        }
        entries.len()
    }

    pub(crate) fn cleanup_entry(&self, job_id: &str, entry: &Arc<JobEntry>) -> CleanupResult {
        {
            let mut state = entry.state.lock().expect("job state poisoned");
            state.cleanup = CleanupState::Running;
        }
        let mut reclaimed = 0;
        if !entry.snapshot().status.is_terminal() {
            entry.cancel_requested.store(true, Ordering::SeqCst);
            let report = terminate_and_confirm(entry);
            reclaimed = report.reclaimed;
            if !report.confirmed {
                let mut state = entry.state.lock().expect("job state poisoned");
                state.cleanup = CleanupState::Failed;
                return CleanupResult {
                    outcome: CleanupOutcome::Failed,
                    reason: Some("process tree termination was not confirmed".to_string()),
                    processes: reclaimed,
                };
            }
            entry.finish(JobStatus::Cancelled, None);
            reap_child(entry);
        }
        let removal = if entry.outputs.dir.exists() {
            fs::remove_dir_all(&entry.outputs.dir)
        } else {
            Ok(())
        };
        match removal {
            Ok(()) => {
                {
                    let mut state = entry.state.lock().expect("job state poisoned");
                    state.cleanup = CleanupState::Completed;
                }
                self.jobs.lock().expect("job table poisoned").remove(job_id);
                CleanupResult {
                    outcome: CleanupOutcome::Completed,
                    reason: None,
                    processes: reclaimed,
                }
            }
            Err(error) => {
                tracing::warn!(
                    job_id = %job_id,
                    error = %error,
                    "job output directory removal failed"
                );
                let mut state = entry.state.lock().expect("job state poisoned");
                state.cleanup = CleanupState::Failed;
                CleanupResult {
                    outcome: CleanupOutcome::Failed,
                    reason: Some(format!("output removal failed: {error}")),
                    processes: reclaimed,
                }
            }
        }
    }

    #[cfg(windows)]
    pub(crate) fn start_windows(
        &self,
        workspace_id: Option<&str>,
        job_id: &str,
        plan: LaunchPlan,
        stdin: Option<Vec<u8>>,
        capture_cap: u64,
    ) -> Result<JobHandle, JobEngineError> {
        if plan.mxc_sdk.is_some() {
            reject_reserved_service_env(plan.env.keys().map(String::as_str))?;
            return self.start_mxc_sdk(workspace_id, job_id, plan, stdin, capture_cap);
        }
        use std::os::windows::io::AsRawHandle;

        // Ordering contract: InvalidPath first (unchanged behaviour for a bad cwd),
        // then the host policy artifact. See job_policy::enforce docs.
        let cwd = validate_cwd(&plan)?;
        let host_policy = crate::job_policy::enforce(&plan)?;
        reject_reserved_service_env(plan.env.keys().map(String::as_str))?;
        let mut command = build_command(&plan);
        command.current_dir(&cwd);
        match &host_policy {
            // windows-host: never inherit the parent environment. The child gets
            // the plugin-runner system allowlist plus the artifact-sanctioned keys.
            Some(policy) => {
                command
                    .env_clear()
                    .envs(crate::job_policy::child_env(policy, &plan.env));
            }
            // windows-mxc keeps the inherited environment on purpose: wxc-exec
            // needs PATH/SYSTEMROOT and its plan.env is empty by construction.
            None => {
                command.envs(&plan.env);
            }
        }
        command
            .stdin(if stdin.is_some() {
                Stdio::piped()
            } else {
                Stdio::null()
            })
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());
        {
            use std::os::windows::process::CommandExt;
            command.creation_flags(sys::JOB_CREATION_FLAGS);
        }
        let mut child = spawn_with_bounded_retry(&mut command)?;

        let job_object = match sys::JobObject::create_kill_on_close() {
            Ok(job) => Arc::new(job),
            Err(error) => {
                let _ = child.kill();
                return Err(JobEngineError::Unavailable(format!(
                    "job object creation failed (os error {error})"
                )));
            }
        };
        if let Err(error) = job_object.assign(child.as_raw_handle()) {
            let _ = child.kill();
            return Err(JobEngineError::Unavailable(format!(
                "assign to job object failed (os error {error}); refusing to run outside the job"
            )));
        }
        let pid = child.id();
        if let Err(error) = sys::resume_main_thread(pid) {
            let _ = job_object.terminate(1);
            let _ = child.kill();
            return Err(JobEngineError::Unavailable(format!(
                "resume failed (os error {error})"
            )));
        }

        if let Some(bytes) = stdin {
            let Some(mut pipe) = child.stdin.take() else {
                let _ = job_object.terminate(1);
                let _ = child.kill();
                return Err(JobEngineError::Unavailable(
                    "file worker stdin pipe was not created".to_string(),
                ));
            };
            if let Err(error) = pipe.write_all(&bytes) {
                let _ = job_object.terminate(1);
                let _ = child.kill();
                return Err(JobEngineError::Unavailable(format!(
                    "file worker stdin write failed: {error}"
                )));
            }
        }

        let outputs = OutputPaths::for_job(&self.output_root, job_id);
        if let Err(error) = fs::create_dir_all(&outputs.dir) {
            let _ = job_object.terminate(1);
            let _ = child.kill();
            return Err(JobEngineError::Unavailable(format!(
                "job output dir creation failed: {error}"
            )));
        }

        let entry = Arc::new(JobEntry {
            job_id: job_id.to_string(),
            workspace_id: workspace_id.map(|value| value.to_string()),
            handle: JobHandle {
                opaque_handle_id: uuid::Uuid::new_v4().to_string(),
                backend_kind: plan.backend_kind.clone(),
                backend_revision: plan.backend_revision.clone(),
                runtime_boot_id: self.boot_id.clone(),
                job_id: job_id.to_string(),
                started_at: iso8601(SystemTime::now()),
            },
            job_object: Arc::clone(&job_object),
            child: Mutex::new(Some(child)),
            #[cfg(windows)]
            sdk: Mutex::new(None),
            state: Mutex::new(JobState {
                status: JobStatus::Running,
                exit_code: None,
                started_at: SystemTime::now(),
                finished_at: None,
                cleanup: CleanupState::NotStarted,
            }),
            outputs,
            stdout: OutputCounters::with_cap(capture_cap),
            stderr: OutputCounters::default(),
            cancel_requested: AtomicBool::new(false),
        });

        if let Some(stdout) = entry
            .child
            .lock()
            .expect("job child poisoned")
            .as_mut()
            .and_then(|child| child.stdout.take())
        {
            spawn_pump(
                stdout,
                entry.outputs.stdout.clone(),
                Arc::clone(&entry),
                OutputStream::Stdout,
            );
        }
        if let Some(stderr) = entry
            .child
            .lock()
            .expect("job child poisoned")
            .as_mut()
            .and_then(|child| child.stderr.take())
        {
            spawn_pump(
                stderr,
                entry.outputs.stderr.clone(),
                Arc::clone(&entry),
                OutputStream::Stderr,
            );
        }

        self.jobs
            .lock()
            .expect("job table poisoned")
            .insert(job_id.to_string(), Arc::clone(&entry));
        spawn_watcher(Arc::clone(&entry), plan.timeout_ms);
        Ok(entry.handle.clone())
    }

    #[cfg(windows)]
    pub(crate) fn start_mxc_sdk(
        &self,
        workspace_id: Option<&str>,
        job_id: &str,
        plan: LaunchPlan,
        stdin: Option<Vec<u8>>,
        capture_cap: u64,
    ) -> Result<JobHandle, JobEngineError> {
        let cwd = validate_cwd(&plan)?;
        let _ = cwd;
        let artifact = plan.policy_artifact.as_deref().ok_or_else(|| {
            JobEngineError::PolicyDenied("MXC SDK policy artifact missing".to_string())
        })?;
        let policy_json = crate::mxc_sdk::read_policy_artifact(artifact)
            .map_err(|error| JobEngineError::PolicyDenied(error.to_string()))?;
        let policy_json = harden_mxc_policy_env(&policy_json)?;
        let policy_json = crate::mxc_sdk::policy_for_sdk(&policy_json)
            .map_err(|error| JobEngineError::PolicyDenied(error.to_string()))?;
        let (process, streams) =
            crate::mxc_sdk::MxcJobProcess::spawn(&policy_json).map_err(|error| {
                match error.code {
                    crate::mxc_sdk::SDK_UNSUPPORTED_CODE => {
                        JobEngineError::Unsupported(error.to_string())
                    }
                    _ => JobEngineError::Unavailable(error.to_string()),
                }
            })?;
        if let Some(bytes) = stdin {
            let Some(mut pipe) = streams.stdin else {
                let _ = process.kill();
                return Err(JobEngineError::Unavailable(
                    "file worker stdin pipe was not created".to_string(),
                ));
            };
            if let Err(error) = pipe.write_all(&bytes).and_then(|()| pipe.flush()) {
                let _ = process.kill();
                return Err(JobEngineError::Unavailable(format!(
                    "file worker stdin write failed: {error}"
                )));
            }
        }
        let outputs = OutputPaths::for_job(&self.output_root, job_id);
        fs::create_dir_all(&outputs.dir).map_err(|error| {
            let _ = process.kill();
            JobEngineError::Unavailable(format!("job output dir creation failed: {error}"))
        })?;
        let job_object = Arc::new(sys::JobObject::create_kill_on_close().map_err(|error| {
            JobEngineError::Unavailable(format!("job object creation failed (os error {error})"))
        })?);
        let entry = Arc::new(JobEntry {
            job_id: job_id.to_string(),
            workspace_id: workspace_id.map(|value| value.to_string()),
            handle: JobHandle {
                opaque_handle_id: uuid::Uuid::new_v4().to_string(),
                backend_kind: plan.backend_kind.clone(),
                backend_revision: plan.backend_revision.clone(),
                runtime_boot_id: self.boot_id.clone(),
                job_id: job_id.to_string(),
                started_at: iso8601(SystemTime::now()),
            },
            job_object: Arc::clone(&job_object),
            child: Mutex::new(None),
            #[cfg(windows)]
            sdk: Mutex::new(Some(SdkExecution { process })),
            state: Mutex::new(JobState {
                status: JobStatus::Running,
                exit_code: None,
                started_at: SystemTime::now(),
                finished_at: None,
                cleanup: CleanupState::NotStarted,
            }),
            outputs,
            stdout: OutputCounters::with_cap(capture_cap),
            stderr: OutputCounters::default(),
            cancel_requested: AtomicBool::new(false),
        });
        self.jobs
            .lock()
            .expect("job table poisoned")
            .insert(job_id.to_string(), Arc::clone(&entry));
        if let Some(stdout) = streams.stdout {
            spawn_pump(
                stdout,
                entry.outputs.stdout.clone(),
                Arc::clone(&entry),
                OutputStream::Stdout,
            );
        }
        if let Some(stderr) = streams.stderr {
            spawn_pump(
                stderr,
                entry.outputs.stderr.clone(),
                Arc::clone(&entry),
                OutputStream::Stderr,
            );
        }
        spawn_sdk_watcher(Arc::clone(&entry), plan.timeout_ms);
        Ok(entry.handle.clone())
    }
}
