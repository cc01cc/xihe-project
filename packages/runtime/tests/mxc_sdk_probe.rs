//! task-1726: opt-in real MXC SDK probe.
//!
//! `cargo test --locked --features mxc-sdk-isolation-session --test mxc_sdk_probe -- --ignored --nocapture`
//!
//! The test is ignored by default because creating a Windows IsolationSession
//! requires an interactive login session and host support. It never silently
//! falls back to `wxc-exec.exe`.
//!
//! Every probe exercises the same state-aware lifecycle the Runtime uses:
//! `provision_container` -> `start_container` -> `spawn_in_container_with_pty`
//! -> `stop_container` -> `deprovision_container`.

#[cfg(windows)]
fn start_state_aware_terminal(
    command_line: &str,
    size: mxc_sdk::v1::MxcPtySize,
) -> (xihe_runtime::mxc_sdk::IsolationSessionProvision, xihe_runtime::mxc_sdk::MxcTerminal) {
    let provision =
        xihe_runtime::mxc_sdk::provision_isolation_session().expect("provision IsolationSession");
    xihe_runtime::mxc_sdk::start_isolation_session(&provision.sandbox_id)
        .expect("start IsolationSession");
    let execution = xihe_runtime::mxc_sdk::IsolationSessionExecution {
        command_line: command_line.to_string(),
        cwd: None,
        timeout_ms: None,
    };
    let terminal =
        xihe_runtime::mxc_sdk::spawn_pty_terminal(&provision.sandbox_id, &execution, size)
            .expect("spawn PTY in IsolationSession");
    (provision, terminal)
}

#[cfg(windows)]
fn close_state_aware_terminal(
    provision: &xihe_runtime::mxc_sdk::IsolationSessionProvision,
    terminal: &xihe_runtime::mxc_sdk::MxcTerminal,
) {
    let _ = terminal.kill();
    let _ = xihe_runtime::mxc_sdk::stop_isolation_session(&provision.sandbox_id);
    let _ = xihe_runtime::mxc_sdk::deprovision_isolation_session(&provision.sandbox_id);
}

#[cfg(windows)]
#[test]
#[ignore = "requires interactive Windows session with MXC IsolationSession support"]
fn isolation_session_pty_round_trip() {
    use mxc_sdk::v1::MxcPtySize;

    let (provision, terminal) = start_state_aware_terminal(
        "cmd.exe /Q",
        MxcPtySize {
            rows: 24,
            cols: 80,
            pixel_width: 0,
            pixel_height: 0,
        },
    );
    assert!(
        !provision.agent_user_name.is_empty() && !provision.ephemeral_workspace_path.is_empty(),
        "provision must expose its OS agent user and staging path without mapping it to XH: {provision:?}"
    );
    terminal
        .write_stdin(b"echo MXC_PTY_OK\r\nexit\r\n")
        .expect("write PTY stdin");
    let mut merged = Vec::new();
    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(10);
    while std::time::Instant::now() < deadline {
        let chunk = terminal.read_output(4096, 200).expect("read PTY");
        if chunk.data.is_empty() {
            std::thread::sleep(std::time::Duration::from_millis(20));
            continue;
        }
        merged.extend_from_slice(&chunk.data);
        if merged.windows(10).any(|window| window == b"MXC_PTY_OK") {
            break;
        }
    }
    assert!(
        merged.windows(10).any(|window| window == b"MXC_PTY_OK"),
        "PTY output missing marker: {merged:?}"
    );
    terminal
        .resize(MxcPtySize {
            rows: 30,
            cols: 100,
            pixel_width: 0,
            pixel_height: 0,
        })
        .expect("resize PTY");
    let outcome = xihe_runtime::mxc_sdk::wait_pty(&terminal, 10_000).expect("wait PTY");
    assert!(
        matches!(outcome.exit_code, Some(0)) || outcome.timed_out,
        "unexpected PTY outcome: {outcome:?}"
    );
    close_state_aware_terminal(&provision, &terminal);
}

#[cfg(windows)]
#[test]
#[ignore = "requires interactive Windows session with MXC IsolationSession support"]
fn isolation_session_rejects_filesystem_policy() {
    use mxc_sdk::v1::{ContainerRequest, Containment, FilesystemPolicy, WaitResult};
    use mxc_sdk::v1::policy::{NetworkAction, NetworkEgressPolicy, NetworkIngressPolicy, NetworkPolicy};

    let request = ContainerRequest {
        containment: Containment::IsolationSession,
        network: Some(NetworkPolicy {
            egress: Some(NetworkEgressPolicy {
                default: Some(NetworkAction::Allow),
                ..Default::default()
            }),
            ingress: Some(NetworkIngressPolicy {
                default: Some(NetworkAction::Allow),
                host_loopback: Some(NetworkAction::Allow),
            }),
            ..Default::default()
        }),
        filesystem: Some(FilesystemPolicy {
            readonly_paths: vec!["C:\\Windows".to_string()],
            ..Default::default()
        }),
        timeout_ms: Some(10_000),
        ..ContainerRequest::new("cmd.exe /C echo MUST_NOT_RUN")
    };
    let error = mxc_sdk::v1::run(request, Default::default())
        .expect_err("IsolationSession must reject filesystem policy");
    assert_eq!(error.code, mxc_sdk::v1::ErrorCode::PolicyValidation, "{error}");
    let _ = WaitResult::Exited(0);
}

#[cfg(windows)]
#[test]
#[ignore = "requires interactive Windows session with MXC IsolationSession support"]
fn isolation_session_concurrent_sandboxes_are_independent() {
    use mxc_sdk::v1::MxcPtySize;

    let size = MxcPtySize {
        rows: 24,
        cols: 80,
        pixel_width: 0,
        pixel_height: 0,
    };
    let sandboxes = (0..2)
        .map(|_| {
            let (provision, terminal) = start_state_aware_terminal("cmd.exe /Q", size);
            terminal
                .write_stdin(b"echo MXC_CONCURRENT_OK\r\nexit\r\n")
                .expect("write concurrent PTY");
            (provision, terminal)
        })
        .collect::<Vec<_>>();
    let mut seen = vec![false; sandboxes.len()];
    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(10);
    while std::time::Instant::now() < deadline && seen.iter().any(|flag| !flag) {
        for (index, (_, terminal)) in sandboxes.iter().enumerate() {
            if seen[index] {
                continue;
            }
            let chunk = terminal.read_output(4096, 200).expect("read concurrent PTY");
            if chunk
                .data
                .windows(17)
                .any(|window| window == b"MXC_CONCURRENT_OK")
            {
                seen[index] = true;
            }
        }
        std::thread::sleep(std::time::Duration::from_millis(20));
    }
    let seen = seen.into_iter().filter(|flag| *flag).count();
    assert_eq!(
        seen,
        sandboxes.len(),
        "each concurrent IsolationSession sandbox must run independently"
    );
    for (provision, terminal) in &sandboxes {
        close_state_aware_terminal(provision, terminal);
    }
}
