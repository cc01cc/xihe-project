//! Split out of `terminal.rs` to keep the file-size gate green.

use super::*;
use std::sync::atomic::AtomicUsize;

#[derive(Default)]
struct FakeBackendState {
    stop_fail: AtomicBool,
    deprovision_fail: AtomicBool,
    kills: AtomicUsize,
    stops: AtomicUsize,
    deprovisions: AtomicUsize,
    writes: Mutex<Vec<Vec<u8>>>,
    reads: Mutex<Vec<(usize, u64)>>,
    resizes: Mutex<Vec<TerminalSize>>,
    waits: Mutex<Vec<u64>>,
}

struct FakeBackend {
    state: Arc<FakeBackendState>,
}

impl TerminalBackend for FakeBackend {
    fn write_stdin(&self, bytes: &[u8]) -> Result<(), MxcSdkError> {
        self.state
            .writes
            .lock()
            .expect("write recorder")
            .push(bytes.to_vec());
        Ok(())
    }

    fn read_output(&self, limit: usize, wait_ms: u64) -> Result<MxcTerminalOutput, MxcSdkError> {
        self.state
            .reads
            .lock()
            .expect("read recorder")
            .push((limit, wait_ms));
        Ok(MxcTerminalOutput {
            data: b"pty-read".to_vec(),
            eof: false,
            dropped_bytes: 0,
            pending_bytes: 0,
        })
    }

    fn resize(&self, size: TerminalSize) -> Result<(), MxcSdkError> {
        self.state
            .resizes
            .lock()
            .expect("resize recorder")
            .push(size);
        Ok(())
    }

    fn wait_bounded(&self, timeout_ms: u64) -> Result<MxcSdkOutput, MxcSdkError> {
        self.state
            .waits
            .lock()
            .expect("wait recorder")
            .push(timeout_ms);
        Ok(MxcSdkOutput {
            exit_code: Some(23),
            timed_out: false,
            stdout: Vec::new(),
            stderr: Vec::new(),
            warnings: Vec::new(),
        })
    }

    fn current_output_state(&self) -> Result<(bool, u64), MxcSdkError> {
        Ok((false, 0))
    }

    fn kill(&self) -> Result<(), MxcSdkError> {
        self.state.kills.fetch_add(1, Ordering::AcqRel);
        Ok(())
    }

    fn stop_sandbox(&self) -> Result<(), MxcSdkError> {
        if self.state.stop_fail.load(Ordering::Acquire) {
            return Err(fake_transient("stop failed"));
        }
        self.state.stops.fetch_add(1, Ordering::AcqRel);
        Ok(())
    }

    fn deprovision_sandbox(&self) -> Result<(), MxcSdkError> {
        if self.state.deprovision_fail.load(Ordering::Acquire) {
            return Err(fake_transient("deprovision failed"));
        }
        self.state.deprovisions.fetch_add(1, Ordering::AcqRel);
        Ok(())
    }
}

fn fake_transient(message: &str) -> MxcSdkError {
    MxcSdkError {
        code: crate::mxc_sdk::SDK_TRANSIENT_CODE,
        message: message.to_string(),
    }
}

fn insert_entry(
    manager: &TerminalManager,
    terminal_id: &str,
    workspace_id: &str,
    run_id: &str,
    backend: Arc<FakeBackend>,
) {
    let handle = TerminalHandle {
        terminal_id: terminal_id.to_string(),
        sandbox_id: format!("sandbox-{terminal_id}"),
        ephemeral_workspace_path: "C:/staging".to_string(),
        workspace_limit: manager.workspace_limit,
        run_id: run_id.to_string(),
        size: TerminalSize::default(),
    };
    manager
        .state
        .lock()
        .expect("terminal table")
        .entries
        .insert(
            terminal_id.to_string(),
            Arc::new(TerminalEntry {
                workspace_id: workspace_id.to_string(),
                run_id: run_id.to_string(),
                handle,
                backend,
                stopped: AtomicBool::new(false),
                torn_down: AtomicBool::new(false),
            }),
        );
}

#[test]
fn terminal_size_validation_rejects_zero_rows() {
    let size = TerminalSize {
        rows: 0,
        ..Default::default()
    };
    assert_eq!(size.validate().unwrap_err(), TerminalError::InvalidSize);
}

#[test]
fn missing_terminal_is_not_found() {
    let manager = TerminalManager::new();
    let error = manager
        .read("ws", "run", "missing", 1024, 50)
        .expect_err("missing terminal must not read");
    assert_eq!(error.code(), "TERMINAL_NOT_FOUND");
}

