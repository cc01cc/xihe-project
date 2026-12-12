use super::*;

impl MxcTerminal {
    #[cfg(windows)]
    pub fn spawn(
        sandbox_id: &str,
        execution: &IsolationSessionExecution,
        size: mxc_sdk::v1::MxcPtySize,
    ) -> Result<Self, MxcSdkError> {
        let id = mxc_sdk::v1::ContainerId::parse(sandbox_id)
            .map_err(|error| MxcSdkError::invalid(format!("invalid sandbox id: {error}")))?;
        let request = execution_request(execution);
        let options = mxc_sdk::v1::SpawnInContainerWithPtyOptions {
            telemetry: None,
            size,
        };
        let process = mxc_sdk::v1::container::spawn_in_container_with_pty(&id, request, options)
            .map_err(map_sdk_error)?;
        let mut reader = process
            .try_clone_reader()
            .map_err(|error| MxcSdkError::transient(format!("PTY reader: {error}")))?;
        let writer = process
            .take_writer()
            .map_err(|error| MxcSdkError::transient(format!("PTY writer: {error}")))?;
        let output = Arc::new((
            Mutex::new(TerminalOutputState::default()),
            std::sync::Condvar::new(),
        ));
        let reader_output = Arc::clone(&output);
        let reader_thread = std::thread::Builder::new()
            .name("xihe-mxc-pty-read".to_string())
            .spawn(move || {
                let mut buffer = [0u8; 4096];
                loop {
                    match reader.read(&mut buffer) {
                        Ok(0) => {
                            let (state, wake) = &*reader_output;
                            if let Ok(mut state) = state.lock() {
                                state.eof = true;
                            }
                            wake.notify_all();
                            break;
                        }
                        Ok(read) => {
                            let (state, wake) = &*reader_output;
                            if let Ok(mut state) = state.lock() {
                                state.bytes.extend_from_slice(&buffer[..read]);
                                if state.bytes.len() > TERMINAL_PENDING_CAP_BYTES {
                                    let overflow = state.bytes.len() - TERMINAL_PENDING_CAP_BYTES;
                                    state.bytes.drain(..overflow);
                                    state.dropped_bytes =
                                        state.dropped_bytes.saturating_add(overflow as u64);
                                }
                            }
                            wake.notify_all();
                        }
                        Err(error) => {
                            let (state, wake) = &*reader_output;
                            if let Ok(mut state) = state.lock() {
                                state.error = Some(format!("PTY read: {error}"));
                            }
                            wake.notify_all();
                            break;
                        }
                    }
                }
            });
        if let Err(error) = ensure_reader_thread(reader_thread) {
            let _ = process.kill();
            return Err(error);
        }
        Ok(Self {
            inner: Arc::new(Mutex::new(process)),
            writer: Arc::new(Mutex::new(writer)),
            output,
            size: Arc::new(Mutex::new(size)),
        })
    }

    #[cfg(not(windows))]
    pub fn spawn(
        _sandbox_id: &str,
        _execution: &IsolationSessionExecution,
        _size: (),
    ) -> Result<Self, MxcSdkError> {
        Err(MxcSdkError::unavailable("MXC PTY requires Windows"))
    }

    #[cfg(windows)]
    pub fn write_stdin(&self, bytes: &[u8]) -> Result<(), MxcSdkError> {
        let mut writer = self
            .writer
            .lock()
            .map_err(|_| MxcSdkError::transient("PTY writer lock poisoned"))?;
        writer
            .write_all(bytes)
            .and_then(|()| writer.flush())
            .map_err(|error| MxcSdkError::transient(format!("PTY write: {error}")))
    }

    #[cfg(windows)]
    pub fn read_output(
        &self,
        limit: usize,
        wait_ms: u64,
    ) -> Result<MxcTerminalOutput, MxcSdkError> {
        let limit = limit.max(1);
        let deadline = std::time::Instant::now() + std::time::Duration::from_millis(wait_ms.max(1));
        let (state, wake) = &*self.output;
        let mut state = state
            .lock()
            .map_err(|_| MxcSdkError::transient("PTY output lock poisoned"))?;
        while state.bytes.is_empty() && !state.eof && state.error.is_none() {
            let remaining = deadline.saturating_duration_since(std::time::Instant::now());
            if remaining.is_zero() {
                break;
            }
            let (next, timeout) = wake
                .wait_timeout(state, remaining)
                .map_err(|_| MxcSdkError::transient("PTY output lock poisoned"))?;
            state = next;
            if timeout.timed_out() {
                break;
            }
        }
        if let Some(error) = state.error.take() {
            return Err(MxcSdkError::transient(error));
        }
        let take = state.bytes.len().min(limit);
        let result = MxcTerminalOutput {
            data: state.bytes.drain(..take).collect(),
            eof: state.eof,
            dropped_bytes: state.dropped_bytes,
            pending_bytes: state.bytes.len(),
        };
        Ok(result)
    }

    #[cfg(windows)]
    pub fn resize(&self, size: mxc_sdk::v1::MxcPtySize) -> Result<(), MxcSdkError> {
        let process = self
            .inner
            .lock()
            .map_err(|_| MxcSdkError::transient("PTY process lock poisoned"))?;
        process
            .resize(size)
            .map_err(|error| MxcSdkError::transient(format!("PTY resize: {error}")))?;
        *self
            .size
            .lock()
            .map_err(|_| MxcSdkError::transient("PTY size lock poisoned"))? = size;
        Ok(())
    }

