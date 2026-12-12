use super::*;

impl TerminalManager {
    pub fn new() -> Self {
        Self::with_workspace_limit(workspace_limit())
    }

    pub fn with_workspace_limit(workspace_limit: usize) -> Self {
        Self {
            state: Mutex::new(TerminalState::default()),
            workspace_limit: workspace_limit.max(1),
        }
    }

    pub fn active_count(&self, workspace_id: &str) -> usize {
        self.state
            .lock()
            .expect("terminal table poisoned")
            .entries
            .values()
            .filter(|entry| entry.workspace_id == workspace_id)
            .count()
    }

    /// Admission decision for one new IsolationSession sandbox.
    ///
    /// The caller gets an explicit refusal at the workspace cap; there is no
    /// silent queueing or serialization. `run_id` scopes the per-run
    /// state-aware sandbox; one run may hold at most one terminal here.
    pub fn admit(&self, workspace_id: &str, run_id: &str) -> Result<(), TerminalError> {
        let _reservation = self.reserve(workspace_id, run_id)?;
        Ok(())
    }

    /// Atomically reserve one sandbox slot. `start()` holds this reservation
    /// across the SDK provisioning call so two concurrent starts cannot both
    /// pass the per-run/workspace checks and then overshoot the cap.
    pub(crate) fn reserve(
        &self,
        workspace_id: &str,
        run_id: &str,
    ) -> Result<TerminalReservation<'_>, TerminalError> {
        let mut state = self.state.lock().expect("terminal table poisoned");
        if state
            .closed_runs
            .contains(&(workspace_id.to_string(), run_id.to_string()))
        {
            return Err(TerminalError::RunAlreadyHasSandbox);
        }
        admit_counts(
            state
                .entries
                .values()
                .map(|entry| (entry.workspace_id.as_str(), entry.run_id.as_str())),
            state
                .reservations
                .values()
                .map(|entry| (entry.workspace_id.as_str(), entry.run_id.as_str())),
            workspace_id,
            run_id,
            self.workspace_limit,
        )?;
        let id = format!("res-{}", uuid::Uuid::new_v4());
        state.reservations.insert(
            id.clone(),
            ReservationRecord {
                workspace_id: workspace_id.to_string(),
                run_id: run_id.to_string(),
            },
        );
        Ok(TerminalReservation {
            state: &self.state,
            id,
        })
    }

    pub(crate) fn commit(
        &self,
        reservation: TerminalReservation<'_>,
        terminal_id: String,
        entry: Arc<TerminalEntry>,
    ) {
        let mut state = self.state.lock().expect("terminal table poisoned");
        state.reservations.remove(&reservation.id);
        state.entries.insert(terminal_id, entry);
    }

    #[cfg(windows)]
    pub fn start(
        &self,
        workspace_id: &str,
        run_id: &str,
        execution: &IsolationSessionExecution,
        size: TerminalSize,
    ) -> Result<TerminalHandle, TerminalError> {
        let size = size.validate()?;
        let reservation = self.reserve(workspace_id, run_id)?;
        let provision = crate::mxc_sdk::provision_isolation_session().map_err(map_sdk_error)?;
        let sandbox_id = provision.sandbox_id.clone();
        let cleanup = SandboxCleanup::new(sandbox_id.clone());
        crate::mxc_sdk::start_isolation_session(&sandbox_id).map_err(map_sdk_error)?;
        let mut cleanup = cleanup;
        cleanup.started = true;
        let terminal_id = format!("term-{}", uuid::Uuid::new_v4());
        let terminal = crate::mxc_sdk::spawn_pty_terminal(&sandbox_id, execution, mxc_size(size))
            .map_err(map_sdk_error)?;
        let handle = TerminalHandle {
            terminal_id: terminal_id.clone(),
            sandbox_id: sandbox_id.clone(),
            ephemeral_workspace_path: provision.ephemeral_workspace_path.clone(),
            workspace_limit: self.workspace_limit,
            run_id: run_id.to_string(),
            size,
        };
        let entry = Arc::new(TerminalEntry {
            workspace_id: workspace_id.to_string(),
            run_id: run_id.to_string(),
            handle: handle.clone(),
            backend: Arc::new(MxcTerminalBackend {
                sandbox_id,
                terminal,
            }),
            stopped: AtomicBool::new(false),
            torn_down: AtomicBool::new(false),
        });
        cleanup.disarm();
        self.commit(reservation, terminal_id, entry);
        Ok(handle)
    }

    #[cfg(not(windows))]
    pub fn start(
        &self,
        _workspace_id: &str,
        _run_id: &str,
        _execution: &IsolationSessionExecution,
        _size: TerminalSize,
    ) -> Result<TerminalHandle, TerminalError> {
        Err(TerminalError::Unsupported(
            "terminal requires Windows MXC SDK".to_string(),
        ))
    }

    pub fn write(
        &self,
        workspace_id: &str,
        run_id: &str,
        terminal_id: &str,
        bytes: &[u8],
    ) -> Result<(), TerminalError> {
        ensure_write_within_limit(bytes.len())?;
        let entry = self.lookup(workspace_id, run_id, terminal_id)?;
        entry.backend.write_stdin(bytes).map_err(map_sdk_error)
    }

    pub fn read(
        &self,
        workspace_id: &str,
        run_id: &str,
        terminal_id: &str,
        limit: usize,
        wait_ms: u64,
    ) -> Result<crate::mxc_sdk::MxcTerminalOutput, TerminalError> {
        let entry = self.lookup(workspace_id, run_id, terminal_id)?;
        entry
            .backend
            .read_output(limit.min(TERMINAL_OUTPUT_LIMIT_BYTES), wait_ms)
            .map_err(map_sdk_error)
    }

    pub fn wait(
        &self,
        workspace_id: &str,
        run_id: &str,
        terminal_id: &str,
        timeout_ms: u64,
    ) -> Result<TerminalWait, TerminalError> {
        let entry = self.lookup(workspace_id, run_id, terminal_id)?;
        let output = entry
            .backend
            .wait_bounded(timeout_ms)
            .map_err(map_sdk_error)?;
        Ok(TerminalWait {
            terminal_id: terminal_id.to_string(),
            exit_code: output.exit_code,
            timed_out: output.timed_out,
            eof: entry
                .backend
                .current_output_state()
                .map(|(eof, _)| eof)
                .unwrap_or(false),
        })
    }

    pub fn resize(
        &self,
        workspace_id: &str,
        run_id: &str,
        terminal_id: &str,
        size: TerminalSize,
    ) -> Result<TerminalHandle, TerminalError> {
        let size = size.validate()?;
        let entry = self.lookup(workspace_id, run_id, terminal_id)?;
        entry.backend.resize(size).map_err(map_sdk_error)?;
        Ok(TerminalHandle {
            terminal_id: terminal_id.to_string(),
            sandbox_id: entry.handle.sandbox_id.clone(),
            ephemeral_workspace_path: entry.handle.ephemeral_workspace_path.clone(),
            workspace_limit: entry.handle.workspace_limit,
            run_id: entry.handle.run_id.clone(),
            size,
        })
    }

    pub fn close(
        &self,
        workspace_id: &str,
        run_id: &str,
        terminal_id: &str,
    ) -> Result<TerminalHandle, TerminalError> {
        let entry = self.begin_close(workspace_id, Some(run_id), terminal_id)?;
        self.finish_close(workspace_id, run_id, terminal_id, entry)
    }

    pub fn close_workspace(&self, workspace_id: &str) -> TerminalShutdownReport {
        let targets: Vec<(String, String)> = self
            .state
            .lock()
            .expect("terminal table poisoned")
            .entries
            .iter()
            .filter(|(_, entry)| entry.workspace_id == workspace_id)
            .map(|(id, entry)| (id.clone(), entry.run_id.clone()))
            .collect();
        let mut report = TerminalShutdownReport {
            requested: targets.len(),
            closed: Vec::new(),
            failed: Vec::new(),
        };
        for (terminal_id, run_id) in targets {
            match self.close(workspace_id, &run_id, &terminal_id) {
                Ok(_) => report.closed.push(terminal_id),
                Err(error) => report
                    .failed
                    .push(TerminalCloseFailure { terminal_id, error }),
            }
        }
        self.state
            .lock()
            .expect("terminal table poisoned")
            .closed_runs
            .retain(|(workspace, _)| workspace != workspace_id);
        report
    }

    pub fn shutdown_all(&self) -> TerminalShutdownReport {
        let targets: Vec<(String, String, String)> = self
            .state
            .lock()
            .expect("terminal table poisoned")
            .entries
            .iter()
            .map(|(id, entry)| (id.clone(), entry.workspace_id.clone(), entry.run_id.clone()))
            .collect();
        let mut report = TerminalShutdownReport {
            requested: targets.len(),
            closed: Vec::new(),
            failed: Vec::new(),
        };
        for (terminal_id, workspace_id, run_id) in targets {
            match self.close(&workspace_id, &run_id, &terminal_id) {
                Ok(_) => report.closed.push(terminal_id),
                Err(error) => report
                    .failed
                    .push(TerminalCloseFailure { terminal_id, error }),
            }
        }
        self.state
            .lock()
            .expect("terminal table poisoned")
            .closed_runs
            .clear();
        report
    }

    pub(crate) fn lookup(
        &self,
        workspace_id: &str,
        run_id: &str,
        terminal_id: &str,
    ) -> Result<Arc<TerminalEntry>, TerminalError> {
        let state = self.state.lock().expect("terminal table poisoned");
        let entry = state
            .entries
            .get(terminal_id)
            .filter(|entry| entry.workspace_id == workspace_id)
            .ok_or(TerminalError::NotFound)?;
        if entry.run_id != run_id {
            return Err(TerminalError::RunMismatch);
        }
        if state.closing.contains(terminal_id) {
            return Err(TerminalError::Closing);
        }
        Ok(Arc::clone(entry))
    }

    pub(crate) fn begin_close(
        &self,
        workspace_id: &str,
        run_id: Option<&str>,
        terminal_id: &str,
    ) -> Result<Arc<TerminalEntry>, TerminalError> {
        let mut state = self.state.lock().expect("terminal table poisoned");
        let entry = state
            .entries
            .get(terminal_id)
            .filter(|entry| entry.workspace_id == workspace_id)
            .ok_or(TerminalError::NotFound)?;
        if run_id.is_some_and(|run_id| entry.run_id != run_id) {
            return Err(TerminalError::RunMismatch);
        }
        let entry = Arc::clone(entry);
        if !state.closing.insert(terminal_id.to_string()) {
            return Err(TerminalError::Closing);
        }
        Ok(entry)
    }

    pub(crate) fn finish_close(
        &self,
        workspace_id: &str,
        run_id: &str,
        terminal_id: &str,
        entry: Arc<TerminalEntry>,
    ) -> Result<TerminalHandle, TerminalError> {
        let result = entry.teardown(terminal_id);
        if let Err(error) = result {
            self.state
                .lock()
                .expect("terminal table poisoned")
                .closing
                .remove(terminal_id);
            return Err(error);
        }
        let handle = entry.handle();
        let mut state = self.state.lock().expect("terminal table poisoned");
        if state
            .entries
            .get(terminal_id)
            .is_some_and(|current| Arc::ptr_eq(current, &entry))
        {
            state.entries.remove(terminal_id);
        }
        state.closing.remove(terminal_id);
        state
            .closed_runs
            .insert((workspace_id.to_string(), run_id.to_string()));
        Ok(handle)
    }
}