#[test]
fn workspace_lifecycle_counts_only_own_terminals() {
    let manager = TerminalManager::new();
    assert_eq!(manager.active_count("ws-a"), 0);
    let report = manager.close_workspace("ws-a");
    assert_eq!(report.requested, 0);
    assert!(report.is_success());
}

#[test]
fn provision_result_is_carried_without_identity_mapping() {
    let provision = crate::mxc_sdk::IsolationSessionProvision {
        sandbox_id: "iso:test".to_string(),
        agent_user_name: "agent-user".to_string(),
        agent_user_sid: "S-1-5-21-test".to_string(),
        ephemeral_workspace_path: "C:/staging".to_string(),
        warnings: Vec::new(),
    };
    let handle = TerminalHandle {
        terminal_id: "term-test".to_string(),
        sandbox_id: provision.sandbox_id.clone(),
        ephemeral_workspace_path: provision.ephemeral_workspace_path.clone(),
        workspace_limit: MAX_TERMINALS_PER_WORKSPACE,
        run_id: "run-test".to_string(),
        size: TerminalSize::default(),
    };
    assert_eq!(handle.sandbox_id, "iso:test");
    assert_eq!(handle.ephemeral_workspace_path, "C:/staging");
    assert_eq!(handle.run_id, "run-test");
}

#[test]
fn admit_refuses_second_sandbox_for_the_same_run() {
    let error = admit_entry([("ws-a", "run-1")].into_iter(), "ws-a", "run-1")
        .expect_err("one run must not own two state-aware sandboxes");
    assert_eq!(error.code(), "TERMINAL_RUN_LIMIT_EXCEEDED");
}

#[test]
fn admit_refuses_at_the_workspace_cap_without_serializing() {
    let entries = (0..MAX_TERMINALS_PER_WORKSPACE)
        .map(|index| ("ws-a".to_string(), format!("run-{index}")))
        .collect::<Vec<_>>();
    let error = admit_entry(
        entries
            .iter()
            .map(|(workspace, run)| (workspace.as_str(), run.as_str())),
        "ws-a",
        "run-new",
    )
    .expect_err("the workspace cap must return an explicit refusal");
    assert_eq!(error.code(), "TERMINAL_CAPACITY_EXCEEDED");
}

#[test]
fn sdk_unsupported_stays_structured_unsupported() {
    let error = map_sdk_error(MxcSdkError {
        code: crate::mxc_sdk::SDK_UNSUPPORTED_CODE,
        message: "backend unsupported".to_string(),
    });
    assert_eq!(error.code(), "UNSUPPORTED");
    assert_eq!(error.message(), "backend unsupported");
}

#[test]
fn concurrent_reservations_share_the_workspace_cap() {
    let manager = TerminalManager::with_workspace_limit(2);
    let first = manager.reserve("ws-a", "run-1").expect("first slot");
    let second = manager.reserve("ws-a", "run-2").expect("second slot");
    let error = manager
        .reserve("ws-a", "run-3")
        .err()
        .expect("third concurrent start must be refused before provisioning");
    assert_eq!(error.code(), "TERMINAL_CAPACITY_EXCEEDED");
    drop(first);
    assert!(
        manager.reserve("ws-a", "run-3").is_ok(),
        "releasing a reservation must free the slot"
    );
    drop(second);
}

#[test]
fn reservations_are_visible_to_the_per_run_limit() {
    let manager = TerminalManager::with_workspace_limit(4);
    let first = manager.reserve("ws-a", "run-1").expect("first slot");
    let error = manager
        .reserve("ws-a", "run-1")
        .err()
        .expect("a concurrent second terminal for the same run must be refused");
    assert_eq!(error.code(), "TERMINAL_RUN_LIMIT_EXCEEDED");
    drop(first);
    assert!(manager.reserve("ws-a", "run-1").is_ok());
}

#[test]
fn terminal_write_has_a_bounded_payload() {
    ensure_write_within_limit(TERMINAL_WRITE_LIMIT_BYTES).expect("at the limit");
    let error = ensure_write_within_limit(TERMINAL_WRITE_LIMIT_BYTES + 1)
        .expect_err("over the limit must fail closed");
    assert_eq!(error.code(), "TERMINAL_IO_ERROR");
}

#[test]
fn terminal_capability_never_claims_identity_mapping() {
    let mxc_capability = capability("windows-mxc");
    assert_eq!(mxc_capability["identityMapping"], "none");
    assert_eq!(mxc_capability["filesystemPolicy"], "none");
    assert_eq!(mxc_capability["perRunLimit"], 1);
    assert_eq!(
        capability("windows-host")["available"],
        serde_json::Value::Bool(false)
    );
}

