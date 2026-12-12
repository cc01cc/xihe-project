use super::*;

#[derive(Debug, Clone, Serialize, Deserialize, schemars::JsonSchema)]
pub struct FileInfo {
    pub name: String,
    pub path: String,
    pub is_dir: bool,
    pub is_symlink: bool,
    pub size: u64,
    pub modified: String,
    pub created: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, schemars::JsonSchema)]
pub struct MatchResult {
    pub file: String,
    pub line: usize,
    pub column: usize,
    pub content: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, schemars::JsonSchema)]
pub struct FileEvent {
    pub kind: String,
    pub path: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, schemars::JsonSchema)]
pub struct DirectoryListing {
    pub entries: Vec<FileInfo>,
}

#[derive(Debug, Clone, Serialize, Deserialize, schemars::JsonSchema)]
pub struct GlobResults {
    pub matches: Vec<String>,
}

/// One hit of a filename search. `isDir` is carried because users
/// search by name and a matching directory is a legitimate result.
#[derive(Debug, Clone, Serialize, Deserialize, schemars::JsonSchema)]
pub struct FileSearchItem {
    pub path: String,
    pub name: String,
    #[serde(rename = "isDir")]
    pub is_dir: bool,
}

/// Which ignore rule pruned part of the tree and where it came from.
/// A bare `ignoredSkipped` count is unactionable: the user learns that files
/// were skipped but not WHICH declaration skipped them.
#[derive(Debug, Clone, Serialize, Deserialize, schemars::JsonSchema)]
pub struct FileSearchIgnoredRule {
    pub pattern: String,
    pub source: String,
}

/// One-shot filename search result.
///
/// `truncated` means the hit limit was reached and `items` is a PREFIX, never
/// a silently shortened complete answer. `ignoredSkipped` / `ignoredRules`
/// explain the ignore surface (a file that exists but is not found).
/// `scannedFiles` / `elapsedMs` report the work actually done so a fast
/// truncated answer is not mistaken for a full scan.
#[derive(Debug, Clone, Serialize, Deserialize, schemars::JsonSchema)]
pub struct FileSearchResult {
    pub items: Vec<FileSearchItem>,
    pub truncated: bool,
    #[serde(rename = "ignoredSkipped")]
    pub ignored_skipped: usize,
    #[serde(rename = "ignoredRules")]
    pub ignored_rules: Vec<FileSearchIgnoredRule>,
    #[serde(rename = "scannedFiles")]
    pub scanned_files: usize,
    #[serde(rename = "elapsedMs")]
    pub elapsed_ms: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize, schemars::JsonSchema)]
pub struct GrepResults {
    pub matches: Vec<MatchResult>,
}

#[derive(Debug, Clone, Serialize, Deserialize, schemars::JsonSchema)]
pub struct FileEventList {
    pub events: Vec<FileEvent>,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PatchResult {
    pub changed: Vec<String>,
    pub diff: String,
    pub new_hashes: std::collections::HashMap<String, String>,
}
