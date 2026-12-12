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

/// The tier MXC actually selected must be readable from its own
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

/// Policy keys that make the MXC isolation tier depend on the requested
/// policy. Lives in the test module because nothing outside these tests may
/// read it — a crate-level `pub` here would put a test-only constant on the
/// API surface.
const TIER_DEPENDENT_POLICY_KEYS: &[(&str, &str)] = &[
    ("filesystem", "deniedPaths"),
    ("filesystem", "enumeratePaths"),
    ("processContainer", "captureDenials"),
];

/// Reports which tier-dependent keys a policy carries.
/// Empty for everything `build_mxc_policy` produces today.
fn tier_dependent_keys(policy: &serde_json::Value) -> Vec<String> {
    TIER_DEPENDENT_POLICY_KEYS
        .iter()
        .filter(|(section, key)| policy.get(*section).and_then(|v| v.get(*key)).is_some())
        .map(|(section, key)| format!("{section}.{key}"))
        .collect()
}

/// The generated MXC policy must not carry `deniedPaths` /
/// `enumeratePaths` / `captureDenials`.
///
/// Why: those keys make the MXC isolation tier depend on the requested
/// policy instead of only on host capability (`base_container_runner.rs:643-664`;
/// official `os-version-support.md:40-43, 51-56`), so one host could run some
/// jobs on T1 BaseContainer and others on T3 AppContainer + DACL mutation.
/// Today every job on a host lands on the same tier, which is why per-job tier
/// logging is not wired.
///
/// If this test fails: re-decide whether per-job tier logging became necessary
/// (passing `--log-file` in `job_mxc_adapter`) instead of deleting the assertion.
#[test]
fn mxc_policy_never_tiers_on_policy_content() {
    let request = |env: BTreeMap<String, String>, readonly: Vec<PathBuf>| super::MxcPolicyRequest {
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
            "generated MXC policy carries tier-dependent keys {found:?}"
        );
    }
}

/// Mutation check: the tripwire must fire on a policy that carries the keys,
/// otherwise it could silently never trigger.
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
            "for /L %i in (1,1,2000) do @echo 0123456789012345678901234567890123456789".to_string(),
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
