use super::*;

// ---- Request / Response types ----

#[derive(Serialize, Deserialize)]
pub struct ReadFileRestRequest {
    pub path: String,
    pub max_bytes: Option<usize>,
    /// Declared root that owns `path`. Required on every root-routed request.
    #[serde(default, rename = "rootId")]
    pub root_id: Option<String>,
}

/// Request body for `POST .../files/search`.
///
/// `query` is a case-insensitive substring on the entry NAME. There is
/// deliberately no glob parameter: glob has its own endpoint (`glob_files` /
/// the Agent `glob` tool), and mixing the two would leave callers guessing
/// which to use.
#[derive(Debug, Deserialize)]
pub struct SearchFilesRequest {
    pub query: String,
    #[serde(default)]
    pub path: Option<String>,
    #[serde(default)]
    pub limit: Option<usize>,
    #[serde(default, rename = "rootId")]
    pub root_id: Option<String>,
}

/// Shared REST wire shape for single-path file endpoints (list / delete / mkdir /
/// stat). `rootId` is required.
#[derive(Debug, Deserialize)]
pub struct RootFileRequest {
    pub path: String,
    #[serde(default, rename = "rootId")]
    pub root_id: Option<String>,
}

/// Write-binary requests carry `rootId` in the query string — the
/// request body is the raw file payload.
#[derive(Debug, Deserialize)]
pub struct WriteBinaryQuery {
    #[serde(default, rename = "rootId")]
    pub root_id: Option<String>,
}

#[derive(Serialize, Deserialize)]
pub struct ReadFileResult {
    /// false when the path resolves to no content (missing file or
    /// unmaterialized root) — a self-describing success, not an HTTP error.
    #[serde(default = "found_default")]
    pub found: bool,
    pub content: String,
    pub truncated: bool,
}
