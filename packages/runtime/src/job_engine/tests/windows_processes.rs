use super::*;

#[test]
fn mxc_sdk_job_runs_in_process_and_captures_output() {
    let root = temp_root("mxc-sdk-job");
    let engine = JobEngine::new("boot-sdk", root.clone());
    let policy_dir = root.join("policy");
    std::fs::create_dir_all(&policy_dir).expect("policy dir");
    let policy =
        crate::process_guard::build_mxc_policy_checked(&crate::process_guard::MxcPolicyRequest {
            program: "cmd.exe".to_string(),
            args: vec!["/C".to_string(), "echo MXC_SDK_JOB_OK".to_string()],
            cwd: std::env::temp_dir(),
            env: BTreeMap::new(),
            timeout_ms: 10_000,
            read_only_roots: vec![std::env::temp_dir()],
            read_write_roots: Vec::new(),
        })
        .expect("mxc policy");
    let policy_path = policy_dir.join("policy.json");
    std::fs::write(
        &policy_path,
        serde_json::to_vec(&policy).expect("policy bytes"),
    )
    .expect("write policy");
    let plan = LaunchPlan {
        backend_kind: "windows-mxc".to_string(),
        backend_revision: "test".to_string(),
        program: "wxc-exec.exe".to_string(),
        args: vec![policy_path.to_string_lossy().into_owned()],
        cwd: Some(std::env::temp_dir()),
        env: BTreeMap::new(),
        timeout_ms: 10_000,
        shell: false,
        grants: FilesystemPolicy {
            read_only_roots: Vec::new(),
            read_write_roots: vec![std::env::temp_dir()],
        },
        policy_artifact: Some(policy_path),
        mxc_sdk: Some(crate::job_engine::MxcSdkPlan {
            containment: crate::job_engine::MxcContainment::ProcessContainer,
        }),
    };
    let handle = engine.start("mxc-sdk-job", plan).expect("start sdk job");
    assert_eq!(handle.backend_kind, "windows-mxc");
    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(15);
    loop {
        let snapshot = engine.snapshot("mxc-sdk-job").expect("snapshot");
        if snapshot.status.is_terminal() {
            assert!(
                matches!(snapshot.status, JobStatus::Succeeded),
                "unexpected sdk job status: {snapshot:?}"
            );
            break;
        }
        assert!(
            std::time::Instant::now() < deadline,
            "sdk job did not finish: {snapshot:?}"
        );
        std::thread::sleep(std::time::Duration::from_millis(20));
    }
    let output = engine
        .read_output("mxc-sdk-job", "stdout", Some(0), Some(4096))
        .expect("read sdk job output");
    assert!(
        output.data.contains("MXC_SDK_JOB_OK"),
        "sdk job output missing marker: {:?}",
        output.data
    );
    let _ = engine.cleanup("mxc-sdk-job");
}

