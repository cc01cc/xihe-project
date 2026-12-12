use super::*;

#[derive(Clone)]
pub struct XiheRuntime {
    #[allow(dead_code)]
    pub(crate) workspace: String,
    pub(crate) ws_id: String,
    #[allow(dead_code)]
    pub(crate) profile: SecurityProfile,
    pub(crate) router: Arc<WorkspaceExecutionRouter>,
    pub(crate) browser: Arc<browser_tools::BrowserTools>,
    pub(crate) terminals: Arc<xihe_runtime::terminal::TerminalManager>,
}
