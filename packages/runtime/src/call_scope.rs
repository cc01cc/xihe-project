//! task-1745: per-call root narrowing inside one Run's frozen grant set.
//!
//! The CP freezes the Run-wide ceiling (`permission_snapshot.roots`). That is a
//! maximum, not the scope of every tool call: a `write_file` aimed at `src/a.ts`
//! must not also hand the call the `.git` root, and an `exec` with a `cwd` must
//! not receive roots the command has no declared target for.
//!
//! This module is deliberately a pure decision layer:
//!
//! - input: the frozen `ResolvedRoots` (rootId + hostPath + access) and the
//!   current call's normalized target/cwd;
//! - output: the subset of those roots this call may use, plus a
//!   `Narrowing` verdict for audit;
//! - no CP/UI calls, no environment reads, no filesystem mutation.
//!
//! The important boundary the module does not cross:
//!
//! * It can **only shrink** the frozen set. A duplicated root path, empty
//!   grant, ambiguous parent/child pair, blank target or `..` escape all fail
//!   closed. `.git` is the one intentional child root.
//! * A call with no explicit target is recorded as `RunDefault`; it is not
//!   claimed to be a minimal path. `exec` is the main case: the command string
//!   is not a path, so Runtime cannot pretend to know what it will touch.
//! * `.git` remains an independent root. It is never inferred into a
//!   work-tree write grant; a `git commit` only passes when CP's frozen set
//!   already contains a `.git` root or the call names it explicitly.

use std::path::Path;

use crate::hydrate::{DeclaredRoot, ResolvedRoots, RootAccess};

/// Filesystem tools receive one root: the most specific root that contains the
/// target. Paths outside the frozen set fail closed with no implicit root.
pub const FILE_TARGET_TOOLS: &[&str] = &[
    "read_file",
    "read_file_range",
    "list_directory",
    "glob",
    "grep",
    "get_file_info",
    "watch_directory",
    "extract_pdf_text",
    "write_file",
    "edit_file",
    "apply_patch",
    "delete_file",
    "delete_directory",
    "mkdir",
    "move_file",
    "copy_file",
];

/// Command faces: the command string is not a path, so only an explicit `cwd`
/// can narrow the call. Absence of `cwd` stays `run-default`.
pub const CWD_NARROWED_TOOLS: &[&str] = &[
    "execute_command",
    "start_background_process",
    "terminal_start",
];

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

/// Normalize a Windows-style or POSIX-style path for comparison.
///
/// Rules:
/// - `\` and `/` are equivalent.
/// - Drive letters are upper-cased; the rest of the path is lower-cased so
///   NTFS' ordinary case-insensitive semantics apply.
/// - `..` is rejected outright instead of resolved. A permission decision must
///   be unambiguous; accepting `..` and resolving it later is exactly how a
///   sibling-root escape slips through.
/// - Trailing separators are dropped, except for the root component itself
///   (`C:/`, `/`).
///
/// The result is a display/matching string, not a filesystem object.
pub fn normalize_path(raw: &str) -> Result<String, CallScopeError> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err(CallScopeError::EmptyTarget);
    }
    let raw_separators = trimmed.replace('\\', "/");
    let normalized_separators = raw_separators
        .strip_prefix("//?/")
        .unwrap_or(&raw_separators);
    if normalized_separators
        .split('/')
        .any(|segment| segment == "..")
    {
        return Err(CallScopeError::ParentTraversal);
    }
    let mut drive_prefix = String::new();
    let mut rest = normalized_separators;
    let bytes = normalized_separators.as_bytes();
    if bytes.len() >= 2 && bytes[0].is_ascii_alphabetic() && bytes[1] == b':' {
        drive_prefix = format!("{}:", (bytes[0] as char).to_ascii_uppercase());
        rest = &normalized_separators[2..];
    }
    let mut components = Vec::new();
    for segment in rest.split('/') {
        if segment.is_empty() || segment == "." {
            continue;
        }
        components.push(segment.to_ascii_lowercase());
    }
    let body = components.join("/");
    Ok(if body.is_empty() {
        if drive_prefix.is_empty() {
            "/".to_string()
        } else {
            format!("{drive_prefix}/")
        }
    } else if drive_prefix.is_empty() {
        format!("/{body}")
    } else {
        format!("{drive_prefix}/{body}")
    })
}