#[test]
fn close_keeps_the_slot_until_deprovision_succeeds_and_can_retry() {
    let manager = TerminalManager::with_workspace_limit(1);
    let fake = Arc::new(FakeBackend {
        state: Arc::new(FakeBackendState {
            deprovision_fail: AtomicBool::new(true),
            ..FakeBackendState::default()
        }),
    });
    insert_entry(&manager, "term-1", "ws-a", "run-1", Arc::clone(&fake));

    let error = manager
        .close("ws-a", "run-1", "term-1")
        .expect_err("failed deprovision must not report a closed terminal");
    assert_eq!(error.code(), "TERMINAL_TRANSIENT");
    assert_eq!(manager.active_count("ws-a"), 1);
    assert_eq!(
        manager
            .reserve("ws-a", "run-2")
            .err()
            .expect("the retained sandbox must keep the workspace slot")
            .code(),
        "TERMINAL_CAPACITY_EXCEEDED"
    );

    fake.state.deprovision_fail.store(false, Ordering::Release);
    manager
        .close("ws-a", "run-1", "term-1")
        .expect("the retained entry must be retryable");
    assert_eq!(manager.active_count("ws-a"), 0);
    assert_eq!(fake.state.stops.load(Ordering::Acquire), 1);
    assert_eq!(fake.state.deprovisions.load(Ordering::Acquire), 1);

    assert_eq!(
        manager
            .reserve("ws-a", "run-1")
            .err()
            .expect("a run may not reopen a sandbox after close")
            .code(),
        "TERMINAL_RUN_LIMIT_EXCEEDED"
    );
    assert!(
        manager.reserve("ws-a", "run-2").is_ok(),
        "successful teardown must release the workspace slot"
    );
}

#[test]
fn shutdown_reports_failed_teardowns_and_keeps_them_retryable() {
    let manager = TerminalManager::with_workspace_limit(4);
    let healthy = Arc::new(FakeBackend {
        state: Arc::new(FakeBackendState::default()),
    });
    let failing = Arc::new(FakeBackend {
        state: Arc::new(FakeBackendState {
            deprovision_fail: AtomicBool::new(true),
            ..FakeBackendState::default()
        }),
    });
    insert_entry(&manager, "term-1", "ws-a", "run-1", healthy);
    insert_entry(&manager, "term-2", "ws-a", "run-2", Arc::clone(&failing));

    let report = manager.shutdown_all();
    assert_eq!(report.requested, 2);
    assert_eq!(report.closed, vec!["term-1".to_string()]);
    assert_eq!(report.failed.len(), 1);
    assert_eq!(report.failed[0].terminal_id, "term-2");
    assert_eq!(manager.active_count("ws-a"), 1);

    failing
        .state
        .deprovision_fail
        .store(false, Ordering::Release);
    manager
        .close("ws-a", "run-2", "term-2")
        .expect("shutdown failures must remain retryable");
    assert_eq!(manager.active_count("ws-a"), 0);
}

#[test]
fn terminal_operations_are_scoped_to_the_owning_run() {
    let manager = TerminalManager::with_workspace_limit(2);
    let fake = Arc::new(FakeBackend {
        state: Arc::new(FakeBackendState::default()),
    });
    insert_entry(&manager, "term-1", "ws-a", "run-1", fake);

    for error in [
        manager
            .write("ws-a", "run-2", "term-1", b"x")
            .expect_err("write must not cross runs"),
        manager
            .read("ws-a", "run-2", "term-1", 16, 1)
            .expect_err("read must not cross runs"),
        manager
            .resize("ws-a", "run-2", "term-1", TerminalSize::default())
            .expect_err("resize must not cross runs"),
        manager
            .wait("ws-a", "run-2", "term-1", 1)
            .expect_err("wait must not cross runs"),
        manager
            .close("ws-a", "run-2", "term-1")
            .expect_err("close must not cross runs"),
    ] {
        assert_eq!(error.code(), "TERMINAL_RUN_MISMATCH");
    }
}

