use super::*;

/// CP 续看/对账用的内部 job 读路径（不经 MCP 工具面，
/// 避免向 Agent 暴露字节游标协议）。
#[derive(Debug, Deserialize)]
pub struct JobStatusRequest {
    #[serde(rename = "jobId")]
    pub(crate) job_id: String,
}

#[derive(Debug, Deserialize)]
pub struct JobOutputRequest {
    #[serde(rename = "jobId")]
    pub(crate) job_id: String,
    #[serde(default)]
    pub(crate) stream: Option<String>,
    #[serde(default)]
    pub(crate) offset: Option<u64>,
    #[serde(default)]
    pub(crate) limit: Option<u64>,
}

/// Internal job-start request from CP. `jobId` is the canonical Workspace Job identity.
#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct JobStartRequest {
    /// Canonical Workspace Job identity.
    pub job_id: String,
    pub command: String,
    #[serde(default)]
    pub args: Vec<String>,
    /// `0` means "no timeout", matching the MCP `start_background_process`
    /// contract (container `resolve_job_timeout` maps `Some(0)` to unlimited).
    #[serde(default)]
    pub timeout_secs: u64,
    /// Working directory for the process. Direct-attach host and MXC adapters
    /// consume it; the Docker background-process path cannot carry it and
    /// returns an explicit unsupported result when it is provided.
    #[serde(default)]
    pub cwd: Option<String>,
    /// Environment overrides for the process. Direct-attach host and MXC
    /// adapters consume it after checking `env_allowlist`; the Docker
    /// background-process path cannot carry it and returns an explicit
    /// unsupported result when it is provided.
    #[serde(default)]
    pub env: Option<std::collections::BTreeMap<String, String>>,
    /// CP-authorized env keys. It stays separate from `env` so Runtime never
    /// derives the policy from the values it is asked to inject.
    #[serde(default)]
    pub env_allowlist: Vec<String>,
    /// The CP-frozen root set for a `scoped` run. Absent = workspace mode.
    #[serde(default)]
    pub root_grants: Option<Vec<xihe_runtime::run_scope::RootGrant>>,
    /// The Run's frozen working root. Required when `cwd` is omitted; a
    /// relative cwd is resolved against it.
    #[serde(default)]
    pub working_root_id: Option<String>,
}