#[test]
#[allow(unsafe_code)]
fn mxc_sdk_child_does_not_inherit_reserved_service_credentials() {
    static ENV_LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());
    let _guard = ENV_LOCK.lock().expect("env lock");
    struct Restore(Vec<(&'static str, Option<std::ffi::OsString>)>);
    impl Drop for Restore {
        #[allow(unsafe_code)]
        fn drop(&mut self) {
            for (key, value) in self.0.drain(..) {
                unsafe {
                    match value {
                        Some(value) => std::env::set_var(key, value),
                        None => std::env::remove_var(key),
                    }
                }
            }
        }
    }
    let sentinels = ["XIHE_RUNTIME_INBOUND_TOKEN", "XIHE_OPERATOR_TOKEN"];
    let _restore = Restore(
        sentinels
            .iter()
            .map(|key| (*key, std::env::var_os(key)))
            .collect(),
    );
    for key in sentinels {
        unsafe { std::env::set_var(key, "mxc-test-sentinel-not-a-secret") };
    }

    let root = temp_root("mxc-sdk-env");
    let engine = JobEngine::new("boot-sdk-env", root.clone());
    let policy_dir = root.join("policy");
    std::fs::create_dir_all(&policy_dir).expect("policy dir");
    let policy =
        crate::process_guard::build_mxc_policy_checked(&crate::process_guard::MxcPolicyRequest {
            program: "cmd.exe".to_string(),
            args: vec!["/C".to_string(), "set".to_string()],
            cwd: std::env::temp_dir(),
            env: BTreeMap::new(),
            timeout_ms: 10_000,
            read_only_roots: vec![std::env::temp_dir()],
            read_write_roots: Vec::new(),
        })
        .expect("mxc policy");
    let policy_path = policy_dir.join("policy.json");
    std::fs::write(
        &policy_path,
        serde_json::to_vec(&policy).expect("policy bytes"),
    )
    .expect("write policy");
    let plan = LaunchPlan {
        backend_kind: "windows-mxc".to_string(),
        backend_revision: "test".to_string(),
        program: "wxc-exec.exe".to_string(),
        args: vec![policy_path.to_string_lossy().into_owned()],
        cwd: Some(std::env::temp_dir()),
        env: BTreeMap::new(),
        timeout_ms: 10_000,
        shell: false,
        grants: FilesystemPolicy {
            read_only_roots: Vec::new(),
            read_write_roots: vec![std::env::temp_dir()],
        },
        policy_artifact: Some(policy_path),
        mxc_sdk: Some(crate::job_engine::MxcSdkPlan {
            containment: crate::job_engine::MxcContainment::ProcessContainer,
        }),
    };
    engine.start("mxc-sdk-env", plan).expect("start sdk job");
    let snapshot = wait_terminal(&engine, "mxc-sdk-env");
    assert_eq!(snapshot.status, JobStatus::Succeeded, "{snapshot:?}");
    let output = engine
        .read_output("mxc-sdk-env", "stdout", Some(0), Some(64 * 1024))
        .expect("read sdk env output")
        .data;
    let dumped_keys = output
        .lines()
        .filter_map(|line| line.split_once('=').map(|(key, _)| key))
        .collect::<Vec<_>>();
    assert!(
        dumped_keys
            .iter()
            .any(|key| key.eq_ignore_ascii_case("PATH")),
        "MXC child lost PATH: {output:?}"
    );
    assert!(
        !dumped_keys
            .iter()
            .any(|key| crate::security_defaults::is_reserved_service_secret_key(key)),
        "a reserved XIHE service credential reached the MXC child: {output:?}"
    );
    let _ = engine.cleanup("mxc-sdk-env");
}

#[test]
fn mxc_sdk_job_cancel_kills_the_live_process() {
    let root = temp_root("mxc-sdk-cancel");
    let engine = JobEngine::new("boot-sdk-cancel", root.clone());
    let policy_dir = root.join("policy");
    std::fs::create_dir_all(&policy_dir).expect("policy dir");
    let policy =
        crate::process_guard::build_mxc_policy_checked(&crate::process_guard::MxcPolicyRequest {
            program: "powershell.exe".to_string(),
            args: vec![
                "-NoProfile".to_string(),
                "-Command".to_string(),
                "Start-Sleep -Seconds 60".to_string(),
            ],
            cwd: std::env::temp_dir(),
            env: BTreeMap::new(),
            timeout_ms: 60_000,
            read_only_roots: vec![std::env::temp_dir()],
            read_write_roots: Vec::new(),
        })
        .expect("mxc policy");
    let policy_path = policy_dir.join("policy.json");
    std::fs::write(
        &policy_path,
        serde_json::to_vec(&policy).expect("policy bytes"),
    )
    .expect("write policy");
    let plan = LaunchPlan {
        backend_kind: "windows-mxc".to_string(),
        backend_revision: "test".to_string(),
        program: "mxc-sdk".to_string(),
        args: vec![policy_path.to_string_lossy().into_owned()],
        cwd: Some(std::env::temp_dir()),
        env: BTreeMap::new(),
        timeout_ms: 60_000,
        shell: false,
        grants: FilesystemPolicy {
            read_only_roots: Vec::new(),
            read_write_roots: vec![std::env::temp_dir()],
        },
        policy_artifact: Some(policy_path),
        mxc_sdk: Some(crate::job_engine::MxcSdkPlan {
            containment: crate::job_engine::MxcContainment::ProcessContainer,
        }),
    };
    engine.start("mxc-sdk-cancel", plan).expect("start sdk job");
    std::thread::sleep(std::time::Duration::from_millis(150));
    let observed = engine.snapshot("mxc-sdk-cancel").expect("snapshot");
    if observed.status != JobStatus::Running {
        let stdout = engine
            .read_output("mxc-sdk-cancel", "stdout", Some(0), Some(4096))
            .map(|chunk| chunk.data)
            .unwrap_or_default();
        let stderr = engine
            .read_output("mxc-sdk-cancel", "stderr", Some(0), Some(4096))
            .map(|chunk| chunk.data)
            .unwrap_or_default();
        panic!("sdk job exited before cancel: {observed:?} stdout={stdout:?} stderr={stderr:?}");
    }
    let cancel = engine.cancel("mxc-sdk-cancel").expect("cancel sdk job");
    assert_eq!(cancel.outcome, CancelOutcome::Cancelled, "{cancel:?}");
    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(10);
    loop {
        let snapshot = engine.snapshot("mxc-sdk-cancel").expect("snapshot");
        if snapshot.status == JobStatus::Cancelled {
            break;
        }
        assert_eq!(
            snapshot.status,
            JobStatus::Running,
            "unexpected sdk cancel status: {snapshot:?}"
        );
        assert!(
            std::time::Instant::now() < deadline,
            "sdk cancel did not converge: {snapshot:?}"
        );
        std::thread::sleep(std::time::Duration::from_millis(25));
    }
    let _ = engine.cleanup("mxc-sdk-cancel");
}

fn plan_for(arguments: &[&str], timeout_ms: u64) -> LaunchPlan {
    let root = std::env::temp_dir();
    // windows-host plans must carry a policy artifact; the
    // engine fails closed without one (see job_policy::enforce).
    // Unique sub-directory: several tests call plan_for concurrently and a
    // shared artifact path would be read mid-write (malformed => denied).
    let artifact_dir = root.join(format!("host-policy-{}", uuid::Uuid::new_v4()));
    let policy_artifact = crate::job_policy::write_artifact(
        &crate::job_policy::HostJobPolicy {
            read_write_roots: vec![root.clone()],
            ..Default::default()
        },
        &artifact_dir,
    )
    .expect("host policy artifact");
    LaunchPlan {
        backend_kind: "windows-host".to_string(),
        backend_revision: "test".to_string(),
        program: "cmd".to_string(),
        args: arguments.iter().map(|value| value.to_string()).collect(),
        cwd: Some(root.clone()),
        env: BTreeMap::new(),
        timeout_ms,
        shell: false,
        grants: FilesystemPolicy {
            read_only_roots: Vec::new(),
            read_write_roots: vec![root],
        },
        policy_artifact: Some(policy_artifact),
        mxc_sdk: None,
    }
}

fn wait_terminal(engine: &JobEngine, job_id: &str) -> JobSnapshot {
    let started = std::time::Instant::now();
    loop {
        let snapshot = engine.snapshot(job_id).expect("snapshot");
        if snapshot.status.is_terminal() {
            return snapshot;
        }
        assert!(
            started.elapsed() < Duration::from_secs(20),
            "job {job_id} did not reach a terminal state"
        );
        std::thread::sleep(Duration::from_millis(20));
    }
}

#[test]
fn start_captures_output_and_exit_code() {
    let engine = JobEngine::new("boot-test", temp_root("start"));
    let job_id = uuid::Uuid::new_v4().to_string();
    let handle = engine
        .start(&job_id, plan_for(&["/C", "echo hello & exit 3"], 0))
        .expect("start");
    assert!(!handle.opaque_handle_id.is_empty());
    assert_eq!(handle.runtime_boot_id, "boot-test");
    let snapshot = wait_terminal(&engine, &job_id);
    assert_eq!(snapshot.status, JobStatus::Failed);
    assert_eq!(snapshot.exit_code, Some(3));
    let chunk = engine
        .read_output(&job_id, "stdout", Some(0), None)
        .expect("output");
    assert!(chunk.data.contains("hello"));
    let cleanup = engine.cleanup(&job_id).expect("cleanup");
    assert_eq!(cleanup.outcome, CleanupOutcome::Completed);
    assert!(!engine.output_root().join(sanitize_job_id(&job_id)).exists());
}

#[test]
fn reachable_handle_reports_running_and_succeeded() {
    let engine = JobEngine::new("boot-test", temp_root("success"));
    let job_id = uuid::Uuid::new_v4().to_string();
    engine
        .start(&job_id, plan_for(&["/C", "exit 0"], 0))
        .expect("start");
    let snapshot = wait_terminal(&engine, &job_id);
    assert_eq!(snapshot.status, JobStatus::Succeeded);
    assert_eq!(snapshot.exit_code, Some(0));
    let cleanup = engine.cleanup(&job_id).expect("cleanup");
    assert_eq!(cleanup.outcome, CleanupOutcome::Completed);
}

#[test]
fn duplicate_start_is_idempotent() {
    let engine = JobEngine::new("boot-test", temp_root("idempotent"));
    let job_id = uuid::Uuid::new_v4().to_string();
    let first = engine
        .start(&job_id, plan_for(&["/C", "ping -n 3 127.0.0.1 > nul"], 0))
        .expect("start");
    let second = engine
        .start(&job_id, plan_for(&["/C", "exit 0"], 0))
        .expect("start again");
    assert_eq!(first.opaque_handle_id, second.opaque_handle_id);
    let cancel = engine.cancel(&job_id).expect("cancel");
    assert_eq!(cancel.outcome, CancelOutcome::Cancelled);
    assert!(cancel.changed);
    engine.cleanup(&job_id).expect("cleanup");
}

#[test]
fn cancel_after_terminal_is_already_terminal() {
    let engine = JobEngine::new("boot-test", temp_root("terminal"));
    let job_id = uuid::Uuid::new_v4().to_string();
    engine
        .start(&job_id, plan_for(&["/C", "exit 0"], 0))
        .expect("start");
    wait_terminal(&engine, &job_id);
    let cancel = engine.cancel(&job_id).expect("cancel");
    assert_eq!(cancel.outcome, CancelOutcome::AlreadyTerminal);
    assert!(!cancel.changed);
    engine.cleanup(&job_id).expect("cleanup");
}

#[test]
fn cancel_missing_handle_is_not_found() {
    let engine = JobEngine::new("boot-test", temp_root("missing"));
    match engine.cancel("missing-job") {
        Err(JobEngineError::NotFound) => {}
        other => panic!("expected not found, got {other:?}"),
    }
}

#[test]
fn timeout_maps_to_timed_out() {
    let engine = JobEngine::new("boot-test", temp_root("timeout"));
    let job_id = uuid::Uuid::new_v4().to_string();
    engine
        .start(
            &job_id,
            plan_for(&["/C", "ping -n 30 127.0.0.1 > nul"], 400),
        )
        .expect("start");
    let snapshot = wait_terminal(&engine, &job_id);
    assert_eq!(snapshot.status, JobStatus::TimedOut);
    engine.cleanup(&job_id).expect("cleanup");
}

#[test]
fn cwd_through_a_directory_link_escape_fails_closed() {
    // A junction/symlink inside the workspace must not let a job run
    // outside the grants: the engine canonicalizes before comparing.
    let root = temp_root("link-escape");
    let outside = temp_root("link-outside");
    let link = root.join("escape");
    let linked = {
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;

            let status = std::process::Command::new("cmd")
                .args([
                    "/C",
                    "mklink",
                    "/J",
                    &link.to_string_lossy(),
                    &outside.to_string_lossy(),
                ])
                .creation_flags(0x0800_0000)
                .stdout(std::process::Stdio::null())
                .stderr(std::process::Stdio::null())
                .status();
            status.map(|value| value.success()).unwrap_or(false)
        }
        #[cfg(not(windows))]
        {
            std::os::unix::fs::symlink(&outside, &link).is_ok()
        }
    };
    assert!(linked, "could not create the escape link");
    let engine = JobEngine::new("boot-test", temp_root("link-escape-jobs"));
    let job_id = uuid::Uuid::new_v4().to_string();
    let mut plan = plan_for(&["/C", "exit 0"], 0);
    plan.cwd = Some(link.clone());
    plan.grants = FilesystemPolicy {
        read_only_roots: Vec::new(),
        read_write_roots: vec![root.clone()],
    };
    match engine.start(&job_id, plan) {
        Err(JobEngineError::InvalidPath(_)) => {}
        other => panic!("expected fail-closed for a linked cwd, got {other:?}"),
    }
    assert_eq!(engine.active_count(), 0);
    let _ = fs::remove_dir(&link);
}

