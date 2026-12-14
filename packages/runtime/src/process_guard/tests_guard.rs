#[test]
fn capability_contract_has_stable_identity_and_available_reason() {
    let snapshot = BackendCapabilitySnapshot::unavailable(
        "windows-mxc",
        "builtin",
        "experimental",
        "windows-mxc",
        "SANDBOX_PROBE_FAILED",
        None,
    );
    assert_eq!(snapshot.contract_version, CONTRACT_VERSION);
    assert!(!snapshot.available);
    assert_eq!(snapshot.reason.as_deref(), Some("SANDBOX_PROBE_FAILED"));
}

#[test]
fn direct_attach_probe_request_uses_camel_case_wire_fields() {
    let request = serde_json::from_value::<DirectAttachProbeRequest>(serde_json::json!({
        "storageMode": "direct_attach",
        "hostPath": "C:/workspace",
        "executionMode": "windows-host"
    }))
    .expect("probe request");
    assert_eq!(request.storage_mode, "direct_attach");
    assert_eq!(request.execution_mode, "windows-host");
}

/// Pin the Win32 value, not a comment. If this changes, the four
/// spawn sites would silently start attaching consoles again.
#[cfg(windows)]
#[test]
fn create_no_window_flag_is_the_win32_value() {
    assert_eq!(super::CREATE_NO_WINDOW, 0x0800_0000);
}

/// Tripwire: a constant test cannot tell whether a spawn site used
/// it, so scan this module's source and require exactly three window-less
/// call sites -- `execute_host`, the `taskkill` in
/// `terminate_process_tree`, and `run_mxc_probe_command`. `windows-mxc`
/// runs in-process through the SDK, so a fourth spawn site is a regression.
/// The needle is concatenated so this test's own source cannot match.
#[cfg(windows)]
#[test]
fn every_windows_spawn_site_applies_create_no_window() {
    // The module is split across `process_guard.rs` + `process_guard/probe.rs`,
    // so the tripwire scans both files; the expected count is unchanged.
    let source = [
        include_str!("exec.rs"),
        include_str!("terminate.rs"),
        include_str!("../process_guard/probe.rs"),
    ]
    .concat();
    let needle = ["hide_console", "_window(&mut "].concat();
    let call_sites = source.matches(&needle).count();
    assert_eq!(
        call_sites, 3,
        "expected three window-less spawn sites (execute_host, taskkill, \
             run_mxc_probe_command), found {call_sites}"
    );
}

/// Lock the probe budget to the measured cold-start distribution,
/// not just to a comment. A cold 4-way run measured p95 1051 ms
/// and max 1121 ms; the default must keep at least 8x that max.
#[cfg(windows)]
#[test]
fn mxc_probe_budget_defaults_to_ten_seconds_with_measured_headroom() {
    use super::{
        DEFAULT_MXC_PROBE_TIMEOUT, MAX_MXC_PROBE_TIMEOUT, MIN_MXC_PROBE_TIMEOUT,
        resolve_mxc_probe_timeout,
    };

    assert_eq!(DEFAULT_MXC_PROBE_TIMEOUT, Duration::from_secs(10));
    assert!(DEFAULT_MXC_PROBE_TIMEOUT >= Duration::from_millis(8_968));

    assert_eq!(resolve_mxc_probe_timeout(None), DEFAULT_MXC_PROBE_TIMEOUT);
    assert_eq!(
        resolve_mxc_probe_timeout(Some("2500")),
        Duration::from_millis(2_500)
    );
    assert_eq!(
        resolve_mxc_probe_timeout(Some(" 1500 ")),
        Duration::from_millis(1_500)
    );
    assert_eq!(resolve_mxc_probe_timeout(Some("0")), MIN_MXC_PROBE_TIMEOUT);
    assert_eq!(
        resolve_mxc_probe_timeout(Some("120000")),
        MAX_MXC_PROBE_TIMEOUT
    );
    assert_eq!(
        resolve_mxc_probe_timeout(Some("not-a-number")),
        DEFAULT_MXC_PROBE_TIMEOUT
    );
}

