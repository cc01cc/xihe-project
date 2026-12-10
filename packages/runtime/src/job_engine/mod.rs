//! Windows Process Job engine (PLAN-0393).
//!
//! Backend-neutral job ownership: every job runs inside its own Windows Job
//! Object (kill-on-close), output is captured into bounded files under the
//! Runtime state dir, and timeout / cancel / cleanup report explicit results.
//!
//! Contract: `plans/PLAN-0393-XH-windows-process-job-engine/spec/windows-process-job-engine.md`.
//! The engine returns PLAN-0390 types directly and never invents synonyms.
//!
//! The only `unsafe` code lives in the `sys` submodule.

#[cfg(windows)]
#[path = "win.rs"]
mod sys;
#[cfg(not(windows))]
#[path = "stub.rs"]
mod sys;

#[cfg(test)]
use std::collections::BTreeMap;
use std::collections::HashMap;
#[cfg(test)]
use std::fs::File;
use std::fs;
use std::io::Write;
use std::path::{Path, PathBuf};
use std::process::{Child, Stdio};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime};

#[cfg(test)]
use crate::process_guard::FilesystemPolicy;

mod output;
mod process;
mod types;

pub use types::*;
#[cfg(test)]
use output::pump_stream;
use output::{iso8601, read_output_file};
#[cfg(test)]
use process::{is_transient_spawn_error, path_is_within, process_creation_message, spawn_with_retry};
use process::{
    build_command, reap_child, sanitize_job_id, spawn_pump, spawn_sdk_watcher,
    spawn_with_bounded_retry, spawn_watcher, terminate_and_confirm, validate_cwd,
};

const CANCEL_POLL_INTERVAL: Duration = Duration::from_millis(25);

const CLEANUP_NOT_STARTED: &str = "not_started";

/// Bounded retry schedule for transient process-creation failures: at most two
/// retries, 100 ms then 300 ms. There is deliberately no unbounded loop.
const SPAWN_RETRY_DELAYS_MS: [u64; 2] = [100, 300];

/// Win32 codes that mean "the host is momentarily out of memory / resources"
/// rather than "this launch is invalid":
/// `8` = `ERROR_NOT_ENOUGH_MEMORY`, `14` = `ERROR_OUTOFMEMORY`,
/// `232` = `ERROR_NO_DATA` (the `0x800700E8` code seen from CreateProcess under
/// load, task-828) and `1450` = `ERROR_NO_SYSTEM_RESOURCES`.
const TRANSIENT_SPAWN_ERROR_CODES: [i32; 4] = [8, 14, 232, 1450];


#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(super) enum CleanupState {
    #[cfg_attr(not(windows), allow(dead_code))]
    NotStarted,
    Running,
    Completed,
    Failed,
}

impl CleanupState {
    fn as_str(self) -> &'static str {
        match self {
            Self::NotStarted => CLEANUP_NOT_STARTED,
            Self::Running => "running",
            Self::Completed => "completed",
            Self::Failed => "failed",
        }
    }
}

#[derive(Debug)]
pub(super) struct JobState {
    status: JobStatus,
    exit_code: Option<i32>,
    started_at: SystemTime,
    finished_at: Option<SystemTime>,
    cleanup: CleanupState,
}

struct OutputPaths {
    dir: PathBuf,
    stdout: PathBuf,
    stderr: PathBuf,
}

impl OutputPaths {
    fn for_job(root: &Path, job_id: &str) -> Self {
        let dir = root.join(sanitize_job_id(job_id));
        Self {
            stdout: dir.join("stdout.log"),
            stderr: dir.join("stderr.log"),
            dir,
        }
    }

    fn for_stream(&self, stream: OutputStream) -> &Path {
        match stream {
            OutputStream::Stdout => &self.stdout,
            OutputStream::Stderr => &self.stderr,
        }
    }
}
pub(super) struct OutputCounters {
    bytes: AtomicU64,
    truncated: AtomicBool,
    /// BL-372: per-job capture cap. Defaults to [`STREAM_CAP_BYTES`]; the file
    /// worker raises it so a large but bounded response survives capture.
    cap_bytes: u64,
}

impl Default for OutputCounters {
    fn default() -> Self {
        Self::with_cap(STREAM_CAP_BYTES)
    }
}

impl OutputCounters {
    fn with_cap(cap_bytes: u64) -> Self {
        Self {
            bytes: AtomicU64::new(0),
            truncated: AtomicBool::new(false),
            cap_bytes,
        }
    }
}

pub(super) struct JobEntry {
    pub(super) job_id: String,
    /// PLAN-0379 T3.5: owning workspace, recorded at start so a mode switch can
    /// terminate every execution that was started under the previous mode.
    workspace_id: Option<String>,
    handle: JobHandle,
    job_object: Arc<sys::JobObject>,
    pub(super) child: Mutex<Option<Child>>,
    /// D-1985: `windows-mxc` runs in-process; this handle owns the live SDK
    /// process so cancel/timeout terminate the real process rather than only
    /// abandoning a wait result.
    #[cfg(windows)]
    pub(super) sdk: Mutex<Option<SdkExecution>>,
    pub(super) state: Mutex<JobState>,
    outputs: OutputPaths,
    stdout: OutputCounters,
    stderr: OutputCounters,
    pub(super) cancel_requested: AtomicBool,
}

