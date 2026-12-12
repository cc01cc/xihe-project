use super::*;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct PlatformDiagnostics {
    pub runtime_os: String,
    pub runtime_arch: String,
    pub execution_os: String,
    pub execution_arch: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct BackendDiagnostics {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub platform: Option<PlatformDiagnostics>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub engine_version: Option<String>,
    #[serde(flatten)]
    pub extra: BTreeMap<String, serde_json::Value>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct BackendCapabilitySnapshot {
    pub contract_version: String,
    pub backend_kind: String,
    pub backend_revision: String,
    pub maturity: String,
    pub execution_mode: String,
    pub available: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub reason: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub diagnostics: Option<BackendDiagnostics>,
}

impl BackendCapabilitySnapshot {
    pub fn available(
        backend_kind: impl Into<String>,
        backend_revision: impl Into<String>,
        maturity: impl Into<String>,
        execution_mode: impl Into<String>,
        diagnostics: Option<BackendDiagnostics>,
    ) -> Self {
        Self {
            contract_version: CONTRACT_VERSION.to_string(),
            backend_kind: backend_kind.into(),
            backend_revision: backend_revision.into(),
            maturity: maturity.into(),
            execution_mode: execution_mode.into(),
            available: true,
            reason: None,
            diagnostics,
        }
    }

    pub fn unavailable(
        backend_kind: impl Into<String>,
        backend_revision: impl Into<String>,
        maturity: impl Into<String>,
        execution_mode: impl Into<String>,
        reason: impl Into<String>,
        diagnostics: Option<BackendDiagnostics>,
    ) -> Self {
        Self {
            contract_version: CONTRACT_VERSION.to_string(),
            backend_kind: backend_kind.into(),
            backend_revision: backend_revision.into(),
            maturity: maturity.into(),
            execution_mode: execution_mode.into(),
            available: false,
            reason: Some(reason.into()),
            diagnostics,
        }
    }
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DirectAttachProbeRequest {
    pub storage_mode: String,
    pub host_path: String,
    pub execution_mode: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct ProcessRequest {
    #[serde(default = "default_contract_version")]
    pub contract_version: String,
    #[serde(default)]
    pub backend_kind: Option<String>,
    #[serde(default)]
    pub backend_revision: Option<String>,
    pub execution_mode: String,
    pub program: String,
    #[serde(default)]
    pub args: Vec<String>,
    pub cwd: Option<PathBuf>,
    #[serde(default)]
    pub env: BTreeMap<String, String>,
    #[serde(default)]
    pub filesystem: FilesystemPolicy,
    #[serde(default = "default_timeout_ms")]
    pub timeout_ms: u64,
    #[serde(default)]
    pub shell: bool,
    /// Authorized stdout/stderr cap per stream; `None` uses
    /// [`DEFAULT_OUTPUT_CAP_BYTES`]. Output is always bounded.
    #[serde(default)]
    pub output_limit_bytes: Option<u64>,
}

pub(crate) fn default_contract_version() -> String {
    CONTRACT_VERSION.to_string()
}

pub(crate) fn default_timeout_ms() -> u64 {
    30_000
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct ProcessResult {
    pub exit_code: Option<i32>,
    pub timed_out: bool,
    pub stdout: String,
    pub stderr: String,
    /// The stream hit the capture cap and was truncated (large-output boundary).
    #[serde(default)]
    pub stdout_truncated: bool,
    #[serde(default)]
    pub stderr_truncated: bool,
}

/// Default per-stream capture cap for one-shot execution when the caller has no
/// authorized output limit (aligned with the container path's 4096-line default
/// order of magnitude).
pub const DEFAULT_OUTPUT_CAP_BYTES: u64 = 262_144;

#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct FilesystemPolicy {
    #[serde(default)]
    pub read_only_roots: Vec<PathBuf>,
    #[serde(default)]
    pub read_write_roots: Vec<PathBuf>,
}