#[cfg(windows)]
#[tokio::test]
async fn mxc_probe_budget_is_enforced_against_a_slow_probe() {
    let comspec = std::env::var("COMSPEC").unwrap_or_else(|_| "cmd.exe".to_string());
    let started = std::time::Instant::now();
    let result = super::run_mxc_probe_command(
        &comspec,
        &["/C", "ping -n 12 127.0.0.1>nul"],
        Duration::from_millis(200),
    )
    .await;
    assert!(
        matches!(result, Err(super::MxcProbeCommandFailure::TimedOut)),
        "slow probe must hit the budget: {result:?}"
    );
    assert!(
        started.elapsed() < Duration::from_secs(8),
        "probe timeout must return promptly, took {:?}",
        started.elapsed()
    );
}

#[cfg(windows)]
#[tokio::test]
async fn mxc_probe_command_returns_captured_stdout() {
    let comspec = std::env::var("COMSPEC").unwrap_or_else(|_| "cmd.exe".to_string());
    let output = super::run_mxc_probe_command(
        &comspec,
        &["/C", "echo xihe-probe-ok"],
        Duration::from_secs(10),
    )
    .await
    .expect("probe command");
    assert!(output.status.success());
    assert!(String::from_utf8_lossy(&output.stdout).contains("xihe-probe-ok"));
}

#[cfg(windows)]
#[tokio::test]
async fn host_probe_accepts_an_existing_directory() {
    let directory = tempfile::tempdir().expect("temporary workspace directory");
    let request = DirectAttachProbeRequest {
        storage_mode: "direct_attach".to_string(),
        host_path: directory.path().to_string_lossy().into_owned(),
        execution_mode: "windows-host".to_string(),
    };
    let snapshot = super::probe_direct_attach(request)
        .await
        .expect("host probe");
    assert!(snapshot.available);
    assert_eq!(snapshot.backend_kind, "windows-host");
    assert_eq!(snapshot.execution_mode, "windows-host");
}

#[cfg(not(windows))]
#[tokio::test]
async fn host_probe_fails_closed_on_non_windows() {
    let directory = tempfile::tempdir().expect("temporary workspace directory");
    let snapshot = super::probe_direct_attach(DirectAttachProbeRequest {
        storage_mode: "direct_attach".to_string(),
        host_path: directory.path().to_string_lossy().into_owned(),
        execution_mode: "windows-host".to_string(),
    })
    .await
    .expect("host probe response");
    assert!(!snapshot.available);
    assert_eq!(snapshot.reason.as_deref(), Some("UNSUPPORTED_PLATFORM"));
}

#[cfg(windows)]
#[tokio::test]
async fn host_execution_captures_process_output() {
    let directory = tempfile::tempdir().expect("temporary workspace directory");
    let result = super::execute(super::ProcessRequest {
        contract_version: CONTRACT_VERSION.to_string(),
        backend_kind: Some("windows-host".to_string()),
        backend_revision: Some("builtin".to_string()),
        execution_mode: "windows-host".to_string(),
        program: "cmd.exe".to_string(),
        args: vec!["/C".to_string(), "echo xihe-process-guard".to_string()],
        cwd: Some(directory.path().to_path_buf()),
        env: BTreeMap::new(),
        filesystem: super::FilesystemPolicy::default(),
        timeout_ms: 5_000,
        shell: false,
        output_limit_bytes: None,
    })
    .await
    .expect("host execution");
    assert_eq!(result.exit_code, Some(0));
    assert!(result.stdout.contains("xihe-process-guard"));
}

#[cfg(windows)]
#[tokio::test]
async fn host_timeout_terminates_the_process_tree() {
    let directory = tempfile::tempdir().expect("temporary workspace directory");
    let error = super::execute(super::ProcessRequest {
        contract_version: CONTRACT_VERSION.to_string(),
        backend_kind: Some("windows-host".to_string()),
        backend_revision: Some("builtin".to_string()),
        execution_mode: "windows-host".to_string(),
        program: "cmd.exe".to_string(),
        args: vec!["/C".to_string(), "ping -n 20 127.0.0.1 > nul".to_string()],
        cwd: Some(directory.path().to_path_buf()),
        env: BTreeMap::new(),
        filesystem: super::FilesystemPolicy::default(),
        timeout_ms: 100,
        shell: false,
        output_limit_bytes: None,
    })
    .await
    .expect_err("long-running host process must time out");
    assert!(matches!(error, super::RuntimeError::ProcessTimeout { .. }));
}