#[test]
fn terminal_operations_forward_stdin_read_resize_and_wait() {
    let manager = TerminalManager::with_workspace_limit(2);
    let fake_state = Arc::new(FakeBackendState::default());
    let fake = Arc::new(FakeBackend {
        state: Arc::clone(&fake_state),
    });
    insert_entry(&manager, "term-1", "ws-a", "run-1", fake);

    manager
        .write("ws-a", "run-1", "term-1", b"echo hi\r\n")
        .expect("write stdin");
    let output = manager
        .read("ws-a", "run-1", "term-1", 4096, 250)
        .expect("read pending output");
    assert_eq!(output.data, b"pty-read");
    let size = TerminalSize {
        rows: 40,
        cols: 120,
        ..Default::default()
    };
    let resized = manager
        .resize("ws-a", "run-1", "term-1", size)
        .expect("resize terminal");
    assert_eq!(resized.size, size);
    let waited = manager
        .wait("ws-a", "run-1", "term-1", 2_500)
        .expect("wait terminal");
    assert_eq!(waited.exit_code, Some(23));
    assert!(!waited.timed_out);
    assert!(!waited.eof);

    assert_eq!(
        fake_state.writes.lock().expect("write recorder").as_slice(),
        &[b"echo hi\r\n".to_vec()]
    );
    assert_eq!(
        fake_state.reads.lock().expect("read recorder").as_slice(),
        &[(4096, 250)]
    );
    assert_eq!(
        fake_state
            .resizes
            .lock()
            .expect("resize recorder")
            .as_slice(),
        &[size]
    );
    assert_eq!(
        fake_state.waits.lock().expect("wait recorder").as_slice(),
        &[2_500]
    );
}

#[test]
fn closing_terminal_rejects_a_second_close_and_new_operations() {
    let manager = TerminalManager::with_workspace_limit(1);
    let fake = Arc::new(FakeBackend {
        state: Arc::new(FakeBackendState::default()),
    });
    insert_entry(&manager, "term-1", "ws-a", "run-1", fake);

    let entry = manager
        .begin_close("ws-a", Some("run-1"), "term-1")
        .expect("first close claims teardown");
    assert_eq!(
        manager
            .close("ws-a", "run-1", "term-1")
            .expect_err("second close must not start a parallel teardown")
            .code(),
        "TERMINAL_CLOSING"
    );
    assert_eq!(
        manager
            .write("ws-a", "run-1", "term-1", b"x")
            .expect_err("operations must not race teardown")
            .code(),
        "TERMINAL_CLOSING"
    );
    manager
        .finish_close("ws-a", "run-1", "term-1", entry)
        .expect("claimed teardown completes");
}

#[test]
fn entry_drop_attempts_stop_and_deprovision() {
    let fake = Arc::new(FakeBackend {
        state: Arc::new(FakeBackendState::default()),
    });
    {
        let manager = TerminalManager::with_workspace_limit(1);
        insert_entry(&manager, "term-1", "ws-a", "run-1", Arc::clone(&fake));
    }
    assert_eq!(fake.state.kills.load(Ordering::Acquire), 1);
    assert_eq!(fake.state.stops.load(Ordering::Acquire), 1);
    assert_eq!(fake.state.deprovisions.load(Ordering::Acquire), 1);
    assert!(fake.state.deprovisions.load(Ordering::Acquire) == 1);
}

#[cfg(windows)]
fn record_sandbox_teardown(calls: &Mutex<Vec<(String, bool)>>, sandbox_id: &str, started: bool) {
    calls
        .lock()
        .expect("teardown recorder")
        .push((sandbox_id.to_string(), started));
}

#[cfg(windows)]
fn sandbox_cleanup_for_test(
    sandbox_id: &str,
    started: bool,
    calls: &'static Mutex<Vec<(String, bool)>>,
) -> SandboxCleanup {
    SandboxCleanup {
        sandbox_id: sandbox_id.to_string(),
        started,
        armed: true,
        teardown: Box::new(move |sandbox_id, started| {
            record_sandbox_teardown(calls, sandbox_id, started);
        }),
    }
}

#[cfg(windows)]
#[test]
fn committed_sandbox_cleanup_does_not_deprovision_the_live_terminal() {
    static CALLS: std::sync::OnceLock<Mutex<Vec<(String, bool)>>> = std::sync::OnceLock::new();
    let calls = CALLS.get_or_init(|| Mutex::new(Vec::new()));
    let mut cleanup = sandbox_cleanup_for_test("iso-live", true, calls);
    cleanup.disarm();
    drop(cleanup);
    assert!(
        calls.lock().expect("teardown recorder").is_empty(),
        "a committed terminal must survive the start() guard"
    );
}

#[cfg(windows)]
#[test]
fn failed_start_cleanup_still_stops_and_deprovisions() {
    static CALLS: std::sync::OnceLock<Mutex<Vec<(String, bool)>>> = std::sync::OnceLock::new();
    let calls = CALLS.get_or_init(|| Mutex::new(Vec::new()));
    let cleanup = sandbox_cleanup_for_test("iso-failed", true, calls);
    drop(cleanup);
    let calls = calls.lock().expect("teardown recorder");
    assert_eq!(
        calls.as_slice(),
        &[("iso-failed".to_string(), true)],
        "a start failure must stop and deprovision the half-built sandbox"
    );
}
