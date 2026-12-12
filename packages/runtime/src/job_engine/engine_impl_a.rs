use super::*;

impl JobEngine {
    pub fn new(boot_id: impl Into<String>, output_root: PathBuf) -> Self {
        Self {
            boot_id: boot_id.into(),
            output_root,
            jobs: Mutex::new(HashMap::new()),
        }
    }

    pub fn boot_id(&self) -> &str {
        &self.boot_id
    }

    pub fn output_root(&self) -> &Path {
        &self.output_root
    }

    pub fn active_count(&self) -> usize {
        self.jobs.lock().expect("job table poisoned").len()
    }

    /// Backend-agnostic active-job probe for one workspace.
    ///
    /// The engine records the owning workspace at start for every backend, so
    /// this works for host/MXC where the Docker `exec` path does not exist.
    /// Returned ids are non-terminal jobs still tracked by this Runtime process.
    pub fn running_job_ids_for_workspace(&self, workspace_id: &str) -> Vec<String> {
        self.jobs
            .lock()
            .expect("job table poisoned")
            .iter()
            .filter(|(_, entry)| entry.workspace_id.as_deref() == Some(workspace_id))
            .filter(|(_, entry)| {
                let state = entry.state.lock().expect("job state poisoned");
                !state.status.is_terminal()
            })
            .map(|(job_id, _)| job_id.clone())
            .collect()
    }

    pub(crate) fn get_entry(&self, job_id: &str) -> Option<Arc<JobEntry>> {
        self.jobs
            .lock()
            .expect("job table poisoned")
            .get(job_id)
            .cloned()
    }

    /// Starts a job. Re-starts with the same `job_id` are idempotent and return
    /// the existing handle.
    pub fn start(&self, job_id: &str, plan: LaunchPlan) -> Result<JobHandle, JobEngineError> {
        self.start_in_workspace_with_stdin(None, job_id, plan, None)
    }

    /// Like [`Self::start`], but records the owning workspace so
    /// [`Self::terminate_workspace`] can end everything a previous execution
    /// mode left behind.
    pub fn start_in_workspace(
        &self,
        workspace_id: Option<&str>,
        job_id: &str,
        plan: LaunchPlan,
    ) -> Result<JobHandle, JobEngineError> {
        self.start_in_workspace_with_stdin(workspace_id, job_id, plan, None)
    }

    /// Starts one job and writes a bounded one-shot stdin frame after the
    /// suspended process has been assigned to its Job Object.
    pub fn start_in_workspace_with_stdin(
        &self,
        workspace_id: Option<&str>,
        job_id: &str,
        plan: LaunchPlan,
        stdin: Option<Vec<u8>>,
    ) -> Result<JobHandle, JobEngineError> {
        self.start_in_workspace_with_stdin_capped(
            workspace_id,
            job_id,
            plan,
            stdin,
            STREAM_CAP_BYTES,
        )
    }

    /// Like [`Self::start_in_workspace_with_stdin`] but with an explicit
    /// capture cap. The file worker needs a larger budget than the 1 MiB default
    /// because its whole stdout *is* the JSON response; without this the capture
    /// layer (`pump_stream`) drains everything past the cap and the caller can
    /// only ever parse a truncated line.
    ///
    /// Callers that do not need more headroom keep the default by calling
    /// [`Self::start_in_workspace_with_stdin`], so ordinary jobs are unchanged.
    pub fn start_in_workspace_with_stdin_capped(
        &self,
        workspace_id: Option<&str>,
        job_id: &str,
        plan: LaunchPlan,
        stdin: Option<Vec<u8>>,
        capture_cap: u64,
    ) -> Result<JobHandle, JobEngineError> {
        if let Some(existing) = self.get_entry(job_id) {
            return Ok(existing.handle.clone());
        }

        #[cfg(windows)]
        {
            self.start_windows(workspace_id, job_id, plan, stdin, capture_cap)
        }

        #[cfg(not(windows))]
        {
            let _ = (workspace_id, job_id, plan, stdin, capture_cap);
            Err(JobEngineError::Unsupported(
                "windows process job engine requires windows".to_string(),
            ))
        }
    }