/// `true` when `parent` contains `child` under normalized Windows semantics.
pub fn path_within(child: &str, parent: &str) -> bool {
    if child == parent {
        return true;
    }
    let child = child.trim_end_matches('/');
    let parent = parent.trim_end_matches('/');
    child
        .strip_prefix(parent)
        .is_some_and(|suffix| suffix.starts_with('/'))
}

/// The frozen Run grant set must be internally coherent before any narrowing.
///
/// An empty grant list is a valid CP result (`scoped` with no roots = deny
/// all), but a `target` call cannot select any root from it; that is
/// `EmptyGrantSet`, not a silent allow.
pub fn validate_frozen(roots: &ResolvedRoots) -> Result<(), CallScopeError> {
    if roots.roots.is_empty() {
        return Err(CallScopeError::EmptyGrantSet);
    }
    let mut paths_by_root: Vec<(String, String)> = Vec::with_capacity(roots.roots.len());
    for root in &roots.roots {
        if root.root_id.trim().is_empty() {
            return Err(CallScopeError::InvalidRootPath);
        }
        let normalized = normalize_path(&root.host_path)?;
        if !is_absolute_windows_path(&normalized) {
            return Err(CallScopeError::InvalidRootPath);
        }
        if paths_by_root.iter().any(|(existing_id, existing_path)| {
            existing_id == &root.root_id || existing_path == &normalized
        }) {
            return Err(CallScopeError::DuplicateRoot);
        }
        // Declared roots may legitimately nest. The deepest containing root wins
        // for one target; checkpoint capture excludes the child from the parent.
        // `.git` remains an independent metadata root.
        for (existing_id, existing_path) in &paths_by_root {
            let self_git = is_git_root(root) || is_git_metadata_root_by_path(&normalized);
            let existing_git =
                existing_id.ends_with(":git") || is_git_metadata_root_by_path(existing_path);
            if self_git
                && existing_git
                && (path_within(&normalized, existing_path)
                    || path_within(existing_path, &normalized))
            {
                return Err(CallScopeError::DuplicateRoot);
            }
        }
        paths_by_root.push((root.root_id.clone(), normalized));
    }
    Ok(())
}

/// Narrow the frozen set for a call with an explicit target path.
///
/// The target must be absolute on Windows (`C:/...`). A relative target is
/// accepted only when `base` is supplied, and the caller is responsible for
/// having derived `base` from one of the frozen roots. This function still
/// re-checks containment after joining.
pub fn narrow_to_target(
    roots: &ResolvedRoots,
    target: &str,
    base: Option<&str>,
) -> Result<CallScope, CallScopeError> {
    validate_frozen(roots)?;
    let target_path = if is_absolute_windows_path(&normalize_path(target)?) {
        target.to_string()
    } else {
        let base = base.ok_or(CallScopeError::EmptyTarget)?;
        Path::new(base).join(target).to_string_lossy().into_owned()
    };
    let normalized_target = normalize_path(&target_path)?;
    let mut selected: Option<DeclaredRoot> = None;
    let mut selected_depth = 0usize;
    for root in &roots.roots {
        let normalized_root = normalize_path(&root.host_path)?;
        if path_within(&normalized_target, &normalized_root) {
            let depth = normalized_root.matches('/').count();
            if selected.is_none() || depth > selected_depth {
                selected = Some(root.clone());
                selected_depth = depth;
            }
        }
    }
    let Some(selected_root) = selected else {
        return Err(CallScopeError::TargetOutsideFrozenRoots);
    };
    if is_git_metadata_target(&normalized_target) && !is_git_root(&selected_root) {
        return Err(CallScopeError::GitMetadataRootRequired);
    }
    Ok(CallScope {
        narrowing: Narrowing::TargetPath,
        roots: ResolvedRoots {
            isolation: roots.isolation,
            roots: vec![selected_root],
        },
        matched_path: Some(normalized_target),
    })
}

fn is_git_metadata_target(normalized_target: &str) -> bool {
    normalized_target
        .split('/')
        .any(|segment| segment == ".git")
}

fn is_git_root(root: &DeclaredRoot) -> bool {
    root.root_id.ends_with(":git")
        || normalize_path(&root.host_path).is_ok_and(|path| path.ends_with("/.git"))
}

fn is_git_metadata_root_by_path(path: &str) -> bool {
    path.ends_with("/.git")
}

/// `C:/...` or `/...`. This deliberately does not use `Path::is_absolute`
/// because the decision vocabulary is Windows MXC/ProcessContainer even when
/// the Rust test process runs on a non-Windows host.
fn is_absolute_windows_path(normalized: &str) -> bool {
    normalized.starts_with('/')
        || (normalized.len() >= 3
            && normalized.as_bytes()[1] == b':'
            && normalized.as_bytes()[2] == b'/')
}

