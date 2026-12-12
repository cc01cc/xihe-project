use super::*;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum CleanupState {
    #[cfg_attr(not(windows), allow(dead_code))]
    NotStarted,
    Running,
    Completed,
    Failed,
}

impl CleanupState {
    pub(crate) fn as_str(self) -> &'static str {
        match self {
            Self::NotStarted => CLEANUP_NOT_STARTED,
            Self::Running => "running",
            Self::Completed => "completed",
            Self::Failed => "failed",
        }
    }
}

#[derive(Debug)]
pub(crate) struct JobState {
    pub(crate) status: JobStatus,
    pub(crate) exit_code: Option<i32>,
    pub(crate) started_at: SystemTime,
    pub(crate) finished_at: Option<SystemTime>,
    pub(crate) cleanup: CleanupState,
}

pub(crate) struct OutputPaths {
    pub(crate) dir: PathBuf,
    pub(crate) stdout: PathBuf,
    pub(crate) stderr: PathBuf,
}

impl OutputPaths {
    pub(crate) fn for_job(root: &Path, job_id: &str) -> Self {
        let dir = root.join(sanitize_job_id(job_id));
        Self {
            stdout: dir.join("stdout.log"),
            stderr: dir.join("stderr.log"),
            dir,
        }
    }

    pub(crate) fn for_stream(&self, stream: OutputStream) -> &Path {
        match stream {
            OutputStream::Stdout => &self.stdout,
            OutputStream::Stderr => &self.stderr,
        }
    }
}

pub(crate) struct OutputCounters {
    pub(crate) bytes: AtomicU64,
    pub(crate) truncated: AtomicBool,
    /// Per-job capture cap. Defaults to [`STREAM_CAP_BYTES`]; the file worker
    /// raises it so a large but bounded response survives capture.
    pub(crate) cap_bytes: u64,
}

impl Default for OutputCounters {
    fn default() -> Self {
        Self::with_cap(STREAM_CAP_BYTES)
    }
}

impl OutputCounters {
    pub(crate) fn with_cap(cap_bytes: u64) -> Self {
        Self {
            bytes: AtomicU64::new(0),
            truncated: AtomicBool::new(false),
            cap_bytes,
        }
    }
}

pub(crate) struct JobEntry {
    pub(crate) job_id: String,
    /// Owning workspace, recorded at start so a mode switch can terminate every
    /// execution that was started under the previous mode.
    pub(crate) workspace_id: Option<String>,
    pub(crate) handle: JobHandle,
    pub(crate) job_object: Arc<sys::JobObject>,
    pub(crate) child: Mutex<Option<Child>>,
    /// `windows-mxc` runs in-process; this handle owns the live SDK process so
    /// cancel/timeout terminate the real process rather than only abandoning a
    /// wait result.
    #[cfg(windows)]
    pub(crate) sdk: Mutex<Option<SdkExecution>>,
    pub(crate) state: Mutex<JobState>,
    pub(crate) outputs: OutputPaths,
    pub(crate) stdout: OutputCounters,
    pub(crate) stderr: OutputCounters,
    pub(crate) cancel_requested: AtomicBool,
}

#[cfg(windows)]
pub(crate) struct SdkExecution {
    pub(crate) process: crate::mxc_sdk::MxcJobProcess,
}

impl JobEntry {
    pub(crate) fn snapshot(&self) -> JobSnapshot {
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
    pub(crate) fn finish(&self, status: JobStatus, exit_code: Option<i32>) {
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
    pub(crate) boot_id: String,
    pub(crate) output_root: PathBuf,
    pub(crate) jobs: Mutex<HashMap<String, Arc<JobEntry>>>,
}
