//! MXC job adapter (PLAN-0394).
//!
//! Translates a route-level request into a PLAN-0393 `LaunchPlan`. The
//! production path executes the policy in-process through `mxc-sdk`
//! (`LaunchPlan::mxc_sdk`); `program` is a diagnostic placeholder, not a
//! requirement that `wxc-exec.exe` exists. The engine owns whichever launcher
//! the plan selects; this module only assembles the policy (decision #3/#5) and
//! never leaks the artifact path upward.

use std::collections::BTreeMap;
use std::collections::BTreeSet;
use std::path::{Path, PathBuf};

use crate::hydrate::{IsolationMode, ResolvedRoots, RootAccess};
use crate::job_engine::{JobEngineError, LaunchPlan};
use crate::process_guard::{
    FilesystemPolicy, MxcEnvError, MxcPolicyRequest, build_mxc_policy_checked, resolve_mxc_env,
};

/// Inputs from the job route (`windows-mxc` workspaces).
pub struct MxcJobRequest {
    pub workspace_path: String,
    pub command: String,
    pub args: Vec<String>,
    pub cwd: Option<String>,
    pub env: BTreeMap<String, String>,
    pub timeout_secs: u64,
    /// task-1745: the verdict CP computed for this call. Runtime validates the
    /// supplied `cwd` against the already-narrowed set but keeps that set
    /// unchanged; without `cwd` it records `run-default`.
    pub narrowing: crate::call_scope::Narrowing,
}

/// Builds the `LaunchPlan` for one MXC job and writes its policy artifact into
/// the job's output directory (removed by cleanup / TTL / startup reap).
pub fn build_mxc_job(
    request: MxcJobRequest,
    job_output_dir: &Path,
) -> Result<LaunchPlan, JobEngineError> {
    // Legacy callers without a spec have no access declaration; the historical
    // whole-workspace grant is `workspace` isolation, not a stronger default.
    build_mxc_job_with_roots(
        request,
        &ResolvedRoots {
            isolation: IsolationMode::Workspace,
            roots: Vec::new(),
        },
        job_output_dir,
    )
}