#[cfg(windows)]
pub(super) struct SdkExecution {
    process: crate::mxc_sdk::MxcJobProcess,
}

impl JobEntry {
    fn snapshot(&self) -> JobSnapshot {
        let state = self.state.lock().expect("job state poisoned");
        let stdout_bytes = self.stdout.bytes.load(Ordering::Relaxed);
        let stderr_bytes = self.stderr.bytes.load(Ordering::Relaxed);
        let truncated = self.stdout.truncated.load(Ordering::Relaxed)
            || self.stderr.truncated.load(Ordering::Relaxed);
        JobSnapshot {
            status: state.status,
            exit_code: state.exit_code,
            started_at: Some(iso8601(state.started_at)),
            finished_at: state.finished_at.map(iso8601),
            stdout_bytes,
            stderr_bytes,
            truncated,
            cleanup_status: state.cleanup.as_str().to_string(),
        }
    }

    /// Records a terminal state; the first terminal write wins so cancel and
    /// timeout cannot be overwritten by the exit watcher.
    fn finish(&self, status: JobStatus, exit_code: Option<i32>) {
        let mut state = self.state.lock().expect("job state poisoned");
        if state.status.is_terminal() {
            if state.exit_code.is_none() {
                state.exit_code = exit_code;
            }
            return;
        }
        state.status = status;
        if exit_code.is_some() {
            state.exit_code = exit_code;
        }
        state.finished_at = Some(SystemTime::now());
    }
}

/// The engine owns every job handle of one Runtime process.
pub struct JobEngine {
    boot_id: String,
    output_root: PathBuf,
    jobs: Mutex<HashMap<String, Arc<JobEntry>>>,
}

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

    /// PLAN-0391: backend-agnostic active-job probe for one workspace.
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

    fn get_entry(&self, job_id: &str) -> Option<Arc<JobEntry>> {
        self.jobs
            .lock()
            .expect("job table poisoned")
            .get(job_id)
            .cloned()
    }

    /// Starts a job. Re-starts with the same `job_id` are idempotent and return
    /// the existing handle (decision #20).
    pub fn start(&self, job_id: &str, plan: LaunchPlan) -> Result<JobHandle, JobEngineError> {
        self.start_in_workspace_with_stdin(None, job_id, plan, None)
    }

    /// PLAN-0379 T3.5: like [`Self::start`], but records the owning workspace so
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

    /// BL-372: like [`Self::start_in_workspace_with_stdin`] but with an explicit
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

    /// PLAN-0379 T3.5: cancel and clean every job started by one workspace.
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
                "PLAN-0393: cancel went through the recorded taskkill fallback"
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
                        "PLAN-0393: failed to remove orphan job output dir"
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

    fn cleanup_entry(&self, job_id: &str, entry: &Arc<JobEntry>) -> CleanupResult {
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
                    "PLAN-0393: job output directory removal failed"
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
    fn start_windows(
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
    fn start_mxc_sdk(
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

fn reject_reserved_service_env<'a>(
    keys: impl Iterator<Item = &'a str>,
) -> Result<(), JobEngineError> {
    for key in keys {
        if crate::security_defaults::is_reserved_service_secret_key(key) {
            return Err(JobEngineError::PolicyDenied(format!(
                "internal service credential is not allowed in a child environment: {key}"
            )));
        }
    }
    Ok(())
}

#[cfg_attr(not(windows), allow(dead_code))]
fn harden_mxc_policy_env(policy_json: &str) -> Result<String, JobEngineError> {
    let mut policy: serde_json::Value = serde_json::from_str(policy_json)
        .map_err(|error| JobEngineError::PolicyDenied(format!("malformed MXC policy: {error}")))?;
    let process = policy
        .get_mut("process")
        .and_then(serde_json::Value::as_object_mut)
        .ok_or_else(|| {
            JobEngineError::PolicyDenied("MXC policy has no process object".to_string())
        })?;
    if let Some(entries) = process.get("env").and_then(serde_json::Value::as_array) {
        for entry in entries {
            let key = entry
                .as_str()
                .and_then(|value| value.split_once('=').map(|(key, _)| key))
                .ok_or_else(|| {
                    JobEngineError::PolicyDenied("MXC policy env entry is malformed".to_string())
                })?;
            reject_reserved_service_env(std::iter::once(key))?;
        }
    } else {
        let env = crate::process_guard::resolve_mxc_env(&Default::default(), true)
            .map_err(|error| JobEngineError::PolicyDenied(error.code().to_string()))?;
        process.insert(
            "env".to_string(),
            serde_json::Value::Array(
                env.into_iter()
                    .map(|(key, value)| serde_json::Value::String(format!("{key}={value}")))
                    .collect(),
            ),
        );
    }
    serde_json::to_string(&policy)
        .map_err(|error| JobEngineError::PolicyDenied(format!("MXC policy serialization: {error}")))
}

impl Drop for JobEngine {
    fn drop(&mut self) {
        let _ = self.shutdown_all();
    }
}

#[cfg(windows)]

#[cfg(test)]
mod tests;