/// A failed `terminate_process_tree` must not replace the timeout error.
///
/// Two-directional judgement: green on the fixed code, red on the unfixed
/// (`terminate_process_tree(pid).await?` => the caller sees `ProcessTreeCleanupFailed`).
/// The seam-consumption assertion is not decoration: a seam that never fired would make the
/// "original error survived" assertion pass for the wrong reason.
#[cfg(windows)]
#[tokio::test]
async fn cleanup_failure_keeps_the_timeout_error() {
    let directory = tempfile::tempdir().expect("temporary workspace directory");
    let _injection = super::test_seam::inject(super::RuntimeError::ProcessTreeCleanupFailed {
        detail: "injected by the cleanup seam".to_string(),
    });
    let error = super::execute(super::ProcessRequest {
        contract_version: CONTRACT_VERSION.to_string(),
        backend_kind: Some("windows-host".to_string()),
        backend_revision: Some("builtin".to_string()),
        execution_mode: "windows-host".to_string(),
        program: "cmd.exe".to_string(),
        // Short on purpose: the injected seam skips the real `taskkill`, so this child is
        // *not* killed and would keep its stdout pipe open for as long as it runs. `ping -n 3`
        // (~2 s) still exceeds the 100 ms deadline but keeps the test at seconds, not 20 s.
        args: vec!["/C".to_string(), "ping -n 3 127.0.0.1 > nul".to_string()],
        cwd: Some(directory.path().to_path_buf()),
        env: BTreeMap::new(),
        filesystem: super::FilesystemPolicy::default(),
        timeout_ms: 100,
        shell: false,
        output_limit_bytes: None,
    })
    .await
    .expect_err("long-running host process must time out");
    assert_eq!(
        super::test_seam::take_count(),
        1,
        "the cleanup seam never fired, so the injection did not take effect and this run proves nothing"
    );
    assert!(
        matches!(error, super::RuntimeError::ProcessTimeout { .. }),
        "cleanup failure replaced the original error: {error:?}"
    );
}

#[cfg(windows)]
#[tokio::test]
#[ignore = "needs host MXC SDK + interactive session; run `cargo test -- --ignored`"]
async fn mxc_execution_captures_process_output() {
    let directory = tempfile::tempdir().expect("temporary workspace directory");
    let result = super::execute(super::ProcessRequest {
        contract_version: CONTRACT_VERSION.to_string(),
        backend_kind: Some("windows-mxc".to_string()),
        backend_revision: Some("builtin".to_string()),
        execution_mode: "windows-mxc".to_string(),
        program: "cmd.exe".to_string(),
        args: vec!["/C".to_string(), "echo xihe-mxc-process-guard".to_string()],
        cwd: Some(directory.path().to_path_buf()),
        env: BTreeMap::new(),
        filesystem: super::FilesystemPolicy {
            read_only_roots: Vec::new(),
            read_write_roots: vec![directory.path().to_path_buf()],
        },
        timeout_ms: 10_000,
        shell: false,
        output_limit_bytes: None,
    })
    .await
    .expect("MXC execution");
    assert_eq!(result.exit_code, Some(0));
    assert!(result.stdout.contains("xihe-mxc-process-guard"));
}

#[cfg(windows)]
#[tokio::test]
#[ignore = "needs host MXC SDK (Windows-only); run `cargo test --test mxc_sdk_probe -- --ignored --test-threads=1`"]
async fn mxc_execution_passes_cwd_and_environment() {
    let directory = tempfile::tempdir().expect("temporary workspace directory");
    let mut env = BTreeMap::new();
    env.insert(
        "XIHE_MXC_ACCEPTANCE_ENV".to_string(),
        "boundary-env".to_string(),
    );
    let result = super::execute(super::ProcessRequest {
        contract_version: CONTRACT_VERSION.to_string(),
        backend_kind: Some("windows-mxc".to_string()),
        backend_revision: Some("builtin".to_string()),
        execution_mode: "windows-mxc".to_string(),
        program: "cmd.exe".to_string(),
        args: vec![
            "/C".to_string(),
            "echo %XIHE_MXC_ACCEPTANCE_ENV% && cd".to_string(),
        ],
        cwd: Some(directory.path().to_path_buf()),
        env,
        filesystem: super::FilesystemPolicy {
            read_only_roots: Vec::new(),
            read_write_roots: vec![directory.path().to_path_buf()],
        },
        timeout_ms: 10_000,
        shell: false,
        output_limit_bytes: None,
    })
    .await
    .expect("MXC cwd/env execution");
    assert_eq!(result.exit_code, Some(0));
    assert!(result.stdout.contains("boundary-env"));
    let cwd_name = directory
        .path()
        .file_name()
        .expect("temporary directory name")
        .to_string_lossy()
        .to_ascii_lowercase();
    assert!(result.stdout.to_ascii_lowercase().contains(&cwd_name));
}

