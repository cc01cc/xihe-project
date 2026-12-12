use super::*;

#[derive(Debug, Deserialize)]
pub(crate) struct CreateWorkspaceRequest {
    #[serde(rename = "workspaceId")]
    pub(crate) ws_id: String,
    #[serde(rename = "workspacePath")]
    pub(crate) workspace_path: Option<String>,
    #[serde(rename = "storageRef")]
    pub(crate) storage_ref: Option<String>,
    #[allow(dead_code)]
    pub(crate) profile: Option<String>,
    /// CP 推送的 direct_attach 注册。handler 只接受与路径形态一致的模式
    /// （宿主路径 ⇒ windows-host / windows-mxc），客户端不能借此绕过托管校验。
    #[serde(rename = "executionMode")]
    pub(crate) execution_mode: Option<String>,
    /// 显式声明根集合；注册必须至少包含一项，根之间的路由只按 `rootId`，
    /// 首项没有主根特权。
    #[serde(default)]
    pub(crate) roots: Option<Vec<RegisterRoot>>,
}

/// CP 为 direct_attach 工作区推送的一条根记录。
#[derive(Debug, Clone, Deserialize)]
pub(crate) struct RegisterRoot {
    #[serde(rename = "rootId")]
    pub(crate) root_id: String,
    #[serde(rename = "hostPath")]
    pub(crate) host_path: String,
}

#[derive(Debug, Serialize)]
pub(crate) struct CreateWorkspaceResponse {
    pub(crate) status: String,
    #[serde(rename = "workspaceId")]
    pub(crate) ws_id: String,
}

#[derive(Debug, Deserialize)]
pub(crate) struct DeleteWorkspaceRequest {
    #[serde(rename = "workspaceId")]
    pub(crate) ws_id: String,
}

#[derive(Debug, Serialize)]
pub(crate) struct DeleteWorkspaceResponse {
    pub(crate) status: String,
    #[serde(rename = "workspaceId")]
    pub(crate) ws_id: String,
    /// destroy 窗口内枚举到的存活 jobId（CP 据此把对应 running 档案落
    /// orphaned；枚举失败时为 null，CP 走 fail-closed）。
    #[serde(rename = "jobIds")]
    pub(crate) job_ids: Option<Vec<String>>,
    #[serde(rename = "jobsEnumerationFailed")]
    pub(crate) jobs_enumeration_failed: bool,
}

#[derive(Debug, Deserialize)]
pub(crate) struct SourceDirectoryRequest {
    pub(crate) path: String,
}

/// Body of the internal release request. `releaseOperationId` is the CP durable
/// operation id (echoed for correlation; Runtime owns no CP state).
#[derive(Debug, Deserialize)]
pub(crate) struct WorkspaceReleaseRequest {
    #[serde(rename = "releaseOperationId")]
    #[allow(dead_code)]
    pub(crate) release_operation_id: Option<String>,
}

#[derive(Debug, Serialize)]
pub(crate) struct WorkspaceReleaseResponse {
    pub(crate) released: bool,
    pub(crate) cleaned: bool,
    #[serde(rename = "cleanupFailed")]
    pub(crate) cleanup_failed: bool,
    #[serde(rename = "reason")]
    pub(crate) reason: String,
}
