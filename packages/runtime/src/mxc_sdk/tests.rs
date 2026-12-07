//! Split out of `mxc_sdk.rs` to keep the file-size gate green.

use super::*;

#[test]
fn sdk_is_a_compile_time_dependency() {
    let capability = capability();
    assert!(capability.sdk, "mxc-sdk must be a direct dependency");
    #[cfg(feature = "mxc-sdk-isolation-session")]
    assert!(
        capability.isolation_session,
        "the opt-in feature must expose IsolationSession"
    );
    #[cfg(not(feature = "mxc-sdk-isolation-session"))]
    assert!(
        !capability.isolation_session,
        "absent feature must not claim IsolationSession"
    );
    assert!(
        !capability.process_container_pty,
        "ProcessContainer PTY is unsupported by the SDK"
    );
}

#[test]
fn isolation_session_without_the_feature_is_explicit_unsupported() {
    #[cfg(not(feature = "mxc-sdk-isolation-session"))]
    {
        let error = resolve_containment(&MxcSdkPlan {
            containment: MxcContainment::IsolationSession,
        })
        .expect_err("missing feature must fail closed");
        assert_eq!(error.code, SDK_UNAVAILABLE_CODE);
        assert!(error.message.contains("isolation_session"));
    }
}

#[test]
fn terminal_policy_never_carries_a_filesystem_grant() {
    let policy = build_isolation_session_pty_policy(
        "cmd.exe",
        std::path::Path::new("C:/Windows/System32"),
        10_000,
    )
    .expect("pty policy");
    let value: serde_json::Value = serde_json::from_str(&policy).expect("policy json");
    assert_eq!(value["containment"], "isolation_session");
    assert_eq!(value["version"], MXC_SDK_ISOLATION_SESSION_CONTRACT_VERSION);
    assert!(
        value.get("filesystem").is_none(),
        "IsolationSession rejects filesystem policy: {value}"
    );
    assert_eq!(value["network"]["egress"]["default"], "allow");
}

#[test]
fn legacy_policy_is_upgraded_only_for_the_sdk() {
    let legacy = r#"{"version":"0.8.0-alpha","containment":"processcontainer"}"#;
    let upgraded = policy_for_sdk(legacy).expect("sdk policy");
    let value: serde_json::Value = serde_json::from_str(&upgraded).expect("json");
    assert_eq!(value["version"], MXC_SDK_CREATE_CONTRACT_VERSION);
    let original: serde_json::Value =
        serde_json::from_str(legacy).expect("legacy policy remains serializable");
    assert_eq!(original["version"], "0.8.0-alpha");
}

#[cfg(windows)]
#[test]
fn process_container_pty_is_rejected_by_the_sdk() {
    let policy = build_isolation_session_pty_policy(
        "cmd.exe",
        std::path::Path::new("C:/Windows/System32"),
        10_000,
    )
    .expect("pty policy");
    let error = mxc_sdk::v1::dev::spawn_with_pty_json(
        &policy.replace("isolation_session", "processcontainer"),
        Default::default(),
    )
    .expect_err("ProcessContainer has no PTY");
    assert_eq!(
        error.code,
        mxc_sdk::v1::ErrorCode::UnsupportedContainment,
        "{error}"
    );
}

#[cfg(windows)]
#[test]
fn process_container_probe_reports_sdk_capability() {
    if mxc_sdk::v1::available_backends()
        .iter()
        .any(|backend| backend.backend == "processcontainer")
    {
        probe_backend(MxcContainment::ProcessContainer).expect("SDK reports ProcessContainer");
    }
}

#[cfg(windows)]
#[test]
fn backend_unavailable_is_transient_not_unsupported() {
    let error = map_sdk_error(mxc_sdk::v1::Error::new(
        mxc_sdk::v1::ErrorCode::BackendUnavailable,
        "temporarily unavailable",
    ));
    assert_eq!(error.code, SDK_TRANSIENT_CODE);
    assert_ne!(error.code, SDK_UNSUPPORTED_CODE);
}

#[cfg(windows)]
#[test]
fn unsupported_phase_stays_unsupported() {
    let error = map_sdk_error(mxc_sdk::v1::Error::new(
        mxc_sdk::v1::ErrorCode::UnsupportedPhase,
        "phase unsupported",
    ));
    assert_eq!(error.code, SDK_UNSUPPORTED_CODE);
}

#[cfg(windows)]
#[test]
fn already_stopped_is_an_idempotent_teardown_success() {
    let error = map_sdk_error(mxc_sdk::v1::Error::new(
        mxc_sdk::v1::ErrorCode::AlreadyStopped,
        "already stopped",
    ));
    assert!(error.is_teardown_complete());
}

#[cfg(windows)]
#[test]
fn pty_reader_thread_spawn_failure_is_returned() {
    let error = ensure_reader_thread(Err(std::io::Error::other("thread limit")))
        .expect_err("reader thread failure must not be ignored");
    assert_eq!(error.code, SDK_TRANSIENT_CODE);
    assert!(error.message.contains("PTY reader thread"));
}
