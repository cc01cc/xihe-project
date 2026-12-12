//! Per-call root narrowing inside one Run's frozen grant set.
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
//! The important boundary: it can **only shrink** the frozen set. A duplicated
//! root path, empty grant, ambiguous parent/child pair, blank target or `..`
//! escape all fail closed. `.git` is the one intentional child root.
//!
//! * A call with no explicit target is recorded as `RunDefault`, not a minimal path.
//!   `exec` is the main case: the command string is not a path, so Runtime cannot
//!   pretend to know what it will touch.
//! * `.git` stays an independent root: it is never inferred into a work-tree write
//!   grant; a `git commit` passes only when CP's frozen set has a `.git` root.

pub(crate) use std::path::Path;

pub(crate) use crate::hydrate::{DeclaredRoot, ResolvedRoots, RootAccess};
mod consts;
mod paths;
mod scope;
mod types;
pub use consts::*;
pub use paths::*;
pub use scope::*;
pub use types::*;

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
