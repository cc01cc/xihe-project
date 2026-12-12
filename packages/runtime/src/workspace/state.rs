use super::*;

#[derive(Debug, Clone)]
pub struct WorkspaceState {
    pub ws_id: String,
    pub workspace_path: String,
    pub container_name: String,
    pub container_id: String,
    pub profile: SecurityProfile,
}

#[derive(Debug, Default)]
pub struct WorkspaceManager {
    pub(crate) workspaces: HashMap<String, WorkspaceState>,
    pub(crate) docker: Option<Docker>,
}
