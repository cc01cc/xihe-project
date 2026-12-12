use super::*;

/// Run-checkpoint slice host API (capture / preview / restore / blob / gc).
///
/// The service lives in `xihe_runtime::checkpoint_api` and
/// `xihe_runtime::checkpoint_revert_api`; these handlers only map its outcomes to
/// the frozen contract (200 / 400 / 404 / 409 / 413 / 503 Problem+JSON).
#[derive(Debug, Deserialize)]
pub(crate) struct CaptureCheckpointRequest {
    #[serde(rename = "runId")]
    pub(crate) run_id: String,
    pub(crate) actor: String,
    #[serde(rename = "callId")]
    pub(crate) call_id: String,
    #[serde(default)]
    pub(crate) abnormal: bool,
    /// Declared root to capture. Required on every Run checkpoint request.
    #[serde(default, rename = "rootId")]
    pub(crate) root_id: Option<String>,
}

#[derive(Debug, Default, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct CleanupRequest {
    #[serde(default)]
    pub(crate) root_ids: Vec<String>,
}

#[derive(Debug, Deserialize)]
pub(crate) struct RestorePreviewRequest {
    #[serde(rename = "sliceRef")]
    pub(crate) slice_ref: String,
    /// Slice of one explicit declared root.
    #[serde(default, rename = "rootId")]
    pub(crate) root_id: Option<String>,
    /// Self-only literal path/subtree scope.
    #[serde(default, rename = "pathPrefix")]
    pub(crate) path_prefix: Option<String>,
    /// Self-only batch literal paths; chunked at 64 by the store.
    #[serde(default)]
    pub(crate) paths: Vec<String>,
}

#[derive(Debug, Deserialize)]
pub(crate) struct RestoreExecuteRequest {
    #[serde(rename = "sliceRef")]
    pub(crate) slice_ref: String,
    #[serde(rename = "acknowledgeTypeChanges", default)]
    pub(crate) acknowledge_type_changes: Vec<String>,
    /// Dirty undeclared nested repos block unless forced.
    #[serde(default)]
    pub(crate) force: bool,
    /// Every head-drifted nested repo path must be listed.
    #[serde(rename = "acknowledgeNestedRepos", default)]
    pub(crate) acknowledge_nested_repos: Vec<String>,
    /// Slice of one explicit declared root.
    #[serde(default, rename = "rootId")]
    pub(crate) root_id: Option<String>,
    /// Self-only literal path/subtree scope.
    #[serde(default, rename = "pathPrefix")]
    pub(crate) path_prefix: Option<String>,
    /// Self-only batch literal paths; chunked at 64 by the store.
    #[serde(default)]
    pub(crate) paths: Vec<String>,
}

#[derive(Debug, Deserialize)]
pub(crate) struct CheckpointBlobQuery {
    #[serde(rename = "sliceRef")]
    pub(crate) slice_ref: String,
    pub(crate) path: String,
    /// Slice of one explicit declared root.
    #[serde(default, rename = "rootId")]
    pub(crate) root_id: Option<String>,
}

/// Discovery response body `{items:[…]}`.
#[derive(serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct NestedReposBody {
    pub(crate) items: Vec<xihe_runtime::nested_repo_kind::NestedRepoItem>,
}

/// Classify-only request (warm path): explicit paths, no staging.
#[derive(serde::Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct ClassifyNestedReposRequest {
    pub(crate) paths: Vec<String>,
}

/// Workspace facts = git half (owned by the checkpoint engine) + execution env
/// half composed here per the value-source table in
/// `spec/workspace/working-root-model.md`. `null` env fields mean
/// "unknown, do not guess": host/mxc modes never report a host-absolute `cwd` or
/// a shell layer that does not exist; an unknown mode (never materialized in
/// this Runtime lifetime) reports all three as unknown. `observedAt` is
/// report-time only and never an idempotency key.
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct WorkspaceFactsResult {
    #[serde(flatten)]
    pub(crate) git: WorkspaceGitFacts,
    /// Logical in-sandbox cwd; `null` = unknown (host/mxc must not leak a
    /// host-absolute path across the model-visible boundary).
    pub(crate) cwd: Option<String>,
    /// Execution-face platform (container OS / Runtime host OS).
    pub(crate) platform: Option<String>,
    /// Tool-exec shell entry; `null` = no shell layer (host direct) or unknown.
    pub(crate) shell: Option<String>,
    /// RFC3339 UTC time this facts response was composed.
    pub(crate) observed_at: String,
}
