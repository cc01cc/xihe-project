//! Opt-in real MXC SDK probe.
//!
//! Run with `--locked`, the `mxc_sdk_probe` test target, and
//! `--ignored --nocapture --test-threads=1` (the `isolation_session` backend is
//! compiled into every Windows build; no extra Cargo feature is needed).
//!
//! The test is ignored by default because creating a Windows IsolationSession
//! requires an interactive login session and host support. It never silently
//! falls back to `wxc-exec.exe`. The real probes run serially at the harness
//! level: each test owns one or more Windows isolation sessions, and starting
//! unrelated sandboxes concurrently returns an environment-specific
//! `0x8007042a` service error. Concurrency is still exercised inside the
//! dedicated two-sandbox test.
//!
//! Every probe exercises the same state-aware lifecycle the Runtime uses:
//! `provision_container` -> `start_container` -> `spawn_in_container_with_pty`
//! -> `stop_container` -> `deprovision_container`.

#[cfg(windows)]
struct LiveTerminal {
    provision: xihe_runtime::mxc_sdk::IsolationSessionProvision,
    terminal: xihe_runtime::mxc_sdk::MxcTerminal,
}

#[cfg(windows)]
struct ProvisionCleanup {
    sandbox_id: String,
    started: bool,
    armed: bool,
}

#[cfg(windows)]
impl ProvisionCleanup {
    fn new(sandbox_id: &str) -> Self {
        Self {
            sandbox_id: sandbox_id.to_string(),
            started: false,
            armed: true,
        }
    }
}

#[cfg(windows)]
impl Drop for ProvisionCleanup {
    fn drop(&mut self) {
        if !self.armed {
            return;
        }
        if self.started {
            let _ = xihe_runtime::mxc_sdk::stop_isolation_session(&self.sandbox_id);
        }
        let _ = xihe_runtime::mxc_sdk::deprovision_isolation_session(&self.sandbox_id);
    }
}

#[cfg(windows)]
impl Drop for LiveTerminal {
    fn drop(&mut self) {
        let _ = self.terminal.kill();
        let _ = xihe_runtime::mxc_sdk::stop_isolation_session(&self.provision.sandbox_id);
        let _ = xihe_runtime::mxc_sdk::deprovision_isolation_session(&self.provision.sandbox_id);
    }
}

#[cfg(windows)]
fn start_state_aware_terminal(command_line: &str, size: mxc_sdk::v1::MxcPtySize) -> LiveTerminal {
    let provision = xihe_runtime::mxc_sdk::provision_isolation_session().unwrap_or_else(|error| {
        panic!(
            "UNSUPPORTED_OR_FAILED: provision IsolationSession: {}",
            classify_mxc_probe_error(error)
        )
    });
    let mut cleanup = ProvisionCleanup::new(&provision.sandbox_id);
    xihe_runtime::mxc_sdk::start_isolation_session(&provision.sandbox_id).unwrap_or_else(|error| {
        panic!(
            "UNSUPPORTED_OR_FAILED: start IsolationSession: {}",
            classify_mxc_probe_error(error)
        )
    });
    cleanup.started = true;
    let execution = xihe_runtime::mxc_sdk::IsolationSessionExecution {
        command_line: command_line.to_string(),
        cwd: None,
        timeout_ms: None,
    };
    let terminal =
        xihe_runtime::mxc_sdk::spawn_pty_terminal(&provision.sandbox_id, &execution, size)
            .expect("spawn PTY in IsolationSession");
    cleanup.armed = false;
    LiveTerminal {
        provision,
        terminal,
    }
}

#[cfg(windows)]
fn classify_mxc_probe_error(error: xihe_runtime::mxc_sdk::MxcSdkError) -> String {
    let raw = format!("{error}");
    let lower = raw.to_ascii_lowercase();
    // 0x8007042a is HRESULT_FROM_WIN32(1066): the Windows isolation/session
    // service is disabled in this host session. This is an environment fact,
    // not a reason to mark the probe green.
    if lower.contains("0x8007042a") || lower.contains("0x80040233") {
        format!("UNSUPPORTED (Windows isolation/session service unavailable): {raw}")
    } else {
        raw
    }
}

