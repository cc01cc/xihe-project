use super::*;

/// Which narrowing rule produced the subset, for audit and tests.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Narrowing {
    /// The caller supplied a target path or cwd and only roots that contain it
    /// were selected.
    TargetPath,
    /// No explicit target could be derived (typically `exec` without `cwd`).
    /// The full frozen grant set is passed through unchanged.
    RunDefault,
}

impl Narrowing {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::TargetPath => "target-path",
            Self::RunDefault => "run-default",
        }
    }
}

/// Where the target came from. `Target` is the tool's own path argument;
/// `Cwd` is only an execution parameter and never a permission object.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CallScope {
    pub narrowing: Narrowing,
    pub roots: ResolvedRoots,
    /// The normalized path used for matching, when `narrowing == TargetPath`.
    pub matched_path: Option<String>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CallScopeError {
    EmptyGrantSet,
    EmptyTarget,
    ParentTraversal,
    DuplicateRoot,
    WorkingRootRequired,
    GitMetadataRootRequired,
    TargetOutsideFrozenRoots,
    InvalidRootPath,
    ReadOnlyRoot,
}

impl std::fmt::Display for CallScopeError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let code = match self {
            Self::EmptyGrantSet => "CALL_SCOPE_EMPTY_GRANT_SET",
            Self::EmptyTarget => "CALL_SCOPE_EMPTY_TARGET",
            Self::ParentTraversal => "CALL_SCOPE_PARENT_TRAVERSAL",
            Self::DuplicateRoot => "CALL_SCOPE_DUPLICATE_ROOT",
            Self::WorkingRootRequired => "CALL_SCOPE_WORKING_ROOT_REQUIRED",
            Self::GitMetadataRootRequired => "CALL_SCOPE_GIT_METADATA_ROOT_REQUIRED",
            Self::TargetOutsideFrozenRoots => "CALL_SCOPE_TARGET_OUTSIDE_GRANTS",
            Self::InvalidRootPath => "CALL_SCOPE_INVALID_ROOT_PATH",
            Self::ReadOnlyRoot => "CALL_SCOPE_READ_ONLY_ROOT",
        };
        f.write_str(code)
    }
}

impl std::error::Error for CallScopeError {}
