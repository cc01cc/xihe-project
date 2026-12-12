use super::*;

pub const MAX_FILE_OPERATION_BYTES: usize = 64 * 1024 * 1024;

#[derive(Debug, serde::Deserialize)]
pub(crate) struct OperationRequest {
    pub(crate) operation: String,
    #[serde(default)]
    pub(crate) payload: Value,
    #[serde(default, alias = "requestId")]
    pub(crate) request_id: Option<String>,
}

#[derive(Debug, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct OperationResponse {
    pub(crate) ok: bool,
    pub(crate) result: Value,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub(crate) error: Option<OperationError>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub(crate) error_code: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub(crate) request_id: Option<String>,
}

#[derive(Debug, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct OperationError {
    pub(crate) code: String,
    pub(crate) message: String,
}