#[cfg(windows)]
#[tokio::test]
#[ignore = "needs host MXC SDK (Windows-only); run `cargo test --test mxc_sdk_probe -- --ignored --test-threads=1`"]
async fn mxc_timeout_terminates_the_wrapper_process_tree() {
    let directory = tempfile::tempdir().expect("temporary workspace directory");
    let marker = directory.path().join("delayed-marker.txt");
    // No `ping` probe here: inside the MXC process container ping cannot
    // contact the IP driver and exits almost immediately, so `& echo` would
    // write the marker at once and the "still running" inference breaks.
    // `Start-Sleep` is a real 3 s workload with no network dependency.
    let command = format!(
        "powershell.exe -NoProfile -NonInteractive -Command Start-Sleep -Seconds 3 \
             & echo delayed > {}",
        marker.display()
    );
    let started = std::time::Instant::now();
    let error = super::execute(super::ProcessRequest {
        contract_version: CONTRACT_VERSION.to_string(),
        backend_kind: Some("windows-mxc".to_string()),
        backend_revision: Some("builtin".to_string()),
        execution_mode: "windows-mxc".to_string(),
        program: "cmd.exe".to_string(),
        args: vec!["/C".to_string(), command],
        cwd: Some(directory.path().to_path_buf()),
        env: BTreeMap::new(),
        filesystem: super::FilesystemPolicy {
            read_only_roots: Vec::new(),
            read_write_roots: vec![directory.path().to_path_buf()],
        },
        timeout_ms: 500,
        shell: false,
        output_limit_bytes: None,
    })
    .await
    .expect_err("long-running MXC process must time out");
    assert!(
        matches!(error, super::RuntimeError::ProcessTimeout { .. }),
        "elapsed={:?} error={error:?}",
        started.elapsed()
    );
    // The child sleeps for 3 seconds. Waiting past that bound is what makes
    // the missing marker evidence of a tree kill rather than evidence that
    // the command had already finished.
    std::thread::sleep(std::time::Duration::from_millis(3_500));
    assert!(
        !marker.exists(),
        "the delayed marker proves the tree was still alive after the timeout; \
             its presence means the timeout path did not terminate the tree"
    );
}

#[cfg(windows)]
#[tokio::test]
#[ignore = "needs host MXC SDK (Windows-only); run `cargo test --test mxc_sdk_probe -- --ignored --test-threads=1`"]
async fn mxc_execution_rejects_cwd_outside_granted_root() {
    let allowed = tempfile::tempdir().expect("allowed directory");
    let outside = tempfile::tempdir().expect("outside directory");
    let result = super::execute(super::ProcessRequest {
        contract_version: CONTRACT_VERSION.to_string(),
        backend_kind: Some("windows-mxc".to_string()),
        backend_revision: Some("builtin".to_string()),
        execution_mode: "windows-mxc".to_string(),
        program: "cmd.exe".to_string(),
        args: vec!["/C".to_string(), "echo must-not-run".to_string()],
        cwd: Some(outside.path().to_path_buf()),
        env: BTreeMap::new(),
        filesystem: super::FilesystemPolicy {
            read_only_roots: Vec::new(),
            read_write_roots: vec![allowed.path().to_path_buf()],
        },
        timeout_ms: 10_000,
        shell: false,
        output_limit_bytes: None,
    })
    .await
    .expect_err("MXC must reject cwd outside grants");
    assert!(
        matches!(result, super::RuntimeError::Unsupported { reason, .. } if reason == "CWD_OUTSIDE_GRANT")
    );
}
include!("tests_guard_b.rs");
