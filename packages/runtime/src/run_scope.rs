//! Per-run root grants supplied by CP (D-1982 / task-1723).
//!
//! CP freezes `permission_snapshot.roots` for each run. Runtime must consume
//! that result rather than its workspace-level declared-root union, otherwise
//! `scoped` is only a label. The grants travel on the MCP request header
//! (`x-xh-root-grants`) and on the workspace-job start body; both enter the
//! same task-local scope so every `declared_roots()` read in that call sees the
//! narrowed set.

use serde::Deserialize;
use tokio::task_local;

use crate::hydrate::{DeclaredRoot, IsolationMode, ResolvedRoots, RootAccess};

pub const ROOT_GRANTS_HEADER: &str = "x-xh-root-grants";
pub const WORKING_ROOT_HEADER: &str = "x-xh-working-root-id";
const MAX_ROOT_GRANTS: usize = 64;

#[derive(Debug, Clone, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RootGrant {
    pub root_id: String,
    #[serde(default = "default_access")]
    pub access: RootAccess,
}

fn default_access() -> RootAccess {
    RootAccess::Read
}

task_local! {
    static ROOT_GRANTS: Vec<RootGrant>;
    static WORKING_ROOT_ID: String;
}

/// Run `future` with the CP-issued root grants visible to `declared_roots()`.
pub async fn scope_root_grants<F>(grants: Vec<RootGrant>, future: F) -> F::Output
where
    F: std::future::Future,
{
    ROOT_GRANTS.scope(grants, future).await
}

pub fn current_root_grants() -> Option<Vec<RootGrant>> {
    ROOT_GRANTS.try_with(Clone::clone).ok()
}

/// Scope the Run's frozen working-root id for the duration of one tool call.
pub async fn scope_working_root<F>(working_root_id: String, future: F) -> F::Output
where
    F: std::future::Future,
{
    WORKING_ROOT_ID.scope(working_root_id, future).await
}

pub fn current_working_root_id() -> Option<String> {
    WORKING_ROOT_ID
        .try_with(Clone::clone)
        .ok()
        .filter(|root_id| !root_id.trim().is_empty())
}

/// Parse the trusted CP header. Absence is allowed for non-Run surfaces; a
/// present but blank or path-shaped identifier fails closed.
pub fn parse_working_root_header(raw: Option<&str>) -> Result<Option<String>, String> {
    match raw {
        None => Ok(None),
        Some(value) if value.trim().is_empty() => {
            Err("working-root header is present but blank".to_string())
        }
        Some(value) if value.len() > 128 || value.contains(['/', '\\']) || value.contains("..") => {
            Err("working-root header is not an opaque root identifier".to_string())
        }
        Some(value) => Ok(Some(value.trim().to_string())),
    }
}

/// Scope one tool call's concrete target path (or `cwd`) inside the Run grant.
///
/// This is intentionally separate from [`scope_root_grants`]: the grant set is
/// frozen per Run, while the target changes per tool call. The executor reads
/// both and narrows at its own boundary; keeping them as two task-locals
/// prevents a second "grant" source from appearing.
/// Parse the CP header. A malformed or oversized grant list fails closed.
pub fn parse_header(raw: &str) -> Result<Vec<RootGrant>, String> {
    let grants: Vec<RootGrant> = serde_json::from_str(raw)
        .map_err(|error| format!("root grants header is invalid JSON: {error}"))?;
    if grants.len() > MAX_ROOT_GRANTS {
        return Err(format!(
            "root grants header has {} entries; limit is {MAX_ROOT_GRANTS}",
            grants.len()
        ));
    }
    validate(&grants)?;
    Ok(grants)
}

fn validate(grants: &[RootGrant]) -> Result<(), String> {
    let mut seen = std::collections::BTreeSet::new();
    for grant in grants {
        if grant.root_id.trim().is_empty() {
            return Err("root grant has an empty rootId".to_string());
        }
        if !seen.insert(grant.root_id.as_str()) {
            return Err(format!("duplicate root grant for {}", grant.root_id));
        }
    }
    Ok(())
}

/// Apply CP's result to the workspace's declared roots.
///
/// A grant whose rootId is not declared by CP is an inconsistency, not a
/// fallback case: fail closed so a stale snapshot cannot silently widen to the
/// whole workspace. An empty grant list is a valid scoped result (deny all).
/// The frozen grant is a ceiling as well as a selection: a run grant must never
/// widen a root beyond the access declared in the workspace execution spec.
pub fn apply(grants: &[RootGrant], declared: ResolvedRoots) -> Result<ResolvedRoots, String> {
    validate(grants)?;
    let mut by_id = std::collections::BTreeMap::new();
    for root in declared.roots {
        by_id.insert(root.root_id.clone(), root);
    }
    let mut roots = Vec::with_capacity(grants.len());
    for grant in grants {
        let root = by_id.get(&grant.root_id).ok_or_else(|| {
            format!(
                "scoped run references root {} which is not declared in the workspace execution spec",
                grant.root_id
            )
        })?;
        let access = match (&root.access, &grant.access) {
            (RootAccess::Read, RootAccess::Write) => {
                return Err(format!(
                    "scoped run grant for {} widens declared access read -> write",
                    grant.root_id
                ));
            }
            (_, requested) => *requested,
        };
        roots.push(DeclaredRoot {
            root_id: root.root_id.clone(),
            host_path: root.host_path.clone(),
            access,
        });
    }
    Ok(ResolvedRoots {
        isolation: IsolationMode::Scoped,
        roots,
    })
}