#[test]
fn cwd_outside_grants_fails_closed() {
    let engine = JobEngine::new("boot-test", temp_root("grant"));
    let job_id = uuid::Uuid::new_v4().to_string();
    let mut plan = plan_for(&["/C", "exit 0"], 0);
    plan.grants = FilesystemPolicy {
        read_only_roots: Vec::new(),
        read_write_roots: vec![std::env::temp_dir().join("definitely-not-this-tree")],
    };
    match engine.start(&job_id, plan) {
        Err(JobEngineError::InvalidPath(_)) => {}
        other => panic!("expected fail-closed, got {other:?}"),
    }
    assert_eq!(engine.active_count(), 0);
}

#[test]
fn missing_host_policy_artifact_fails_closed_with_policy_denied() {
    // "windows-host" must never launch without an artifact, and
    // the refusal must be a policy code, not RUNTIME_UNAVAILABLE.
    let engine = JobEngine::new("boot-test", temp_root("no-artifact"));
    let job_id = uuid::Uuid::new_v4().to_string();
    let mut plan = plan_for(&["/C", "exit 0"], 0);
    plan.policy_artifact = None;
    let error = engine.start(&job_id, plan).expect_err("must fail closed");
    assert_eq!(error.code(), "POLICY_DENIED");
    assert_ne!(error.code(), "RUNTIME_UNAVAILABLE");
    assert_eq!(engine.active_count(), 0, "no job may be registered");
}