/// task-1723 / D-1982: build the MXC job policy from the resolved root set.
///
/// `roots.isolation` decides the primary workspace grant and each declared
/// root's `access` axis decides which MXC list it lands in. Read roots never
/// appear in `readwritePaths`; a duplicate path is promoted to write only if
/// at least one declaration is write, and the conflict is logged.
pub fn build_mxc_job_with_roots(
    request: MxcJobRequest,
    roots: &ResolvedRoots,
    job_output_dir: &Path,
) -> Result<LaunchPlan, JobEngineError> {
    // task-1745: `request.narrowing` is the verdict CP computed for this
    // call. Runtime only verifies that the supplied cwd lies within the
    // already-narrowed roots; it must not re-derive a smaller set here, or a
    // git mutation would lose the independent `.git` root CP deliberately
    // included. No cwd keeps the CP/run set and records run-default.
    let cwd_scope = if let Some(cwd) = request
        .cwd
        .as_deref()
        .filter(|value| !value.trim().is_empty())
    {
        crate::call_scope::narrow_to_cwd(roots, cwd).map_err(|error| {
            JobEngineError::PolicyDenied(format!("call scope {error}: cwd={cwd}"))
        })?
    } else {
        crate::call_scope::run_default(roots)
    };
    if request.narrowing == crate::call_scope::Narrowing::TargetPath
        && cwd_scope.narrowing != crate::call_scope::Narrowing::TargetPath
    {
        return Err(JobEngineError::PolicyDenied(
            "call scope target-path declared but no cwd was supplied".to_string(),
        ));
    }
    tracing::info!(
        narrowing = cwd_scope.narrowing.as_str(),
        roots = %crate::call_scope::audit_signature(
            &crate::call_scope::CallScope {
                narrowing: cwd_scope.narrowing,
                roots: roots.clone(),
                matched_path: cwd_scope.matched_path.clone(),
            }
        ),
        "task-1745: MXC job root scope"
    );
    let roots = roots;
    let workspace = PathBuf::from(&request.workspace_path);
    let cwd = request
        .cwd
        .filter(|value| !value.trim().is_empty())
        .map(PathBuf::from)
        .unwrap_or_else(|| workspace.clone());
    let file_worker = request.args.iter().any(|arg| arg == "--file-worker");
    // Validate and resolve env before resolving or starting the launcher. An
    // invalid key therefore returns POLICY_DENIED without writing a policy file.
    let worker_env = if request.env.is_empty() {
        if file_worker {
            resolve_mxc_env(&BTreeMap::new(), true).map_err(policy_env_error)?
        } else {
            BTreeMap::new()
        }
    } else {
        resolve_mxc_env(&request.env, true).map_err(policy_env_error)?
    };
    // D-1985: the SDK path must not depend on `wxc-exec.exe`. The field stays
    // populated for the serialized plan contract/debug tooling, but resolution
    // of the legacy executable is deliberately not a launch precondition.
    let executable = "mxc-sdk".to_string();
    let mut args = request.args;
    let granted_roots = mxc_granted_roots(&workspace, roots);
    let mut worker_parents = BTreeSet::new();
    for root in granted_roots
        .readonly
        .iter()
        .chain(&granted_roots.readwrite)
    {
        if let Some(parent) = root.parent() {
            worker_parents.insert(parent.to_path_buf());
        }
    }
    if file_worker {
        for root in &roots.roots {
            args.push("--root".to_string());
            args.push(format!("{}={}", root.root_id, root.host_path));
        }
    }
    // task-544: the worker identifies itself through its argv (`--file-worker`),
    // so its empty-env path carries only the startup allowlist.
    let MxcGrantedRoots {
        readonly,
        readwrite,
    } = granted_roots;
    let mut policy_readonly = readonly.clone();
    if file_worker {
        policy_readonly.extend(worker_parents);
    }
    let policy = build_mxc_policy_checked(&MxcPolicyRequest {
        program: request.command,
        args,
        cwd: cwd.clone(),
        env: worker_env,
        timeout_ms: request.timeout_secs.saturating_mul(1_000),
        // Rust's canonicalize needs traverse/read access to the workspace's
        // parent on MXC. Keep this extra read grant limited to the fixed
        // file-worker executable; its lexical/canonical checks still reject
        // every caller-supplied path outside WorkspaceStorage.
        read_only_roots: policy_readonly,
        read_write_roots: readwrite.clone(),
    })
    .map_err(policy_env_error)?;
    std::fs::create_dir_all(job_output_dir).map_err(|error| {
        JobEngineError::Unavailable(format!("job output dir creation failed: {error}"))
    })?;
    let policy_path = job_output_dir.join("policy.json");
    let bytes = serde_json::to_vec_pretty(&policy).map_err(|error| {
        JobEngineError::Unavailable(format!("MXC policy serialization failed: {error}"))
    })?;
    std::fs::write(&policy_path, bytes).map_err(|error| {
        JobEngineError::Unavailable(format!("MXC policy write failed: {error}"))
    })?;
    let policy_path = if policy_path.is_absolute() {
        policy_path
    } else {
        std::env::current_dir()
            .map_err(|error| {
                JobEngineError::Unavailable(format!("Runtime current dir lookup failed: {error}"))
            })?
            .join(policy_path)
    };
    Ok(LaunchPlan {
        backend_kind: "windows-mxc".to_string(),
        backend_revision: "builtin".to_string(),
        program: executable,
        args: vec![policy_path.to_string_lossy().into_owned()],
        cwd: Some(cwd),
        env: BTreeMap::new(),
        timeout_ms: request.timeout_secs.saturating_mul(1_000),
        shell: false,
        grants: FilesystemPolicy {
            read_only_roots: readonly,
            read_write_roots: readwrite,
        },
        policy_artifact: Some(policy_path),
        mxc_sdk: Some(crate::job_engine::MxcSdkPlan {
            containment: crate::job_engine::MxcContainment::ProcessContainer,
        }),
    })
}