    #[cfg(windows)]
    pub fn kill(&self) -> Result<(), MxcSdkError> {
        let process = self
            .inner
            .lock()
            .map_err(|_| MxcSdkError::transient("PTY process lock poisoned"))?;
        process
            .kill()
            .map_err(|error| MxcSdkError::transient(format!("PTY kill: {error}")))
    }

    #[cfg(windows)]
    pub fn kill_for_timeout(&self) -> Result<(), MxcSdkError> {
        let process = self
            .inner
            .lock()
            .map_err(|_| MxcSdkError::transient("PTY process lock poisoned"))?;
        process
            .kill_for_timeout()
            .map_err(|error| MxcSdkError::transient(format!("PTY timeout kill: {error}")))
    }

    #[cfg(windows)]
    pub fn try_wait(&self) -> Result<Option<i32>, MxcSdkError> {
        let process = self
            .inner
            .lock()
            .map_err(|_| MxcSdkError::transient("PTY process lock poisoned"))?;
        process
            .try_wait()
            .map_err(|error| MxcSdkError::transient(format!("PTY try_wait: {error}")))
    }

    /// True once the SDK waiter has reached a terminal state. A timed-out PTY
    /// reports `true` after `kill_for_timeout()` reclaims its session.
    #[cfg(windows)]
    pub fn is_reaped(&self) -> Result<bool, MxcSdkError> {
        let process = self
            .inner
            .lock()
            .map_err(|_| MxcSdkError::transient("PTY process lock poisoned"))?;
        Ok(matches!(
            pty_exit_state(&process)?,
            PtyExitState::Exited(_) | PtyExitState::TimedOut
        ))
    }

    #[cfg(windows)]
    pub fn current_size(&self) -> Result<mxc_sdk::v1::MxcPtySize, MxcSdkError> {
        self.size
            .lock()
            .map(|size| *size)
            .map_err(|_| MxcSdkError::transient("PTY size lock poisoned"))
    }

    #[cfg(windows)]
    pub fn current_output_state(&self) -> Result<(bool, u64), MxcSdkError> {
        let (state, _) = &*self.output;
        state
            .lock()
            .map(|state| (state.eof, state.dropped_bytes))
            .map_err(|_| MxcSdkError::transient("PTY output lock poisoned"))
    }

    /// Bounded terminal wait: poll the live process instead of parking a
    /// dedicated thread on the SDK's synchronous `wait()`.
    #[cfg(windows)]
    pub fn wait_bounded(&self, timeout_ms: u64) -> Result<MxcSdkOutput, MxcSdkError> {
        let deadline = (timeout_ms > 0)
            .then(|| std::time::Instant::now() + std::time::Duration::from_millis(timeout_ms));
        loop {
            let state = {
                let process = self
                    .inner
                    .lock()
                    .map_err(|_| MxcSdkError::transient("PTY process lock poisoned"))?;
                pty_exit_state(&process)?
            };
            match state {
                PtyExitState::Exited(code) => return self.exited_output(code),
                PtyExitState::TimedOut => return self.kill_and_confirm_reaped(),
                PtyExitState::Running => {}
            }
            if deadline.is_some_and(|deadline| std::time::Instant::now() >= deadline) {
                return self.kill_and_confirm_reaped();
            }
            std::thread::sleep(std::time::Duration::from_millis(10));
        }
    }

    #[cfg(windows)]
    pub(crate) fn exited_output(&self, code: i32) -> Result<MxcSdkOutput, MxcSdkError> {
        let process = self
            .inner
            .lock()
            .map_err(|_| MxcSdkError::transient("PTY process lock poisoned"))?;
        Ok(MxcSdkOutput {
            exit_code: Some(code),
            timed_out: false,
            stdout: Vec::new(),
            stderr: Vec::new(),
            warnings: process.warnings(),
        })
    }

    #[cfg(windows)]
    pub(crate) fn kill_and_confirm_reaped(&self) -> Result<MxcSdkOutput, MxcSdkError> {
        self.kill_for_timeout()?;
        let reap_deadline =
            std::time::Instant::now() + std::time::Duration::from_millis(PTY_KILL_REAP_TIMEOUT_MS);
        loop {
            let state = {
                let process = self
                    .inner
                    .lock()
                    .map_err(|_| MxcSdkError::transient("PTY process lock poisoned"))?;
                pty_exit_state(&process)?
            };
            match state {
                PtyExitState::Exited(_) | PtyExitState::TimedOut => break,
                PtyExitState::Running => {
                    if std::time::Instant::now() >= reap_deadline {
                        return Err(MxcSdkError::transient(
                            "PTY timeout kill did not reap the process tree in time",
                        ));
                    }
                    std::thread::sleep(std::time::Duration::from_millis(10));
                }
            }
        }
        let process = self
            .inner
            .lock()
            .map_err(|_| MxcSdkError::transient("PTY process lock poisoned"))?;
        Ok(MxcSdkOutput {
            exit_code: None,
            timed_out: true,
            stdout: Vec::new(),
            stderr: Vec::new(),
            warnings: process.warnings(),
        })
    }
}