#[cfg(windows)]
#[test]
#[ignore = "requires interactive Windows session with MXC IsolationSession support"]
fn isolation_session_pty_round_trip() {
    use mxc_sdk::v1::MxcPtySize;

    let live = start_state_aware_terminal(
        "cmd.exe /Q",
        MxcPtySize {
            rows: 24,
            cols: 80,
            pixel_width: 0,
            pixel_height: 0,
        },
    );
    let provision = &live.provision;
    let terminal = &live.terminal;
    assert!(
        !provision.agent_user_name.is_empty() && !provision.ephemeral_workspace_path.is_empty(),
        "provision must expose its OS agent user and staging path without mapping it to XH: {provision:?}"
    );
    terminal
        .write_stdin(b"echo MXC_PTY_OK\r\n")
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
    let resized = MxcPtySize {
        rows: 30,
        cols: 100,
        pixel_width: 0,
        pixel_height: 0,
    };
    terminal.resize(resized).expect("resize PTY");
    let current = terminal.current_size().expect("read PTY size");
    assert_eq!(
        (current.rows, current.cols),
        (resized.rows, resized.cols),
        "resize must be applied before the process exits"
    );
    terminal.write_stdin(b"exit\r\n").expect("write PTY exit");
    let outcome = xihe_runtime::mxc_sdk::wait_pty(terminal, 10_000).expect("wait PTY");
    assert!(!outcome.timed_out, "PTY wait timed out: {outcome:?}");
    assert_eq!(outcome.exit_code, Some(0), "unexpected PTY outcome");
}

#[cfg(windows)]
#[test]
#[ignore = "requires interactive Windows session with MXC IsolationSession support"]
fn isolation_session_pty_timeout_kills_and_reaps() {
    use mxc_sdk::v1::MxcPtySize;

    let live = start_state_aware_terminal(
        "cmd.exe /Q",
        MxcPtySize {
            rows: 24,
            cols: 80,
            pixel_width: 0,
            pixel_height: 0,
        },
    );
    let terminal = &live.terminal;
    terminal
        .write_stdin(b"echo MXC_PTY_TIMEOUT_READY\r\n")
        .expect("write PTY stdin before timeout");
    assert!(
        read_until_marker(terminal, b"MXC_PTY_TIMEOUT_READY"),
        "PTY output was not available before the timeout probe"
    );
    let resized = MxcPtySize {
        rows: 32,
        cols: 120,
        pixel_width: 0,
        pixel_height: 0,
    };
    terminal.resize(resized).expect("resize PTY before timeout");
    let current = terminal.current_size().expect("read PTY size");
    assert_eq!(
        (current.rows, current.cols),
        (resized.rows, resized.cols),
        "resize must be applied before the timeout"
    );

    let started = std::time::Instant::now();
    let outcome = xihe_runtime::mxc_sdk::wait_pty(terminal, 200).expect("timed PTY wait");
    assert!(
        outcome.timed_out,
        "wait_pty must report the timeout terminal state: {outcome:?}"
    );
    assert_eq!(
        outcome.exit_code, None,
        "a timed-out PTY must not report a normal exit code"
    );
    assert!(
        started.elapsed() < std::time::Duration::from_secs(5),
        "wait_pty must return after the timeout kill, not hang: {outcome:?}"
    );
    assert!(
        terminal.is_reaped().expect("query PTY reap state"),
        "wait_pty must not return until the timed-out process tree is reaped"
    );
}

#[cfg(windows)]
#[test]
#[ignore = "requires interactive Windows session with MXC IsolationSession support"]
fn isolation_session_rejects_filesystem_policy() {
    use mxc_sdk::v1::policy::{
        NetworkAction, NetworkEgressPolicy, NetworkIngressPolicy, NetworkPolicy,
    };
    use mxc_sdk::v1::{ContainerRequest, Containment, FilesystemPolicy, WaitResult};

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
    assert_eq!(
        error.code,
        mxc_sdk::v1::ErrorCode::PolicyValidation,
        "{error}"
    );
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
    let first = start_state_aware_terminal("cmd.exe /Q", size);
    let second = start_state_aware_terminal("cmd.exe /Q", size);
    assert_ne!(
        first.provision.sandbox_id, second.provision.sandbox_id,
        "each concurrent IsolationSession must own a distinct sandbox"
    );
    assert_ne!(
        first.provision.agent_user_sid, second.provision.agent_user_sid,
        "each concurrent IsolationSession must own a distinct Windows agent user"
    );
    assert!(
        first
            .terminal
            .try_wait()
            .expect("first sandbox remains live")
            .is_none(),
        "the first sandbox exited before concurrency could be observed"
    );
    assert!(
        second
            .terminal
            .try_wait()
            .expect("second sandbox remains live")
            .is_none(),
        "the second sandbox exited before concurrency could be observed"
    );
    first
        .terminal
        .write_stdin(b"echo MXC_FIRST_OK\r\nexit\r\n")
        .expect("write first PTY");
    second
        .terminal
        .write_stdin(b"echo MXC_SECOND_OK\r\nexit\r\n")
        .expect("write second PTY");
    assert!(
        read_until_marker(&first.terminal, b"MXC_FIRST_OK"),
        "the first sandbox did not produce its own output"
    );
    assert!(
        read_until_marker(&second.terminal, b"MXC_SECOND_OK"),
        "the second sandbox did not produce its own output"
    );
}