#[test]
fn plan_env_outside_the_artifact_allowlist_fails_closed() {
    let engine = JobEngine::new("boot-test", temp_root("env-grant"));
    let job_id = uuid::Uuid::new_v4().to_string();
    let mut plan = plan_for(&["/C", "exit 0"], 0);
    plan.env
        .insert("XIHE_ENGINE_TEST_VALUE".to_string(), "leak".to_string());
    let error = engine.start(&job_id, plan).expect_err("must fail closed");
    assert_eq!(error.code(), "POLICY_DENIED");
    assert!(error.reason().contains("env key not allowed"));
    assert_eq!(engine.active_count(), 0);
}

#[test]
#[allow(unsafe_code)]
fn host_job_child_never_sees_parent_only_environment() {
    static ENV_LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());
    let _guard = ENV_LOCK.lock().expect("env lock");
    struct Restore(Vec<(&'static str, Option<std::ffi::OsString>)>);
    impl Drop for Restore {
        #[allow(unsafe_code)]
        fn drop(&mut self) {
            for (key, value) in self.0.drain(..) {
                unsafe {
                    match value {
                        Some(value) => std::env::set_var(key, value),
                        None => std::env::remove_var(key),
                    }
                }
            }
        }
    }
    let sentinels = ["XIHE_RUNTIME_INBOUND_TOKEN", "XIHE_OPERATOR_TOKEN"];
    let _restore = Restore(
        sentinels
            .iter()
            .map(|key| (*key, std::env::var_os(key)))
            .collect(),
    );
    for key in sentinels {
        unsafe { std::env::set_var(key, "runtime-test-sentinel-not-a-secret") };
    }

    // Real spawn: the child writes its own environment to a file; reserved
    // service credentials and parent-only keys must be absent while PATH
    // (allowlisted) survives.
    let parent_only = ["USERPROFILE", "APPDATA", "LOCALAPPDATA", "CARGO_HOME"]
        .into_iter()
        .find(|key| {
            std::env::var_os(key).is_some()
                && !crate::plugin::spec::INHERITED_ENV_KEYS.contains(key)
        })
        .expect("a parent-only env key must exist for this assertion");
    let root = temp_root("child-env");
    std::fs::create_dir_all(&root).expect("root");
    let engine = JobEngine::new("boot-test", temp_root("child-env-jobs"));
    let job_id = uuid::Uuid::new_v4().to_string();
    let mut plan = plan_for(&["/C", "set > child-env.txt"], 0);
    plan.cwd = Some(root.clone());
    plan.grants = FilesystemPolicy {
        read_only_roots: Vec::new(),
        read_write_roots: vec![root.clone()],
    };
    engine.start(&job_id, plan).expect("start");
    let snapshot = wait_terminal(&engine, &job_id);
    assert_eq!(snapshot.status, JobStatus::Succeeded);
    let dump = std::fs::read_to_string(root.join("child-env.txt")).expect("child env dump");
    assert!(
        !dump
            .to_ascii_uppercase()
            .contains(&format!("{parent_only}=")),
        "parent-only env {parent_only} leaked into the child"
    );
    let dumped_keys = dump
        .lines()
        .filter_map(|line| line.split_once('=').map(|(key, _)| key))
        .collect::<Vec<_>>();
    assert!(
        !dumped_keys
            .iter()
            .any(|key| crate::security_defaults::is_reserved_service_secret_key(key)),
        "a reserved XIHE service credential reached the child"
    );
    assert!(
        dump.to_ascii_uppercase().contains("PATH="),
        "PATH must survive"
    );
    engine.cleanup(&job_id).expect("cleanup");
}

#[test]
fn reserved_service_credentials_are_rejected_even_when_policy_allows_them() {
    let root = temp_root("reserved-env");
    std::fs::create_dir_all(&root).expect("root");
    let artifact = crate::job_policy::write_artifact(
        &crate::job_policy::HostJobPolicy {
            read_write_roots: vec![std::env::temp_dir()],
            env_allowlist: ["XIHE_RUNTIME_INBOUND_TOKEN".to_string()]
                .into_iter()
                .collect(),
            ..Default::default()
        },
        &root,
    )
    .expect("artifact");
    let engine = JobEngine::new("boot-test", temp_root("reserved-env-jobs"));
    let job_id = uuid::Uuid::new_v4().to_string();
    let mut plan = plan_for(&["/C", "exit 0"], 0);
    plan.policy_artifact = Some(artifact);
    plan.env.insert(
        "XIHE_RUNTIME_INBOUND_TOKEN".to_string(),
        "must-not-cross".to_string(),
    );
    let error = engine.start(&job_id, plan).expect_err("must fail closed");
    assert_eq!(error.code(), "POLICY_DENIED");
    assert!(
        error.reason().contains("internal service credential"),
        "unexpected denial: {}",
        error.reason()
    );
    assert_eq!(engine.active_count(), 0);
}

#[test]
fn mxc_policy_without_env_gets_a_replacement_allowlist() {
    let policy = serde_json::json!({
        "version": "0.8.0-alpha",
        "process": {"commandLine": "cmd /C exit 0", "cwd": "C:\\ws", "timeout": 1000}
    });
    let hardened = super::harden_mxc_policy_env(&policy.to_string()).expect("hardened");
    let parsed: serde_json::Value = serde_json::from_str(&hardened).expect("json");
    let entries = parsed["process"]["env"]
        .as_array()
        .expect("replacement env must always be present");
    let keys = entries
        .iter()
        .filter_map(|entry| entry.as_str())
        .filter_map(|entry| entry.split_once('=').map(|(key, _)| key))
        .collect::<Vec<_>>();
    #[cfg(windows)]
    {
        assert!(keys.iter().any(|key| key.eq_ignore_ascii_case("PATH")));
        assert!(
            keys.iter()
                .any(|key| key.eq_ignore_ascii_case("SystemRoot"))
        );
    }
    assert!(
        !keys
            .iter()
            .any(|key| crate::security_defaults::is_reserved_service_secret_key(key))
    );
}

#[test]
fn mxc_policy_with_reserved_env_is_denied() {
    let policy = serde_json::json!({
        "version": "0.8.0-alpha",
        "process": {
            "commandLine": "cmd /C exit 0",
            "cwd": "C:\\ws",
            "timeout": 1000,
            "env": ["PATH=C:\\Windows", "XIHE_OPERATOR_TOKEN=must-not-cross"]
        }
    });
    let error = super::harden_mxc_policy_env(&policy.to_string())
        .expect_err("reserved MXC policy env must fail closed");
    assert_eq!(error.code(), "POLICY_DENIED");
    assert!(
        error.reason().contains("internal service credential"),
        "unexpected denial: {}",
        error.reason()
    );
}

#[test]
fn reap_expired_removes_output_dirs() {
    let engine = JobEngine::new("boot-test", temp_root("reap"));
    let job_id = uuid::Uuid::new_v4().to_string();
    engine
        .start(&job_id, plan_for(&["/C", "exit 0"], 0))
        .expect("start");
    wait_terminal(&engine, &job_id);
    let dir = engine.output_root().join(sanitize_job_id(&job_id));
    assert!(dir.exists());
    // Freshly finished jobs stay until the TTL elapses.
    assert_eq!(engine.reap_expired(), 0);
    assert_eq!(engine.reap_orphan_output_dirs(), 0);
    engine.cleanup(&job_id).expect("cleanup");
    assert!(!dir.exists());
}

#[test]
fn orphan_output_dirs_are_reclaimed() {
    let root = temp_root("orphan");
    let orphan = root.join("dead-job");
    fs::create_dir_all(&orphan).expect("orphan dir");
    let engine = JobEngine::new("boot-test", root);
    assert_eq!(engine.reap_orphan_output_dirs(), 1);
    assert!(!orphan.exists());
}
