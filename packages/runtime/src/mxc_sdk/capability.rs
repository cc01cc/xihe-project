use super::*;

/// The policy builder intentionally still emits the exe contract so the
/// explicit debug/probe path keeps working. The in-process SDK consumes the
/// published create-and-run contract.
pub fn policy_for_sdk(policy_json: &str) -> Result<String, MxcSdkError> {
    let mut value: serde_json::Value = serde_json::from_str(policy_json)
        .map_err(|error| MxcSdkError::invalid(format!("parse MXC policy: {error}")))?;
    value["version"] = serde_json::Value::String(MXC_SDK_CREATE_CONTRACT_VERSION.to_string());
    serde_json::to_string(&value)
        .map_err(|error| MxcSdkError::invalid(format!("serialize MXC SDK policy: {error}")))
}

/// Probe surface: what the compiled Runtime can actually execute.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SdkCapability {
    pub sdk: bool,
    pub isolation_session: bool,
    pub process_container_pty: bool,
}

pub fn capability() -> SdkCapability {
    SdkCapability {
        sdk: true,
        #[cfg(all(windows, feature = "mxc-sdk-isolation-session"))]
        isolation_session: true,
        #[cfg(not(all(windows, feature = "mxc-sdk-isolation-session")))]
        isolation_session: false,
        process_container_pty: false,
    }
}

pub fn probe_backend(containment: MxcContainment) -> Result<(), MxcSdkError> {
    match resolve_containment(&MxcSdkPlan { containment })? {
        ContainmentSelection::ProcessContainer => {
            #[cfg(windows)]
            {
                let backends = mxc_sdk::v1::available_backends();
                if backends
                    .iter()
                    .any(|backend| backend.backend == "processcontainer")
                {
                    Ok(())
                } else {
                    Err(MxcSdkError::transient(
                        "MXC ProcessContainer backend is unavailable",
                    ))
                }
            }
            #[cfg(not(windows))]
            {
                Err(MxcSdkError::unsupported("MXC requires Windows"))
            }
        }
        ContainmentSelection::IsolationSession => {
            #[cfg(windows)]
            {
                let backends = mxc_sdk::v1::available_backends();
                if backends
                    .iter()
                    .any(|backend| backend.backend == "isolation_session")
                {
                    Ok(())
                } else {
                    Err(MxcSdkError::transient(
                        "MXC IsolationSession backend is unavailable",
                    ))
                }
            }
            #[cfg(not(windows))]
            {
                Err(MxcSdkError::unsupported("MXC requires Windows"))
            }
        }
    }
}

/// Build the terminal policy consumed by the SDK.
///
/// IsolationSession rejects every filesystem field; keeping that invariant in
/// the SDK layer prevents a terminal call from silently becoming an MXC policy
/// with a file grant.
pub fn build_isolation_session_pty_policy(
    command_line: &str,
    cwd: &std::path::Path,
    timeout_ms: u64,
) -> Result<String, MxcSdkError> {
    let policy = serde_json::json!({
        "version": MXC_SDK_ISOLATION_SESSION_CONTRACT_VERSION,
        "containment": "isolation_session",
        "process": {
            "commandLine": command_line,
            "cwd": cwd.to_string_lossy(),
            "timeout": timeout_ms.max(1),
        },
        "network": {
            "egress": { "default": "allow" },
            "ingress": { "default": "allow", "hostLoopback": "allow" }
        }
    });
    serde_json::to_string(&policy)
        .map_err(|error| MxcSdkError::invalid(format!("serialize PTY policy: {error}")))
}
