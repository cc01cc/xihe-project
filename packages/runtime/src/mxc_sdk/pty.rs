use super::*;

#[cfg(windows)]
pub fn spawn_pty_terminal(
    sandbox_id: &str,
    execution: &IsolationSessionExecution,
    size: mxc_sdk::v1::MxcPtySize,
) -> Result<MxcTerminal, MxcSdkError> {
    MxcTerminal::spawn(sandbox_id, execution, size)
}

/// Wait for a PTY with a bounded 10 ms poll. The SDK has no cancellable waiter,
/// so this avoids parking a caller on a synchronous `wait()`.
#[cfg(windows)]
pub fn wait_pty(terminal: &MxcTerminal, timeout_ms: u64) -> Result<MxcSdkOutput, MxcSdkError> {
    terminal.wait_bounded(timeout_ms)
}

#[cfg(windows)]
pub(crate) fn map_sdk_error(error: mxc_sdk::v1::Error) -> MxcSdkError {
    match error.code {
        mxc_sdk::v1::ErrorCode::UnsupportedContainment
        | mxc_sdk::v1::ErrorCode::UnsupportedPhase => MxcSdkError::unsupported(error.to_string()),
        mxc_sdk::v1::ErrorCode::BackendUnavailable
        | mxc_sdk::v1::ErrorCode::BackendError
        | mxc_sdk::v1::ErrorCode::AlreadyStarted => MxcSdkError::transient(error.to_string()),
        mxc_sdk::v1::ErrorCode::NotStarted
        | mxc_sdk::v1::ErrorCode::NotProvisioned
        | mxc_sdk::v1::ErrorCode::AlreadyStopped
        | mxc_sdk::v1::ErrorCode::StaleId => MxcSdkError::already_gone(error.to_string()),
        mxc_sdk::v1::ErrorCode::MalformedRequest
        | mxc_sdk::v1::ErrorCode::MalformedId
        | mxc_sdk::v1::ErrorCode::PolicyValidation => MxcSdkError::invalid(error.to_string()),
    }
}

/// Read the exact-JSON artifact back. Keeping this in one place ensures the
/// SDK receives the same bytes the adapter wrote.
pub fn read_policy_artifact(path: &Path) -> Result<String, MxcSdkError> {
    std::fs::read_to_string(path)
        .map_err(|error| MxcSdkError::transient(format!("read MXC policy: {error}")))
}
