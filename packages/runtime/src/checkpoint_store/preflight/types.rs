use super::*;

#[derive(Debug, Clone, Default)]
pub struct PreflightOptions {
    pub roots: Vec<String>,
    /// Optional shadow git dir per root; when present, verify git_ref -> git_tree.
    pub shadow_git_dirs: HashMap<String, PathBuf>,
    /// Explicit override: symlink blockers become restricted-root warnings.
    pub allow_symlink_override: bool,
    /// Read-path enforcement switch: a dry run leaves it false; self-mode
    /// startup sets it true so a root whose read path is incomplete blocks.
    pub enforce_read_paths: bool,
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
pub struct PreflightBlocker {
    pub code: &'static str,
    pub root_id: String,
    pub detail: String,
    pub paths: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Default, PartialEq, Eq)]
pub struct RootPreflight {
    pub root_id: String,
    pub store_slices: usize,
    pub mapped_refs: usize,
    pub backfilled_refs: usize,
    pub unmapped_slices: Vec<String>,
    pub symlink_blockers: Vec<String>,
    pub restricted: bool,
}

#[derive(Debug, Clone, Serialize, Default, PartialEq, Eq)]
pub struct PreflightReport {
    pub ok: bool,
    pub store_ok: bool,
    pub fsck_clean: bool,
    pub roots: Vec<RootPreflight>,
    pub blockers: Vec<PreflightBlocker>,
    pub warnings: Vec<String>,
}