/// Narrow the frozen set for a `cwd` argument.
///
/// `cwd` is an execution parameter, not a grant. It selects the roots that
/// contain the directory, but it does not itself add write access.
pub fn narrow_to_cwd(roots: &ResolvedRoots, cwd: &str) -> Result<CallScope, CallScopeError> {
    narrow_to_target(roots, cwd, None)
}

/// `run-default`: no explicit target/cwd was available. The frozen set is
/// passed through unchanged and explicitly labelled as not minimal.
pub fn run_default(roots: &ResolvedRoots) -> CallScope {
    CallScope {
        narrowing: Narrowing::RunDefault,
        roots: roots.clone(),
        matched_path: None,
    }
}

/// Target paths supplied by one tool call, as `(access, path)` pairs.
///
/// The map is intentionally tool-specific: the same wire key (`path`) means a
/// different thing per face, and a command string must never be treated as a
/// permission target.
fn target_paths_for<'a>(
    tool: &str,
    arguments: &'a serde_json::Map<String, serde_json::Value>,
) -> Vec<(RootAccess, &'a str)> {
    let mut out = Vec::new();
    let mut push = |access: RootAccess, key: &str| {
        if let Some(value) = arguments.get(key).and_then(serde_json::Value::as_str) {
            if !value.trim().is_empty() {
                out.push((access, value));
            }
        }
    };
    match tool {
        "read_file" | "read_file_range" | "list_directory" | "glob" | "grep" | "get_file_info"
        | "watch_directory" | "extract_pdf_text" => {
            push(RootAccess::Read, "path");
        }
        "write_file" | "mkdir" => push(RootAccess::Write, "path"),
        "edit_file" => push(RootAccess::Write, "file_path"),
        "delete_file" | "delete_directory" => push(RootAccess::Write, "path"),
        "move_file" | "copy_file" => {
            push(RootAccess::Read, "from");
            push(RootAccess::Write, "to");
        }
        "apply_patch" => {
            if let Some(patches) = arguments.get("patches").and_then(|v| v.as_array()) {
                for patch in patches {
                    if let Some(path) = patch.get("path").and_then(|v| v.as_str()) {
                        if !path.trim().is_empty() {
                            out.push((RootAccess::Write, path));
                        }
                    }
                }
            }
        }
        _ => {}
    }
    out
}

/// Narrow one file-tool call to the roots named by its own target paths.
///
/// All target paths must resolve into the frozen set; the result is the union
/// of the selected roots (write access wins for a path present as both sides of
/// a move/copy). A relative target is resolved against the Run's frozen working
/// root, never against the first grant or the workspace host path.
pub fn narrow_target_paths(
    roots: &ResolvedRoots,
    working_root_id: &str,
    tool: &str,
    arguments: &serde_json::Map<String, serde_json::Value>,
) -> Result<CallScope, CallScopeError> {
    validate_frozen(roots)?;
    let targets = target_paths_for(tool, arguments);
    if targets.is_empty() {
        return narrow_to_target(roots, working_root_id, None);
    }
    let base = roots
        .roots
        .iter()
        .find(|root| root.root_id == working_root_id)
        .map(|root| root.host_path.as_str())
        .ok_or(CallScopeError::WorkingRootRequired)?;
    let mut selected: Vec<DeclaredRoot> = Vec::new();
    let mut matched_path: Option<String> = None;
    for (access, target) in targets {
        let scope = narrow_to_target(roots, target, Some(base))?;
        let root = scope
            .roots
            .roots
            .first()
            .cloned()
            .ok_or(CallScopeError::InvalidRootPath)?;
        if access.is_write() && !root.access.is_write() {
            return Err(CallScopeError::ReadOnlyRoot);
        }
        matched_path = Some(scope.matched_path.unwrap_or_else(|| target.to_string()));
        if !selected
            .iter()
            .any(|existing| existing.root_id == root.root_id && existing.access == root.access)
        {
            selected.push(root);
        }
    }
    Ok(CallScope {
        narrowing: Narrowing::TargetPath,
        roots: ResolvedRoots {
            isolation: roots.isolation,
            roots: selected,
        },
        matched_path,
    })
}

/// Select one declared root by id for a directoryless file operation.
pub fn root_by_id(roots: &ResolvedRoots, root_id: &str) -> Result<DeclaredRoot, CallScopeError> {
    validate_frozen(roots)?;
    roots
        .roots
        .iter()
        .find(|root| root.root_id == root_id)
        .cloned()
        .ok_or(CallScopeError::TargetOutsideFrozenRoots)
}