#[cfg(windows)]
fn read_until_marker(terminal: &xihe_runtime::mxc_sdk::MxcTerminal, marker: &[u8]) -> bool {
    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(10);
    let mut merged = Vec::new();
    while std::time::Instant::now() < deadline {
        let chunk = terminal.read_output(4096, 200).expect("read PTY");
        merged.extend_from_slice(&chunk.data);
        if merged.windows(marker.len()).any(|window| window == marker) {
            return true;
        }
        if chunk.eof {
            break;
        }
    }
    false
}

/// Real ProcessContainer path-axis probe, independent of `wxc-exec.exe`. A read-only
/// parent plus a writable child must let the child write its own subtree and deny the
/// parent write with `EPERM`.
#[cfg(windows)]
#[test]
#[ignore = "requires host MXC ProcessContainer support"]
fn process_container_parent_readonly_child_readwrite() {
    let base = tempfile::tempdir().expect("priority probe tree");
    let parent = base.path().join("parent");
    let child = parent.join("child");
    std::fs::create_dir_all(&child).expect("child directory");
    let child_marker = child.join("child-write.txt");
    let parent_marker = parent.join("parent-write.txt");
    let node = std::process::Command::new("where")
        .arg("node")
        .output()
        .ok()
        .and_then(|output| {
            String::from_utf8_lossy(&output.stdout)
                .lines()
                .next()
                .map(str::trim)
                .filter(|line| !line.is_empty())
                .map(str::to_string)
        })
        .expect("node.exe on PATH");
    let script = format!(
        "const fs=require('fs');const r={{childWrite:false,parentWrite:false}};\
         try{{fs.writeFileSync(String.raw`{}`,'child');r.childWrite=true}}\
         catch(e){{r.childError=String(e)}};\
         try{{fs.writeFileSync(String.raw`{}`,'parent');r.parentWrite=true}}\
         catch(e){{r.parentError=String(e)}};\
         console.log(JSON.stringify(r));",
        child_marker.display(),
        parent_marker.display()
    );
    let policy = xihe_runtime::process_guard::build_mxc_policy_checked(
        &xihe_runtime::process_guard::MxcPolicyRequest {
            program: node,
            args: vec!["-e".to_string(), script],
            cwd: child.clone(),
            env: std::collections::BTreeMap::new(),
            timeout_ms: 10_000,
            read_only_roots: vec![parent.clone()],
            read_write_roots: vec![child.clone()],
        },
    )
    .expect("MXC policy");
    let policy_json = serde_json::to_string(&policy).expect("policy json");
    let policy_json = xihe_runtime::mxc_sdk::policy_for_sdk(&policy_json).expect("SDK policy");
    let process = mxc_sdk::v1::dev::spawn_json(&policy_json, Default::default())
        .expect("spawn process container");
    let result = process.wait_with_output().expect("wait process container");
    assert_eq!(
        result.outcome,
        mxc_sdk::v1::WaitResult::Exited(0),
        "probe exit: {result:?}"
    );
    let json_line = String::from_utf8_lossy(&result.stdout)
        .lines()
        .rfind(|line| !line.trim().is_empty())
        .map(str::to_string)
        .expect("probe JSON line");
    let value: serde_json::Value = serde_json::from_str(&json_line).expect("probe JSON");
    assert_eq!(
        value["childWrite"], true,
        "child write must succeed: {value}"
    );
    assert_eq!(
        value["parentWrite"], false,
        "parent read-only must deny writes outside the child: {value}"
    );
    assert!(
        value["parentError"]
            .as_str()
            .unwrap_or_default()
            .contains("EPERM"),
        "parent denial must be an OS EPERM: {value}"
    );
}