fn policy_env_error(error: MxcEnvError) -> JobEngineError {
    JobEngineError::PolicyDenied(format!("{}: {error}", error.code()))
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
struct MxcGrantedRoots {
    readonly: Vec<PathBuf>,
    readwrite: Vec<PathBuf>,
}

/// task-1723: split the primary workspace and declared roots by access.
///
/// Path de-duplication is case-insensitive on Windows (the same physical root
/// must not appear in both MXC lists); a write declaration wins over a read
/// declaration for the same path and the promotion is logged.
fn mxc_granted_roots(workspace: &Path, roots: &ResolvedRoots) -> MxcGrantedRoots {
    let mut grants = MxcGrantedRoots::default();
    let workspace_access = if roots.isolation.is_scoped() {
        None
    } else {
        Some(RootAccess::Write)
    };
    if let Some(access) = workspace_access {
        add_grant(&mut grants, workspace.to_path_buf(), access, "workspace");
    }
    for root in &roots.roots {
        let trimmed = root.host_path.trim();
        if trimmed.is_empty() {
            continue;
        }
        let path = PathBuf::from(trimmed);
        if path.is_absolute() {
            add_grant(&mut grants, path, root.access, &root.root_id);
        }
    }
    grants
}

fn add_grant(grants: &mut MxcGrantedRoots, path: PathBuf, access: RootAccess, root_id: &str) {
    let key = grant_key(&path);
    if grants
        .readwrite
        .iter()
        .any(|existing| grant_key(existing) == key)
    {
        if !grants
            .readonly
            .iter()
            .any(|existing| grant_key(existing) == key)
        {
            tracing::debug!(root_id, path = %path.display(), "MXC write grant already present");
        }
        return;
    }
    if access.is_write() {
        if let Some(index) = grants
            .readonly
            .iter()
            .position(|existing| grant_key(existing) == key)
        {
            grants.readonly.remove(index);
            tracing::warn!(
                root_id,
                path = %path.display(),
                "MXC root declared both read and write; promoting to write"
            );
        }
        grants.readwrite.push(path);
    } else if !grants
        .readonly
        .iter()
        .any(|existing| grant_key(existing) == key)
    {
        grants.readonly.push(path);
    }
}

fn grant_key(path: &Path) -> String {
    path.to_string_lossy()
        .replace('/', "\\")
        .trim_end_matches('\\')
        .to_lowercase()
}

/// 0390-shaped capability for the MXC backend; `canIsolateFilesystem=true` is
/// the only capability difference from the host adapter (decision #15 in
/// PLAN-0393 keeps capability content adapter-owned).
pub fn mxc_capability(
    probe: &crate::process_guard::BackendCapabilitySnapshot,
) -> serde_json::Value {
    serde_json::json!({
        "backendKind": probe.backend_kind,
        "backendRevision": probe.backend_revision,
        "maturity": probe.maturity,
        "executionMode": probe.execution_mode,
        "canStart": true,
        "canCancel": true,
        "canStreamOutput": true,
        "canIsolateFilesystem": true,
        "available": probe.available,
        "unavailableReason": probe.reason,
        "reason": probe.reason,
    })
}
#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn build_mxc_job_writes_the_policy_into_the_job_output_dir() {
        let root = PathBuf::from("target/.tmp")
            .join(format!("xihe-mxc-adapter-test-{}", uuid::Uuid::new_v4()));
        let mut env = BTreeMap::new();
        env.insert("NODE_ENV".to_string(), "test".to_string());
        let plan = build_mxc_job(
            MxcJobRequest {
                workspace_path: std::env::temp_dir().to_string_lossy().into_owned(),
                command: "cmd".to_string(),
                args: vec!["/C".to_string(), "exit 0".to_string()],
                cwd: None,
                env,
                narrowing: crate::call_scope::Narrowing::RunDefault,
                timeout_secs: 5,
            },
            &root,
        )
        .expect("mxc job plan");
        let policy_path = plan.policy_artifact.clone().expect("policy artifact");
        assert!(policy_path.is_absolute());
        assert!(policy_path.starts_with(std::env::current_dir().unwrap().join(&root)));
        assert_eq!(plan.args, vec![policy_path.to_string_lossy().into_owned()]);
        assert_eq!(plan.backend_kind, "windows-mxc");
        assert_eq!(
            plan.program, "mxc-sdk",
            "the SDK path must not require wxc-exec.exe to be installed"
        );
        assert_eq!(plan.timeout_ms, 5_000);
        assert!(
            plan.env.is_empty(),
            "MXC must receive env through policy process.env, not the launcher"
        );
        let policy: serde_json::Value =
            serde_json::from_slice(&std::fs::read(&policy_path).expect("policy file"))
                .expect("policy json");
        assert_eq!(policy["containment"], "processcontainer");
        assert_eq!(policy["process"]["timeout"], 5_000u64);
        assert!(
            policy["filesystem"]["readwritePaths"]
                .as_array()
                .is_some_and(|paths| !paths.is_empty())
        );
        let env_names = policy["process"]["env"]
            .as_array()
            .expect("MXC policy replacement env")
            .iter()
            .filter_map(|entry| entry.as_str())
            .filter_map(|entry| entry.split_once('=').map(|(key, _)| key))
            .collect::<Vec<_>>();
        assert!(env_names.contains(&"NODE_ENV"), "{env_names:?}");
        assert!(
            env_names.iter().any(|key| key.eq_ignore_ascii_case("PATH")),
            "startup PATH must survive the replacement env: {env_names:?}"
        );
        assert!(
            env_names
                .iter()
                .any(|key| key.eq_ignore_ascii_case("SystemRoot")),
            "startup SystemRoot must survive the replacement env: {env_names:?}"
        );
        std::fs::remove_dir_all(root).expect("remove adapter test output");
    }

    #[test]
    fn invalid_job_env_fails_before_policy_write_or_launcher_resolution() {
        let root = PathBuf::from("target/.tmp").join(format!(
            "xihe-mxc-invalid-env-test-{}",
            uuid::Uuid::new_v4()
        ));
        let mut env = BTreeMap::new();
        env.insert("NODE=ENV".to_string(), "value-must-not-leak".to_string());
        let error = build_mxc_job(
            MxcJobRequest {
                workspace_path: std::env::temp_dir().to_string_lossy().into_owned(),
                command: "cmd".to_string(),
                args: vec!["/C".to_string(), "exit 0".to_string()],
                cwd: None,
                env,
                narrowing: crate::call_scope::Narrowing::RunDefault,
                timeout_secs: 5,
            },
            &root,
        )
        .expect_err("invalid env must fail before launch");

        assert_eq!(error.code(), "POLICY_DENIED");
        assert!(!error.reason().contains("value-must-not-leak"));
        assert!(!root.exists(), "no policy artifact may be written");
    }

    /// task-979: every declared root gets its own read/write grant in one MXC
    /// policy, and the file worker receives the root table it routes by.
    #[test]
    fn multi_root_policy_grants_each_declared_root() {
        let root = PathBuf::from("target/.tmp")
            .join(format!("xihe-mxc-multi-root-test-{}", uuid::Uuid::new_v4()));
        let primary = std::env::temp_dir().join("xihe-mxc-primary");
        let second = std::env::temp_dir().join("xihe-mxc-second");
        let plan = build_mxc_job_with_roots(
            MxcJobRequest {
                workspace_path: primary.to_string_lossy().into_owned(),
                command: "xihe-runtime.exe".to_string(),
                args: vec!["--file-worker".to_string()],
                cwd: None,
                env: BTreeMap::new(),
                narrowing: crate::call_scope::Narrowing::RunDefault,
                timeout_secs: 30,
            },
            &crate::hydrate::ResolvedRoots {
                isolation: IsolationMode::Workspace,
                roots: vec![
                    crate::hydrate::DeclaredRoot {
                        root_id: "ws-primary".to_string(),
                        host_path: primary.to_string_lossy().into_owned(),
                        access: RootAccess::Write,
                    },
                    crate::hydrate::DeclaredRoot {
                        root_id: "root-b".to_string(),
                        host_path: second.to_string_lossy().into_owned(),
                        access: RootAccess::Write,
                    },
                ],
            },
            &root,
        )
        .expect("mxc multi-root plan");
        let policy_path = plan.policy_artifact.clone().expect("policy artifact");
        let policy: serde_json::Value =
            serde_json::from_slice(&std::fs::read(&policy_path).expect("policy file"))
                .expect("policy json");
        println!(
            "task-979 multi-root policy filesystem: {}",
            policy["filesystem"]
        );
        let granted = policy["filesystem"]["readwritePaths"]
            .as_array()
            .expect("readwritePaths")
            .iter()
            .filter_map(|value| value.as_str())
            .collect::<Vec<_>>();
        assert_eq!(
            granted.len(),
            2,
            "each root must be granted once: {granted:?}"
        );
        assert!(granted.iter().any(|path| path.contains("xihe-mxc-second")));
        assert_eq!(plan.grants.read_write_roots.len(), 2);
        let command_line = policy["process"]["commandLine"]
            .as_str()
            .expect("commandLine");
        assert!(command_line.contains("--root"), "{command_line}");
        assert!(
            command_line.contains(&format!("root-b={}", second.to_string_lossy())),
            "{command_line}"
        );
        std::fs::remove_dir_all(root).expect("remove adapter test output");
    }

    fn resolved_roots(
        isolation: IsolationMode,
        roots: &[(&str, &Path, RootAccess)],
    ) -> ResolvedRoots {
        ResolvedRoots {
            isolation,
            roots: roots
                .iter()
                .map(
                    |(root_id, host_path, access)| crate::hydrate::DeclaredRoot {
                        root_id: root_id.to_string(),
                        host_path: host_path.to_string_lossy().into_owned(),
                        access: *access,
                    },
                )
                .collect(),
        }
    }

    fn policy_lists(plan: &LaunchPlan) -> (Vec<String>, Vec<String>) {
        let policy_path = plan.policy_artifact.as_deref().expect("policy artifact");
        let policy: serde_json::Value =
            serde_json::from_slice(&std::fs::read(policy_path).expect("policy file"))
                .expect("policy json");
        let readonly = policy["filesystem"]["readonlyPaths"]
            .as_array()
            .expect("readonlyPaths")
            .iter()
            .filter_map(|value| value.as_str().map(str::to_string))
            .collect();
        let readwrite = policy["filesystem"]["readwritePaths"]
            .as_array()
            .expect("readwritePaths")
            .iter()
            .filter_map(|value| value.as_str().map(str::to_string))
            .collect();
        (readonly, readwrite)
    }

    fn normalize(path: &Path) -> String {
        path.to_string_lossy()
            .replace('/', "\\")
            .trim_end_matches('\\')
            .to_lowercase()
    }

    #[test]
    fn read_root_never_lands_in_readwrite_paths() {
        let root = PathBuf::from("target/.tmp")
            .join(format!("xihe-mxc-access-read-{}", uuid::Uuid::new_v4()));
        let primary = std::env::temp_dir().join("xihe-mxc-access-primary");
        let read_only = std::env::temp_dir().join("xihe-mxc-access-readonly");
        let plan = build_mxc_job_with_roots(
            MxcJobRequest {
                workspace_path: primary.to_string_lossy().into_owned(),
                command: "cmd".to_string(),
                args: vec!["/C".to_string(), "exit 0".to_string()],
                cwd: None,
                env: BTreeMap::new(),
                narrowing: crate::call_scope::Narrowing::RunDefault,
                timeout_secs: 5,
            },
            &resolved_roots(
                IsolationMode::Scoped,
                &[
                    ("ws-primary", &primary, RootAccess::Write),
                    ("read-only", &read_only, RootAccess::Read),
                ],
            ),
            &root,
        )
        .expect("mxc read policy");
        let (readonly, readwrite) = policy_lists(&plan);
        let read_only_key = normalize(&read_only);
        assert!(
            readonly
                .iter()
                .any(|path| normalize(Path::new(path)) == read_only_key),
            "read grant must be present: {readonly:?}"
        );
        assert!(
            readwrite
                .iter()
                .all(|path| normalize(Path::new(path)) != read_only_key),
            "read grant leaked into readwritePaths: {readwrite:?}"
        );
        assert!(
            plan.grants
                .read_write_roots
                .iter()
                .all(|path| normalize(path) != read_only_key),
            "LaunchPlan write grants leaked: {:?}",
            plan.grants.read_write_roots
        );
        std::fs::remove_dir_all(root).expect("remove adapter test output");
    }

    #[test]
    fn write_root_lands_in_readwrite_paths() {
        let root = PathBuf::from("target/.tmp")
            .join(format!("xihe-mxc-access-write-{}", uuid::Uuid::new_v4()));
        let primary = std::env::temp_dir().join("xihe-mxc-access-write-primary");
        let writable = std::env::temp_dir().join("xihe-mxc-access-writable");
        let plan = build_mxc_job_with_roots(
            MxcJobRequest {
                workspace_path: primary.to_string_lossy().into_owned(),
                command: "cmd".to_string(),
                args: vec!["/C".to_string(), "exit 0".to_string()],
                cwd: None,
                env: BTreeMap::new(),
                narrowing: crate::call_scope::Narrowing::RunDefault,
                timeout_secs: 5,
            },
            &resolved_roots(
                IsolationMode::Scoped,
                &[
                    ("ws-primary", &primary, RootAccess::Read),
                    ("writable", &writable, RootAccess::Write),
                ],
            ),
            &root,
        )
        .expect("mxc write policy");
        let (_, readwrite) = policy_lists(&plan);
        let writable_key = normalize(&writable);
        assert!(
            readwrite
                .iter()
                .any(|path| normalize(Path::new(path)) == writable_key),
            "write grant missing from readwritePaths: {readwrite:?}"
        );
        std::fs::remove_dir_all(root).expect("remove adapter test output");
    }

    #[test]
    fn scoped_workspace_primary_root_is_not_writable_and_workspace_mode_is() {
        let root = PathBuf::from("target/.tmp")
            .join(format!("xihe-mxc-access-scope-{}", uuid::Uuid::new_v4()));
        let primary = std::env::temp_dir().join("xihe-mxc-access-scope-primary");
        let scoped = build_mxc_job_with_roots(
            MxcJobRequest {
                workspace_path: primary.to_string_lossy().into_owned(),
                command: "cmd".to_string(),
                args: vec!["/C".to_string(), "exit 0".to_string()],
                cwd: None,
                env: BTreeMap::new(),
                narrowing: crate::call_scope::Narrowing::RunDefault,
                timeout_secs: 5,
            },
            &resolved_roots(
                IsolationMode::Scoped,
                &[("ws-primary", &primary, RootAccess::Read)],
            ),
            &root,
        )
        .expect("scoped policy");
        let (_, readwrite) = policy_lists(&scoped);
        assert!(
            readwrite.is_empty(),
            "scoped primary must not be auto-writable: {readwrite:?}"
        );

        let workspace_mode_root = root.join("workspace-mode");
        let workspace_mode = build_mxc_job_with_roots(
            MxcJobRequest {
                workspace_path: primary.to_string_lossy().into_owned(),
                command: "cmd".to_string(),
                args: vec!["/C".to_string(), "exit 0".to_string()],
                cwd: None,
                env: BTreeMap::new(),
                narrowing: crate::call_scope::Narrowing::RunDefault,
                timeout_secs: 5,
            },
            &resolved_roots(
                IsolationMode::Workspace,
                &[("ws-primary", &primary, RootAccess::Read)],
            ),
            &workspace_mode_root,
        )
        .expect("workspace policy");
        let (_, readwrite) = policy_lists(&workspace_mode);
        assert!(
            readwrite
                .iter()
                .any(|path| normalize(Path::new(path)) == normalize(&primary)),
            "workspace isolation must write-grant the primary: {readwrite:?}"
        );
        std::fs::remove_dir_all(root).expect("remove adapter test output");
    }

    #[test]
    fn same_path_read_and_write_promotes_to_write() {
        let root = PathBuf::from("target/.tmp")
            .join(format!("xihe-mxc-access-conflict-{}", uuid::Uuid::new_v4()));
        let primary = std::env::temp_dir().join("xihe-mxc-access-conflict-primary");
        let plan = build_mxc_job_with_roots(
            MxcJobRequest {
                workspace_path: primary.to_string_lossy().into_owned(),
                command: "cmd".to_string(),
                args: vec!["/C".to_string(), "exit 0".to_string()],
                cwd: None,
                env: BTreeMap::new(),
                narrowing: crate::call_scope::Narrowing::RunDefault,
                timeout_secs: 5,
            },
            &resolved_roots(
                IsolationMode::Scoped,
                &[
                    ("same-read", &primary, RootAccess::Read),
                    ("same-write", &primary, RootAccess::Write),
                ],
            ),
            &root,
        )
        .expect("conflict policy");
        let (readonly, readwrite) = policy_lists(&plan);
        let primary_key = normalize(&primary);
        assert_eq!(
            readonly
                .iter()
                .filter(|path| normalize(Path::new(path)) == primary_key)
                .count(),
            0,
            "write must remove the read copy: {readonly:?}"
        );
        assert_eq!(
            readwrite
                .iter()
                .filter(|path| normalize(Path::new(path)) == primary_key)
                .count(),
            1,
            "write grant must appear exactly once: {readwrite:?}"
        );
        std::fs::remove_dir_all(root).expect("remove adapter test output");
    }

    /// D-1982 decision: a read-only parent plus a writable child means the
    /// child wins for its subtree and the parent stays read-only outside it.
    ///
    /// This is the real MXC 0.8.0 behavior measured on 2026-12-01 with
    /// `wxc-exec.exe --probe` reporting `base-container`:
    /// child write succeeded, parent write failed with `EPERM`. The test is
    /// opt-in because it requires a verified MXC binary; absent that it is
    /// UNMEASURED, never a silent skip reported as PASS.
    ///
    /// Run:
    /// `$env:XIHE_MXC_EXECUTABLE='<wxc-exec.exe>'; cargo test --locked --lib
    ///  job_mxc_adapter::tests::mxc_parent_readonly_child_readwrite_priority_probe
    ///  -- --ignored --nocapture`
    #[test]
    #[ignore = "requires verified wxc-exec; set XIHE_MXC_EXECUTABLE to run"]
    fn mxc_parent_readonly_child_readwrite_priority_probe() {
        let executable = std::env::var("XIHE_MXC_EXECUTABLE")
            .expect("XIHE_MXC_EXECUTABLE must point at wxc-exec.exe");
        assert!(
            Path::new(&executable).is_file(),
            "wxc-exec not found: {executable}"
        );
        let base =
            std::env::temp_dir().join(format!("xihe-mxc-priority-probe-{}", uuid::Uuid::new_v4()));
        let parent = base.join("parent");
        let child = parent.join("child");
        std::fs::create_dir_all(&child).expect("priority probe tree");
        let child_marker = child.join("child-write.txt");
        let parent_marker = parent.join("parent-write.txt");
        let node = std::process::Command::new("where")
            .arg("node")
            .output()
            .ok()
            .and_then(|output| {
                String::from_utf8_lossy(&output.stdout)
                    .lines()
                    .next()
                    .map(str::trim)
                    .filter(|line| !line.is_empty())
                    .map(str::to_string)
            })
            .expect("node.exe on PATH");
        let node_dir = Path::new(&node).parent().expect("node dir");
        let script = format!(
            concat!(
                "const fs=require('fs');const r={{childWrite:false,parentWrite:false}};",
                "try{{fs.writeFileSync(String.raw`{}`,'child');r.childWrite=true}}catch(e){{r.childError=String(e)}};",
                "try{{fs.writeFileSync(String.raw`{}`,'parent');r.parentWrite=true}}catch(e){{r.parentError=String(e)}};",
                "console.log(JSON.stringify(r));"
            ),
            child_marker.display(),
            parent_marker.display()
        );
        let policy_path = base.join("policy.json");
        let policy = serde_json::json!({
            "version": "0.8.0-alpha",
            "containment": "processcontainer",
            "process": {
                "commandLine": format!("\"{}\" -e \"{}\"", node, script.replace('"', "\\\"").replace('\\', "\\\\")),
                "cwd": child.to_string_lossy(),
                "timeout": 30000
            },
            "filesystem": {
                "readonlyPaths": [node_dir.to_string_lossy(), base.parent().unwrap_or(&base).to_string_lossy(), parent.to_string_lossy()],
                "readwritePaths": [child.to_string_lossy()]
            },
            "fallback": { "allowDaclMutation": true },
            "network": {
                "egress": { "default": "allow" },
                "ingress": { "default": "allow", "hostLoopback": "allow" }
            },
            "processContainer": {
                "capabilities": ["internetClient", "privateNetworkClientServer"]
            },
            "ui": { "disable": false }
        });
        std::fs::write(&policy_path, serde_json::to_vec_pretty(&policy).unwrap())
            .expect("priority policy");
        let output = std::process::Command::new(&executable)
            .arg(&policy_path)
            .output()
            .expect("run wxc-exec priority probe");
        println!(
            "task-1723 priority probe stderr: {}",
            String::from_utf8_lossy(&output.stderr)
        );
        println!(
            "task-1723 priority probe stdout: {}",
            String::from_utf8_lossy(&output.stdout)
        );
        assert!(output.status.success(), "wxc-exec priority probe failed");
        let json_line = String::from_utf8_lossy(&output.stdout)
            .lines()
            .rfind(|line| !line.trim().is_empty())
            .map(str::to_string)
            .expect("probe output line");
        let result: serde_json::Value = serde_json::from_str(&json_line).expect("probe JSON");
        assert_eq!(result["childWrite"], true, "child grant must win: {result}");
        assert_eq!(
            result["parentWrite"], false,
            "parent read-only must still deny writes outside the child: {result}"
        );
        assert!(
            result["parentError"]
                .as_str()
                .unwrap_or_default()
                .contains("EPERM"),
            "parent denial must be an OS EPERM: {result}"
        );
        std::fs::remove_dir_all(&base).expect("remove priority probe tree");
    }

    /// task-544: a file-worker job must not force the caller-environment merge.
    /// Its environment is the allowlist only, and it identifies itself by argv.
    #[test]
    fn file_worker_policy_env_is_allowlist_only() {
        let root = PathBuf::from("target/.tmp")
            .join(format!("xihe-mxc-worker-test-{}", uuid::Uuid::new_v4()));
        let plan = build_mxc_job(
            MxcJobRequest {
                workspace_path: std::env::temp_dir().to_string_lossy().into_owned(),
                command: "xihe-runtime.exe".to_string(),
                args: vec!["--file-worker".to_string(), "--workspace".to_string()],
                cwd: None,
                env: BTreeMap::new(),
                narrowing: crate::call_scope::Narrowing::RunDefault,
                timeout_secs: 30,
            },
            &root,
        )
        .expect("mxc file-worker plan");
        let policy_path = plan.policy_artifact.clone().expect("policy artifact");
        let policy: serde_json::Value =
            serde_json::from_slice(&std::fs::read(&policy_path).expect("policy file"))
                .expect("policy json");
        let names = policy["process"]["env"]
            .as_array()
            .expect("file worker must still get the allowlisted system variables")
            .iter()
            .map(|entry| {
                let rendered = entry.as_str().unwrap_or_default();
                rendered
                    .split_once('=')
                    .map(|(key, _)| key.to_string())
                    .unwrap_or_default()
            })
            .collect::<Vec<_>>();
        assert!(
            !names.iter().any(|name| name == "XIHE_FILE_WORKER"),
            "the file-worker marker must be gone: {names:?}"
        );
        let unexpected = names
            .iter()
            .filter(|name| !crate::process_guard::SANDBOX_ENV_ALLOWLIST.contains(&name.as_str()))
            .collect::<Vec<_>>();
        assert!(
            unexpected.is_empty(),
            "file worker env must be allowlist-only: {unexpected:?}"
        );
        assert!(
            plan.env.is_empty(),
            "file-worker env must be carried by the MXC policy"
        );
        #[cfg(windows)]
        {
            assert!(names.iter().any(|name| name == "PATH"), "{names:?}");
            assert!(names.iter().any(|name| name == "SystemRoot"), "{names:?}");
        }
        println!("task-552 file-worker policy env names: {names:?}");
        std::fs::remove_dir_all(root).expect("remove worker test output");
    }
}