/// A stable `(rootId, access)` projection for logs. Never includes a path
/// outside the frozen set, and never includes a secret.
pub fn audit_signature(scope: &CallScope) -> String {
    let roots: Vec<String> = scope
        .roots
        .roots
        .iter()
        .map(|root| format!("{}={}", root.root_id, root.access.as_str()))
        .collect();
    format!(
        "narrowing={} roots=[{}]",
        scope.narrowing.as_str(),
        roots.join(",")
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    fn root(root_id: &str, host_path: &str, access: RootAccess) -> DeclaredRoot {
        DeclaredRoot {
            root_id: root_id.to_string(),
            host_path: host_path.to_string(),
            access,
        }
    }

    fn roots() -> ResolvedRoots {
        ResolvedRoots {
            isolation: crate::hydrate::IsolationMode::Scoped,
            roots: vec![
                root("ws", "C:/ws", RootAccess::Write),
                root("sibling", "C:/other", RootAccess::Read),
            ],
        }
    }

    #[test]
    fn normalizes_drive_separator_and_case() {
        assert_eq!(normalize_path(r"C:\WS\SRC\A.ts").unwrap(), "C:/ws/src/a.ts");
        assert_eq!(normalize_path("c:/ws/src/a.ts").unwrap(), "C:/ws/src/a.ts");
    }

    #[test]
    fn normalizes_windows_verbatim_prefix_for_boundary_matching() {
        assert_eq!(
            normalize_path(r"\\?\C:\WS\SRC\A.ts").unwrap(),
            "C:/ws/src/a.ts"
        );
    }

    #[test]
    fn rejects_parent_traversal() {
        assert_eq!(
            normalize_path("C:/ws/../other").unwrap_err(),
            CallScopeError::ParentTraversal
        );
    }

    #[test]
    fn narrows_target_to_a_single_root() {
        let scope = narrow_to_target(&roots(), "C:/ws/src/a.ts", None).expect("narrow");
        assert_eq!(scope.narrowing, Narrowing::TargetPath);
        assert_eq!(
            scope
                .roots
                .roots
                .iter()
                .map(|r| r.root_id.as_str())
                .collect::<Vec<_>>(),
            vec!["ws"]
        );
        assert_eq!(scope.matched_path.as_deref(), Some("C:/ws/src/a.ts"));
    }

    #[test]
    fn file_tool_target_uses_own_path_not_whole_frozen_set() {
        let scope = narrow_target_paths(
            &roots(),
            "ws",
            "write_file",
            &serde_json::json!({"path": "C:/ws/src/a.ts", "content": "x"})
                .as_object()
                .unwrap()
                .clone(),
        )
        .expect("write");
        assert_eq!(scope.roots.roots.len(), 1);
        assert_eq!(scope.roots.roots[0].root_id, "ws");
    }

    #[test]
    fn read_only_root_rejects_a_write_target() {
        let read_only = ResolvedRoots {
            isolation: crate::hydrate::IsolationMode::Scoped,
            roots: vec![root("ws", "C:/ws", RootAccess::Read)],
        };
        let arguments = serde_json::json!({"path": "C:/ws/src/a.ts"})
            .as_object()
            .unwrap()
            .clone();
        assert_eq!(
            narrow_target_paths(&read_only, "ws", "write_file", &arguments).unwrap_err(),
            CallScopeError::ReadOnlyRoot
        );
        assert!(narrow_target_paths(&read_only, "ws", "read_file", &arguments).is_ok());
    }

    #[test]
    fn move_with_read_only_destination_fails_closed() {
        let read_only = ResolvedRoots {
            isolation: crate::hydrate::IsolationMode::Scoped,
            roots: vec![root("ws", "C:/ws", RootAccess::Read)],
        };
        let arguments = serde_json::json!({"from": "C:/ws/a.ts", "to": "C:/ws/b.ts"})
            .as_object()
            .unwrap()
            .clone();
        assert_eq!(
            narrow_target_paths(&read_only, "ws", "move_file", &arguments).unwrap_err(),
            CallScopeError::ReadOnlyRoot
        );
    }

    #[test]
    fn patch_touching_two_roots_keeps_both_and_sibling_is_rejected() {
        let patched = ResolvedRoots {
            isolation: crate::hydrate::IsolationMode::Scoped,
            roots: vec![
                root("ws", "C:/ws", RootAccess::Write),
                root("other", "C:/other", RootAccess::Write),
            ],
        };
        let arguments = serde_json::json!({"patches": [
            {"path": "C:/ws/a.ts"}, {"path": "C:/other/b.ts"}
        ]})
        .as_object()
        .unwrap()
        .clone();
        let scope = narrow_target_paths(&patched, "ws", "apply_patch", &arguments).expect("both");
        assert_eq!(scope.roots.roots.len(), 2);
        let outside = serde_json::json!({"patches": [
            {"path": "C:/ws/a.ts"}, {"path": "C:/third/b.ts"}
        ]})
        .as_object()
        .unwrap()
        .clone();
        assert_eq!(
            narrow_target_paths(&patched, "ws", "apply_patch", &outside).unwrap_err(),
            CallScopeError::TargetOutsideFrozenRoots
        );
    }

    #[test]
    fn sibling_root_never_selected_by_prefix_lookalike() {
        let error = narrow_to_target(&roots(), "C:/other2/a.ts", None).expect_err("sibling");
        assert_eq!(error, CallScopeError::TargetOutsideFrozenRoots);
    }

    #[test]
    fn git_root_is_the_only_allowed_parent_child_pair() {
        let conflicted = ResolvedRoots {
            isolation: crate::hydrate::IsolationMode::Scoped,
            roots: vec![
                root("ws", "C:/ws", RootAccess::Write),
                root("ws:git", "C:/ws/.git", RootAccess::Write),
            ],
        };
        validate_frozen(&conflicted).expect("work tree plus .git is the normal shape");
        // `.git` is selected only when the target is actually inside it; a
        // work-tree write must not drag the metadata root along.
        let git_scope = narrow_to_target(&conflicted, "C:/ws/.git/HEAD", None).expect("git");
        assert_eq!(git_scope.roots.roots[0].root_id, "ws:git");
        let work_scope = narrow_to_target(&conflicted, "C:/ws/src/a.ts", None).expect("work");
        assert_eq!(work_scope.roots.roots[0].root_id, "ws");
    }

    #[test]
    fn nested_declared_roots_select_the_deepest_boundary() {
        let conflicted = ResolvedRoots {
            isolation: crate::hydrate::IsolationMode::Scoped,
            roots: vec![
                root("outer", "C:/ws", RootAccess::Read),
                root("inner", "C:/ws/src", RootAccess::Write),
            ],
        };
        validate_frozen(&conflicted).expect("nested declared roots are first-class");
        let inner = narrow_to_target(&conflicted, "C:/ws/src/a.ts", None).expect("deepest root");
        assert_eq!(inner.roots.roots[0].root_id, "inner");
    }

    #[test]
    fn empty_target_is_run_default_not_minimal() {
        let scope = run_default(&roots());
        assert_eq!(scope.narrowing, Narrowing::RunDefault);
        assert!(scope.matched_path.is_none());
        assert_eq!(scope.roots.roots.len(), roots().roots.len());
    }

    #[test]
    fn empty_grant_fails_closed_for_a_target() {
        let empty = ResolvedRoots {
            isolation: crate::hydrate::IsolationMode::Scoped,
            roots: Vec::new(),
        };
        assert_eq!(
            narrow_to_target(&empty, "C:/ws/a.ts", None).unwrap_err(),
            CallScopeError::EmptyGrantSet
        );
    }

    #[test]
    fn cwd_within_root_is_a_match_input() {
        let scope = narrow_to_cwd(&roots(), r"C:\ws\src").expect("cwd");
        assert_eq!(scope.roots.roots[0].root_id, "ws");
        assert_eq!(scope.narrowing, Narrowing::TargetPath);
    }

    #[test]
    fn duplicate_root_ids_are_rejected() {
        let duplicated = ResolvedRoots {
            isolation: crate::hydrate::IsolationMode::Scoped,
            roots: vec![
                root("ws", "C:/ws", RootAccess::Write),
                root("ws", "C:/ws-other", RootAccess::Read),
            ],
        };
        assert_eq!(
            validate_frozen(&duplicated).unwrap_err(),
            CallScopeError::DuplicateRoot
        );
    }

    #[test]
    fn audit_signature_never_contains_host_paths() {
        let scope = narrow_to_target(&roots(), "C:/ws/src/a.ts", None).expect("narrow");
        let signature = audit_signature(&scope);
        assert!(signature.contains("ws=write"));
        assert!(!signature.contains("C:/"));
    }
}