    /// Cancel and clean every job started by one workspace.
    /// Terminal jobs are cleaned too, so their handles and output do not outlive
    /// the execution mode they were started under. Returns the number of jobs
    /// addressed.
    pub fn terminate_workspace(&self, workspace_id: &str) -> usize {
        let job_ids: Vec<String> = self
            .jobs
            .lock()
            .expect("job table poisoned")
            .iter()
            .filter(|(_, entry)| entry.workspace_id.as_deref() == Some(workspace_id))
            .map(|(job_id, _)| job_id.clone())
            .collect();
        for job_id in &job_ids {
            if let Err(error) = self.cancel(job_id) {
                tracing::warn!(job_id, code = error.code(), "mode-switch cancel failed");
            }
            if let Err(error) = self.cleanup(job_id) {
                tracing::warn!(job_id, code = error.code(), "mode-switch cleanup failed");
            }
        }
        job_ids.len()
    }

    /// Output directory that this job id maps to. Adapters write backend
    /// artifacts (for example the MXC policy) here so the existing cleanup,
    /// TTL and orphan reaping paths remove them without extra logic.
    pub fn output_dir(&self, job_id: &str) -> PathBuf {
        OutputPaths::for_job(&self.output_root, job_id).dir
    }

    pub fn handle(&self, job_id: &str) -> Result<JobHandle, JobEngineError> {
        self.get_entry(job_id)
            .map(|entry| entry.handle.clone())
            .ok_or(JobEngineError::NotFound)
    }

    /// PIDs still owned by the job object (internal diagnostics; the HTTP layer
    /// must never project these upward).
    pub fn job_pids(&self, job_id: &str) -> Result<Vec<u32>, JobEngineError> {
        let entry = self.get_entry(job_id).ok_or(JobEngineError::NotFound)?;
        entry.job_object.pids().map_err(|error| {
            JobEngineError::Unavailable(format!("job pid query failed (os error {error})"))
        })
    }

    pub fn snapshot(&self, job_id: &str) -> Result<JobSnapshot, JobEngineError> {
        self.get_entry(job_id)
            .map(|entry| entry.snapshot())
            .ok_or(JobEngineError::NotFound)
    }

    /// Bounded, cursor-based output read (`offset` is a byte cursor, `limit`
    /// defaults to 64 KiB and is capped at 1 MiB).
    pub fn read_output(
        &self,
        job_id: &str,
        stream: &str,
        offset: Option<usize>,
        limit: Option<usize>,
    ) -> Result<OutputChunk, JobEngineError> {
        let stream = OutputStream::parse(stream)?;
        let entry = self.get_entry(job_id).ok_or(JobEngineError::NotFound)?;
        read_output_file(entry.outputs.for_stream(stream), stream, offset, limit)
    }

    /// Terminates the job tree and reports whether termination was confirmed.
    pub fn cancel(&self, job_id: &str) -> Result<CancelResult, JobEngineError> {
        let entry = self.get_entry(job_id).ok_or(JobEngineError::NotFound)?;
        let status = entry.snapshot().status;
        if status.is_terminal() {
            return Ok(CancelResult {
                outcome: CancelOutcome::AlreadyTerminal,
                status,
                changed: false,
            });
        }
        entry.cancel_requested.store(true, Ordering::SeqCst);
        let report = terminate_and_confirm(&entry);
        if report.taskkill_fallback {
            tracing::warn!(
                job_id = %job_id,
                confirmed = report.confirmed,
                "cancel went through the recorded taskkill fallback"
            );
        }
        if report.confirmed {
            entry.finish(JobStatus::Cancelled, None);
            reap_child(&entry);
            Ok(CancelResult {
                outcome: CancelOutcome::Cancelled,
                status: JobStatus::Cancelled,
                changed: true,
            })
        } else {
            Ok(CancelResult {
                outcome: CancelOutcome::Unconfirmed,
                status: entry.snapshot().status,
                changed: false,
            })
        }
    }
}
