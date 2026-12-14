use super::*;

/// Provision a state-aware IsolationSession sandbox.
///
/// The returned `sandboxId` is opaque and must be retained until
/// [`deprovision_isolation_session`]. The provision response also carries the
/// OS-assigned agent user, its SID, and `ephemeralWorkspacePath`. XH records
/// those as facts; the agent user is never mapped to an XH member.
#[cfg(windows)]
pub fn provision_isolation_session() -> Result<IsolationSessionProvision, MxcSdkError> {
    use mxc_sdk::v1::{ProvisionMetadata, ProvisionRequest};

    let request = ProvisionRequest::isolation_session(None);
    let provisioned = mxc_sdk::v1::container::provision_container(request, Default::default())
        .map_err(map_sdk_error)?;
    let metadata = match provisioned.metadata {
        Some(ProvisionMetadata::IsolationSessionProvision(metadata)) => metadata,
        _ => {
            return Err(MxcSdkError::transient(
                "IsolationSession provision returned no metadata",
            ));
        }
    };
    Ok(IsolationSessionProvision {
        sandbox_id: provisioned.container_id.as_str().to_string(),
        agent_user_name: metadata.agent_user_name,
        agent_user_sid: metadata.agent_user_sid,
        ephemeral_workspace_path: metadata.ephemeral_workspace_path,
        warnings: provisioned.warnings,
    })
}

#[cfg(not(windows))]
pub fn provision_isolation_session() -> Result<IsolationSessionProvision, MxcSdkError> {
    Err(MxcSdkError::unavailable(
        "isolation_session backend is Windows-only; this build targets another platform",
    ))
}

#[cfg(windows)]
pub fn start_isolation_session(sandbox_id: &str) -> Result<(), MxcSdkError> {
    let id = mxc_sdk::v1::ContainerId::parse(sandbox_id)
        .map_err(|error| MxcSdkError::invalid(format!("invalid sandbox id: {error}")))?;
    mxc_sdk::v1::container::start_container(&id, Default::default())
        .map(|_| ())
        .map_err(map_sdk_error)
}

#[cfg(not(windows))]
pub fn start_isolation_session(_sandbox_id: &str) -> Result<(), MxcSdkError> {
    Err(MxcSdkError::unavailable(
        "isolation_session backend is Windows-only; this build targets another platform",
    ))
}

#[cfg(windows)]
pub fn stop_isolation_session(sandbox_id: &str) -> Result<(), MxcSdkError> {
    let id = mxc_sdk::v1::ContainerId::parse(sandbox_id)
        .map_err(|error| MxcSdkError::invalid(format!("invalid sandbox id: {error}")))?;
    mxc_sdk::v1::container::stop_container(&id, Default::default())
        .map(|_| ())
        .map_err(map_sdk_error)
}

#[cfg(not(windows))]
pub fn stop_isolation_session(_sandbox_id: &str) -> Result<(), MxcSdkError> {
    Err(MxcSdkError::unavailable(
        "isolation_session backend is Windows-only; this build targets another platform",
    ))
}

#[cfg(windows)]
pub fn deprovision_isolation_session(sandbox_id: &str) -> Result<(), MxcSdkError> {
    let id = mxc_sdk::v1::ContainerId::parse(sandbox_id)
        .map_err(|error| MxcSdkError::invalid(format!("invalid sandbox id: {error}")))?;
    mxc_sdk::v1::container::deprovision_container(&id, Default::default())
        .map(|_| ())
        .map_err(map_sdk_error)
}

#[cfg(not(windows))]
pub fn deprovision_isolation_session(_sandbox_id: &str) -> Result<(), MxcSdkError> {
    Err(MxcSdkError::unavailable(
        "isolation_session backend is Windows-only; this build targets another platform",
    ))
}

/// Provision result for one IsolationSession sandbox.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct IsolationSessionProvision {
    pub sandbox_id: String,
    pub agent_user_name: String,
    pub agent_user_sid: String,
    pub ephemeral_workspace_path: String,
    pub warnings: Vec<String>,
}

/// One workload executed inside an already started IsolationSession sandbox.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct IsolationSessionExecution {
    pub command_line: String,
    pub cwd: Option<String>,
    pub timeout_ms: Option<u32>,
}
