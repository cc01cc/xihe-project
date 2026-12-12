use super::*;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ImportRequest {
    #[serde(default)]
    pub import_id: Option<String>,
    pub source_path: String,
    #[serde(default)]
    pub exclude_rules: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ImportStatus {
    pub import_id: String,
    pub workspace_id: String,
    pub status: String,
    pub files_scanned: u64,
    pub files_copied: u64,
    pub files_skipped: u64,
    pub bytes_copied: u64,
    pub bytes_skipped: u64,
    pub current_path: Option<String>,
    pub error_code: Option<String>,
    pub error_detail: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SourceDirectoryEntry {
    pub name: String,
    pub kind: String,
    pub readable: bool,
    pub size: u64,
    /// 该目录自身是否带 `.git`（目录或文件）。UI 只读这个布尔值渲染徽标。
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub git_repo: bool,
    /// 只在 `git_repo = true` 时给出：`.git` 目录 ⇒ `repo`，`.git` 文件（worktree/submodule
    /// 指针）⇒ `worktree`；无 `.git` ⇒ `null`。`nested` 是 wire 预留值，当前列举接口不产出。
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub git_kind: Option<SourceGitKind>,
}

/// Runtime 目录列举里的 git 标记分类；wire 值与 957 的 UI 契约一致。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum SourceGitKind {
    Repo,
    Worktree,
    /// 预留：调用方已知该条目属于某个父仓时用它表达「嵌套仓」；列举接口只做
    /// 路径级判定，不推断祖先，因此当前不会返回它。
    #[allow(dead_code)]
    Nested,
}
