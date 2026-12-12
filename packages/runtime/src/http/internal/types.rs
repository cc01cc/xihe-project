use super::*;

#[derive(Debug, Deserialize)]
pub(crate) struct RemoteMcpCallRequest {
    pub(crate) endpoint: String,
    pub(crate) tool: String,
    #[serde(default)]
    pub(crate) arguments: serde_json::Value,
    #[serde(rename = "userId")]
    pub(crate) user_id: String,
    pub(crate) scope: String,
    #[serde(rename = "requestState")]
    pub(crate) request_state: Option<serde_json::Value>,
    /// "no-auth" skips the CP token broker: public servers such as deepwiki
    /// ignore the placeholder Bearer.
    #[serde(rename = "authMode", default)]
    pub(crate) auth_mode: String,
    /// When true, return tools/list instead of tools/call.
    #[serde(rename = "listTools", default)]
    pub(crate) list_tools: bool,
}
