    /// and silently *returning* from the test reported "passed" for a boundary nobody measured.
    /// `#[ignore]` shows up in the test summary; this helper turns a missing env var into one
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

    /// task-839: pin the Win32 value, not a comment. If this changes, the four
    /// spawn sites would silently start attaching consoles again.
    #[cfg(windows)]
    #[test]
    fn create_no_window_flag_is_the_win32_value() {
        assert_eq!(super::CREATE_NO_WINDOW, 0x0800_0000);
    }

    /// task-839 tripwire: a constant test cannot tell whether a spawn site used
    /// it, so scan this module's source and require exactly three window-less
    /// call sites -- `execute_host`, the `taskkill` in
    /// `terminate_process_tree`, and `run_mxc_probe_command`. D-1985 moved
    /// `execute_mxc` in-process, so a fourth spawn site is a regression.
    /// The needle is concatenated so this test's own source cannot match.
    #[cfg(windows)]
    #[test]
    fn every_windows_spawn_site_applies_create_no_window() {
        // task-1331: the module split across `process_guard.rs` + `process_guard/probe.rs`,
        // so the tripwire scans both files; the expected count is unchanged.
        let source = [
            include_str!("../process_guard.rs"),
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

    /// task-820: lock the probe budget to the measured cold-start distribution,
    /// not just to a comment. The evidence run measured cold 4-way p95 1051 ms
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

    /// BL-606 regression: a failed `terminate_process_tree` must not replace the timeout error.
    ///
    /// Two-directional judgement (task-29 card): green on patch B, red on the unfixed code
    /// (`terminate_process_tree(pid).await?` => the caller sees `ProcessTreeCleanupFailed`).
    /// The seam-consumption assertion is not decoration: a seam that never fired would make the
    /// "original error survived" assertion pass for the wrong reason, which is exactly the trap
    /// BL-363's `terminate=0` run fell into.
    #[cfg(windows)]
    #[tokio::test]
    async fn cleanup_failure_keeps_the_timeout_error() {
        let directory = tempfile::tempdir().expect("temporary workspace directory");
        let _injection = super::test_seam::inject(super::RuntimeError::ProcessTreeCleanupFailed {
            detail: "injected by the BL-606 cleanup seam".to_string(),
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
    #[ignore = "needs host MXC SDK; run `cargo test --features mxc-sdk-isolation-session -- --ignored`"]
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
    #[ignore = "needs host MXC SDK; run `cargo test --features mxc-sdk-isolation-session -- --ignored`"]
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
    #[ignore = "needs host MXC SDK; run `cargo test --features mxc-sdk-isolation-session -- --ignored`"]
    async fn mxc_timeout_terminates_the_wrapper_process_tree() {
        let directory = tempfile::tempdir().expect("temporary workspace directory");
        let marker = directory.path().join("delayed-marker.txt");
        // task-1746: the previous `ping -n 6` probe was a false premise. Inside
        // the MXC process container, ping cannot contact the IP driver and
        // exits almost immediately; `& echo` then writes the marker at once.
        // The SDK handle was correct, the "still running" inference was not.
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
    #[ignore = "needs host MXC SDK; run `cargo test --features mxc-sdk-isolation-session -- --ignored`"]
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

    #[test]
    fn mxc_policy_carries_the_verified_field_set() {
        let policy = super::build_mxc_policy(&super::MxcPolicyRequest {
            program: r"C:\tools\node\node.exe".to_string(),
            args: vec!["-e".to_string(), "console.log(1)".to_string()],
            cwd: PathBuf::from(r"C:\ws"),
            env: BTreeMap::new(),
            timeout_ms: 0,
            read_only_roots: Vec::new(),
            read_write_roots: vec![PathBuf::from(r"C:\ws")],
        });
        assert_eq!(policy["containment"], "processcontainer");
        assert_eq!(policy["process"]["timeout"], 86_400_000u64);
        assert!(
            policy["process"]["commandLine"]
                .as_str()
                .unwrap_or_default()
                .contains("node.exe")
        );
        let readonly = policy["filesystem"]["readonlyPaths"]
            .as_array()
            .expect("readonlyPaths");
        assert!(
            readonly
                .iter()
                .any(|value| value.as_str().unwrap_or_default().ends_with("node")),
            "the program directory must be readable: {readonly:?}"
        );
        assert_eq!(policy["fallback"]["allowDaclMutation"], true);
        let capabilities = policy["processContainer"]["capabilities"]
            .as_array()
            .expect("capabilities");
        assert!(capabilities.iter().any(|value| value == "internetClient"));
        assert_eq!(policy["network"]["egress"]["default"], "allow");
        assert_eq!(policy["network"]["ingress"]["hostLoopback"], "allow");
        assert_eq!(policy["ui"]["disable"], false);
    }

    /// task-544: a caller-supplied variable must not open the door to the
    /// Runtime's own environment. Only allowlisted system variables and the
    /// caller's own keys may appear in the policy.
    /// task-545: the tier MXC actually selected must be readable from its own
    /// probe payload, and a downgrade must be distinguishable from the top tier.
    #[test]
    fn mxc_probe_readout_surfaces_the_selected_isolation_tier() {
        let strongest = super::MxcProbeReadout::from_probe_payload(&serde_json::json!({
            "tier": "base-container",
            "needsDaclAugmentation": false,
            "warnings": [],
            "probes": { "baseContainerApiPresent": true }
        }));
        assert_eq!(strongest.tier.as_deref(), Some("base-container"));
        assert!(!strongest.needs_dacl_augmentation);
        assert!(strongest.is_strongest_tier());
        assert!(strongest.degradation_reason().is_none());

        let downgraded = super::MxcProbeReadout::from_probe_payload(&serde_json::json!({
            "tier": "appcontainer",
            "needsDaclAugmentation": true,
            "warnings": ["processmodel.dll missing"],
        }));
        assert_eq!(downgraded.tier.as_deref(), Some("appcontainer"));
        assert!(downgraded.needs_dacl_augmentation);
        assert!(!downgraded.is_strongest_tier());
        let reason = downgraded.degradation_reason().unwrap_or_default();
        assert!(reason.contains("appcontainer"), "{reason}");
        assert!(reason.contains("DACL"), "{reason}");
        assert_eq!(downgraded.warnings.len(), 1);

        let unknown = super::MxcProbeReadout::from_probe_payload(&serde_json::json!({}));
        assert!(unknown.tier.is_none());
        assert!(!unknown.is_strongest_tier());
        assert_eq!(
            unknown.degradation_reason().as_deref(),
            Some("isolation tier unknown")
        );
    }

    /// task-562 tripwire: reports which tier-dependent keys a policy carries.
    /// Empty for everything `build_mxc_policy` produces today.
    /// Policy keys that make the MXC isolation tier depend on the requested
    /// policy (see the `TIER_DEPENDENT` discussion in task-562/task-567). Lives in
    /// the test module because nothing outside these tests may read it — a
    /// crate-level `pub` here would put a test-only constant on the API surface.
    const TIER_DEPENDENT_POLICY_KEYS: &[(&str, &str)] = &[
        ("filesystem", "deniedPaths"),
        ("filesystem", "enumeratePaths"),
        ("processContainer", "captureDenials"),
    ];

    fn tier_dependent_keys(policy: &serde_json::Value) -> Vec<String> {
        TIER_DEPENDENT_POLICY_KEYS
            .iter()
            .filter(|(section, key)| policy.get(*section).and_then(|v| v.get(*key)).is_some())
            .map(|(section, key)| format!("{section}.{key}"))
            .collect()
    }

    /// task-562: the generated MXC policy must not carry `deniedPaths` /
    /// `enumeratePaths` / `captureDenials`.
    ///
    /// Why: those keys make the MXC isolation tier depend on the requested
    /// policy instead of only on host capability (`base_container_runner.rs:643-664`;
    /// official `os-version-support.md:40-43, 51-56`), so one host could run some
    /// jobs on T1 BaseContainer and others on T3 AppContainer + DACL mutation.
    /// Today every job on a host lands on the same tier, which is why per-job tier
    /// logging is not wired (task-545 decision, 2026-11-14).
    ///
    /// If this test fails: re-decide whether per-job tier logging became necessary
    /// (passing `--log-file` in `job_mxc_adapter`) instead of deleting the assertion.
    #[test]
    fn mxc_policy_never_tiers_on_policy_content() {
        let request =
            |env: BTreeMap<String, String>, readonly: Vec<PathBuf>| super::MxcPolicyRequest {
                program: r"C:\\tools\\node\\node.exe".to_string(),
                args: vec!["-e".to_string(), "1".to_string()],
                cwd: PathBuf::from(r"C:\\ws"),
                env,
                timeout_ms: 5_000,
                read_only_roots: readonly,
                read_write_roots: vec![PathBuf::from(r"C:\\ws")],
            };
        let mut with_env = BTreeMap::new();
        with_env.insert("XH_CALLER_MARKER".to_string(), "1".to_string());
        let variants = [
            super::build_mxc_policy(&request(BTreeMap::new(), Vec::new())),
            super::build_mxc_policy(&request(with_env, Vec::new())),
            super::build_mxc_policy(&request(
                BTreeMap::new(),
                vec![PathBuf::from(r"C:\\shared")],
            )),
        ];
        for policy in variants {
            let found = tier_dependent_keys(&policy);
            assert!(
                found.is_empty(),
                "generated MXC policy carries tier-dependent keys {found:?}; see task-562"
            );
        }
    }

    /// task-562 mutation check: the tripwire must fire on a policy that carries
    /// the keys, otherwise it could silently never trigger.
    #[test]
    fn tier_tripwire_detects_a_hand_written_violation() {
        let mut policy = serde_json::json!({
            "filesystem": { "readonlyPaths": [], "readwritePaths": [] },
            "processContainer": { "capabilities": [] },
        });
        policy["filesystem"]["deniedPaths"] = serde_json::json!(["C:/secrets"]);
        policy["filesystem"]["enumeratePaths"] = serde_json::json!(["C:/shared"]);
        policy["processContainer"]["captureDenials"] = serde_json::json!({ "mode": "block" });
        let found = tier_dependent_keys(&policy);
        assert_eq!(
            found,
            vec![
                "filesystem.deniedPaths".to_string(),
                "filesystem.enumeratePaths".to_string(),
                "processContainer.captureDenials".to_string(),
            ]
        );
    }

    #[test]
    fn mxc_policy_env_is_limited_to_the_sandbox_allowlist() {
        let mut caller_env = BTreeMap::new();
        caller_env.insert("XH_CALLER_MARKER".to_string(), "1".to_string());
        let policy = super::build_mxc_policy(&super::MxcPolicyRequest {
            program: r"C:\tools\node\node.exe".to_string(),
            args: Vec::new(),
            cwd: PathBuf::from(r"C:\ws"),
            env: caller_env,
            timeout_ms: 1_000,
            read_only_roots: Vec::new(),
            read_write_roots: vec![PathBuf::from(r"C:\ws")],
        });
        let names = policy["process"]["env"]
            .as_array()
            .expect("caller env must produce a policy env block")
            .iter()
            .map(|entry| {
                let rendered = entry.as_str().unwrap_or_default();
                rendered
                    .split_once('=')
                    .map(|(key, _)| key.to_string())
                    .unwrap_or_default()
            })
            .collect::<Vec<_>>();
        assert!(
            names.iter().any(|name| name == "XH_CALLER_MARKER"),
            "the caller's own variable must survive: {names:?}"
        );
        let unexpected = names
            .iter()
            .filter(|name| {
                name.as_str() != "XH_CALLER_MARKER"
                    && !super::SANDBOX_ENV_ALLOWLIST.contains(&name.as_str())
            })
            .collect::<Vec<_>>();
        assert!(
            unexpected.is_empty(),
            "no host variable outside the sandbox allowlist may cross: {unexpected:?}"
        );
        let sensitive = names
            .iter()
            .filter(|name| {
                let upper = name.to_ascii_uppercase();
                ["KEY", "TOKEN", "SECRET", "PASSWORD", "DSN", "CREDENTIAL"]
                    .iter()
                    .any(|needle| upper.contains(needle))
            })
            .collect::<Vec<_>>();
        assert!(
            sensitive.is_empty(),
            "policy env must not carry credential-shaped names: {sensitive:?}"
        );
    }

    #[test]
    fn mxc_policy_keeps_the_requested_timeout() {
        let policy = super::build_mxc_policy(&super::MxcPolicyRequest {
            program: "wxc-exec.exe".to_string(),
            args: Vec::new(),
            cwd: PathBuf::from(r"C:\ws"),
            env: BTreeMap::new(),
            timeout_ms: 12_345,
            read_only_roots: Vec::new(),
            read_write_roots: vec![PathBuf::from(r"C:\ws")],
        });
        assert_eq!(policy["process"]["timeout"], 12_345u64);
    }

    #[cfg(windows)]
    #[tokio::test]
    async fn host_execution_caps_output_and_flags_truncation() {
        let directory = tempfile::tempdir().expect("temporary workspace directory");
        let result = super::execute(super::ProcessRequest {
            contract_version: CONTRACT_VERSION.to_string(),
            backend_kind: Some("windows-host".to_string()),
            backend_revision: Some("builtin".to_string()),
            execution_mode: "windows-host".to_string(),
            program: "cmd.exe".to_string(),
            args: vec![
                "/C".to_string(),
                "for /L %i in (1,1,2000) do @echo 0123456789012345678901234567890123456789"
                    .to_string(),
            ],
            cwd: Some(directory.path().to_path_buf()),
            env: BTreeMap::new(),
            filesystem: super::FilesystemPolicy {
                read_only_roots: Vec::new(),
                read_write_roots: vec![directory.path().to_path_buf()],
            },
            timeout_ms: 30_000,
            shell: false,
            output_limit_bytes: Some(4096),
        })
        .await
        .expect("host execution");
        assert!(result.stdout_truncated, "80 KB of output must be capped");
        assert!(result.stdout.len() <= 4096);
        assert!(!result.stderr_truncated);
    }
