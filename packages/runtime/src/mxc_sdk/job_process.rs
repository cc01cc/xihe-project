use super::*;

#[cfg(windows)]
pub(crate) fn execution_request(
    execution: &IsolationSessionExecution,
) -> mxc_sdk::v1::ExecutionRequest {
    let mut request = mxc_sdk::v1::ExecutionRequest::new(execution.command_line.clone());
    request.working_directory = execution.cwd.clone();
    request.timeout_ms = execution.timeout_ms;
    request
}

pub(crate) fn ensure_reader_thread(
    result: std::io::Result<std::thread::JoinHandle<()>>,
) -> Result<std::thread::JoinHandle<()>, MxcSdkError> {
    result.map_err(|error| MxcSdkError::transient(format!("PTY reader thread: {error}")))
}

/// Outcome of one in-process MXC execution.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MxcSdkOutput {
    pub exit_code: Option<i32>,
    pub timed_out: bool,
    pub stdout: Vec<u8>,
    pub stderr: Vec<u8>,
    pub warnings: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MxcSdkError {
    pub code: &'static str,
    pub message: String,
}

/// A live in-process MXC process. Callers keep this handle so cancel and
/// timeout can terminate the real process instead of merely abandoning the
/// wait result.
#[cfg(windows)]
pub struct MxcJobProcess {
    pub(crate) process: Arc<Mutex<mxc_sdk::v1::MxcProcess>>,
}

#[cfg(windows)]
impl MxcJobProcess {
    pub fn spawn(policy_json: &str) -> Result<(Self, MxcJobStreams), MxcSdkError> {
        let mut process =
            mxc_sdk::v1::dev::spawn_json(policy_json, Default::default()).map_err(map_sdk_error)?;
        let stdout = process.take_stdout();
        let stderr = process.take_stderr();
        let stdin = process.take_stdin();
        Ok((
            Self {
                process: Arc::new(Mutex::new(process)),
            },
            MxcJobStreams {
                stdout,
                stderr,
                stdin,
            },
        ))
    }

    pub fn wait(&self) -> Result<MxcSdkOutput, MxcSdkError> {
        use mxc_sdk::v1::WaitResult;

        let mut process = self
            .process
            .lock()
            .map_err(|_| MxcSdkError::transient("MXC process lock poisoned"))?;
        let outcome = process
            .wait()
            .map_err(|error| MxcSdkError::transient(format!("MXC wait: {error}")))?;
        let warnings = process.warnings();
        let (exit_code, timed_out) = match outcome {
            WaitResult::Exited(code) => (Some(code), false),
            WaitResult::TimedOut => (None, true),
        };
        Ok(MxcSdkOutput {
            exit_code,
            timed_out,
            stdout: Vec::new(),
            stderr: Vec::new(),
            warnings,
        })
    }

    pub fn kill(&self) -> Result<(), MxcSdkError> {
        let mut process = self
            .process
            .lock()
            .map_err(|_| MxcSdkError::transient("MXC process lock poisoned"))?;
        process
            .kill()
            .map_err(|error| MxcSdkError::transient(format!("MXC kill: {error}")))
    }

    pub fn kill_for_timeout(&self) -> Result<(), MxcSdkError> {
        let mut process = self
            .process
            .lock()
            .map_err(|_| MxcSdkError::transient("MXC process lock poisoned"))?;
        process
            .kill_for_timeout()
            .map_err(|error| MxcSdkError::transient(format!("MXC timeout kill: {error}")))
    }

    pub fn id(&self) -> Result<u32, MxcSdkError> {
        self.process
            .lock()
            .map(|process| process.id())
            .map_err(|_| MxcSdkError::transient("MXC process lock poisoned"))
    }

    pub fn try_wait(&self) -> Result<Option<i32>, MxcSdkError> {
        self.process
            .lock()
            .map_err(|_| MxcSdkError::transient("MXC process lock poisoned"))?
            .try_wait()
            .map_err(|error| MxcSdkError::transient(format!("MXC try_wait: {error}")))
    }

    /// Bounded wait that never holds the process mutex across a sleep, so the
    /// timeout path can still call `kill_for_timeout` on the same handle.
    pub fn wait_bounded(&self, timeout_ms: u64) -> Result<MxcSdkOutput, MxcSdkError> {
        let deadline = (timeout_ms > 0)
            .then(|| std::time::Instant::now() + std::time::Duration::from_millis(timeout_ms));
        loop {
            let exited = {
                let mut process = self
                    .process
                    .lock()
                    .map_err(|_| MxcSdkError::transient("MXC process lock poisoned"))?;
                process
                    .try_wait()
                    .map_err(|error| MxcSdkError::transient(format!("MXC try_wait: {error}")))?
            };
            if let Some(code) = exited {
                let process = self
                    .process
                    .lock()
                    .map_err(|_| MxcSdkError::transient("MXC process lock poisoned"))?;
                return Ok(MxcSdkOutput {
                    exit_code: Some(code),
                    timed_out: false,
                    stdout: Vec::new(),
                    stderr: Vec::new(),
                    warnings: process.warnings(),
                });
            }
            if deadline.is_some_and(|deadline| std::time::Instant::now() >= deadline) {
                self.kill_for_timeout()?;
                let warnings = self
                    .process
                    .lock()
                    .map(|process| process.warnings())
                    .unwrap_or_default();
                return Ok(MxcSdkOutput {
                    exit_code: None,
                    timed_out: true,
                    stdout: Vec::new(),
                    stderr: Vec::new(),
                    warnings,
                });
            }
            std::thread::sleep(std::time::Duration::from_millis(10));
        }
    }
}

/// Streams taken from a live process before it is placed in the job registry.
#[cfg(windows)]
pub struct MxcJobStreams {
    pub stdout: Option<Box<dyn Read + Send>>,
    pub stderr: Option<Box<dyn Read + Send>>,
    pub stdin: Option<Box<dyn Write + Send>>,
}

impl MxcSdkError {
    pub(crate) fn transient(message: impl Into<String>) -> Self {
        Self {
            code: SDK_TRANSIENT_CODE,
            message: message.into(),
        }
    }

    pub(crate) fn unsupported(message: impl Into<String>) -> Self {
        Self {
            code: SDK_UNSUPPORTED_CODE,
            message: message.into(),
        }
    }

    pub(crate) fn invalid(message: impl Into<String>) -> Self {
        Self {
            code: SDK_INVALID_CODE,
            message: message.into(),
        }
    }

    pub(crate) fn already_gone(message: impl Into<String>) -> Self {
        Self {
            code: SDK_ALREADY_GONE_CODE,
            message: message.into(),
        }
    }

    #[cfg_attr(all(windows, feature = "mxc-sdk-isolation-session"), allow(dead_code))]
    pub(crate) fn unavailable(message: impl Into<String>) -> Self {
        Self {
            code: SDK_UNAVAILABLE_CODE,
            message: message.into(),
        }
    }

    pub fn is_teardown_complete(&self) -> bool {
        self.code == SDK_ALREADY_GONE_CODE
    }
}

impl std::fmt::Display for MxcSdkError {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(formatter, "{}: {}", self.code, self.message)
    }
}

impl std::error::Error for MxcSdkError {}