/// The working root is an execution default, never an extra permission root.
pub fn require_working_root_in_grants(
    working_root_id: &str,
    roots: &ResolvedRoots,
) -> Result<(), String> {
    let working_root_id = working_root_id.trim();
    if working_root_id.is_empty() {
        return Err("working root id is blank".to_string());
    }
    if working_root_id.ends_with(":git") {
        return Err("derived .git metadata roots cannot be working roots".to_string());
    }
    if roots
        .roots
        .iter()
        .any(|root| root.root_id == working_root_id)
    {
        Ok(())
    } else {
        Err(format!(
            "working root {working_root_id} is not part of the frozen permission roots"
        ))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn declared() -> ResolvedRoots {
        ResolvedRoots {
            isolation: IsolationMode::Workspace,
            roots: vec![
                DeclaredRoot {
                    root_id: "ws".to_string(),
                    host_path: "H:/ws".to_string(),
                    access: RootAccess::Write,
                },
                DeclaredRoot {
                    root_id: "ws:git".to_string(),
                    host_path: "H:/ws/.git".to_string(),
                    access: RootAccess::Write,
                },
            ],
        }
    }

    #[test]
    fn scoped_grants_narrow_and_override_access() {
        let roots = apply(
            &[
                RootGrant {
                    root_id: "ws".to_string(),
                    access: RootAccess::Read,
                },
                RootGrant {
                    root_id: "ws:git".to_string(),
                    access: RootAccess::Write,
                },
            ],
            declared(),
        )
        .expect("apply");
        assert_eq!(roots.isolation, IsolationMode::Scoped);
        assert_eq!(roots.roots.len(), 2);
        assert_eq!(roots.roots[0].access, RootAccess::Read);
        assert_eq!(roots.roots[1].access, RootAccess::Write);
        assert_eq!(roots.roots[0].host_path, "H:/ws");
    }

    #[test]
    fn empty_grants_are_a_fail_closed_scoped_result() {
        let roots = apply(&[], declared()).expect("apply");
        assert_eq!(roots.isolation, IsolationMode::Scoped);
        assert!(roots.roots.is_empty());
    }

    #[test]
    fn undeclared_root_fails_closed() {
        let error = apply(
            &[RootGrant {
                root_id: "ws:other".to_string(),
                access: RootAccess::Read,
            }],
            declared(),
        )
        .expect_err("unknown root must fail");
        assert!(error.contains("not declared"), "{error}");
    }

    #[test]
    fn duplicate_grants_are_rejected() {
        let error =
            parse_header(r#"[{"rootId":"ws","access":"read"},{"rootId":"ws","access":"write"}]"#)
                .expect_err("duplicates must fail");
        assert!(error.contains("duplicate"), "{error}");
    }

    #[test]
    fn header_parses_the_cp_shape() {
        let grants = parse_header(
            r#"[{"rootId":"ws","access":"write"},{"rootId":"ws:git","access":"read"}]"#,
        )
        .expect("header");
        assert_eq!(grants.len(), 2);
        assert_eq!(grants[1].access, RootAccess::Read);
    }

    #[test]
    fn a_grant_cannot_widen_a_declared_read_root_to_write() {
        let error = apply(
            &[RootGrant {
                root_id: "ws".to_string(),
                access: RootAccess::Write,
            }],
            ResolvedRoots {
                isolation: IsolationMode::Workspace,
                roots: vec![DeclaredRoot {
                    root_id: "ws".to_string(),
                    host_path: "H:/workspace".to_string(),
                    access: RootAccess::Read,
                }],
            },
        )
        .expect_err("declared read must be a ceiling");

        assert!(error.contains("widens"), "{error}");
    }

    #[test]
    fn working_root_must_be_a_declared_grant_and_never_git_metadata() {
        let declared = ResolvedRoots {
            isolation: IsolationMode::Scoped,
            roots: vec![DeclaredRoot {
                root_id: "root-work".to_string(),
                host_path: "H:/work".to_string(),
                access: RootAccess::Write,
            }],
        };
        require_working_root_in_grants("root-work", &declared).expect("declared working root");
        assert!(
            require_working_root_in_grants("root-other", &declared)
                .expect_err("unknown working root")
                .contains("not part")
        );
        assert!(
            require_working_root_in_grants("root-work:git", &declared)
                .expect_err("git metadata root")
                .contains("cannot be working roots")
        );
    }

    #[test]
    fn working_root_header_is_opaque_and_fails_closed_when_blank() {
        assert_eq!(
            parse_working_root_header(Some(" root-a ")).expect("opaque id"),
            Some("root-a".to_string())
        );
        assert!(parse_working_root_header(None).expect("absent").is_none());
        assert!(parse_working_root_header(Some("  ")).is_err());
        assert!(parse_working_root_header(Some("../escape")).is_err());
    }
}
