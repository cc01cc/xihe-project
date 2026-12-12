use super::*;

/// Inputs from the job route (`windows-mxc` workspaces).
pub struct MxcJobRequest {
    pub workspace_path: String,
    pub command: String,
    pub args: Vec<String>,
    pub cwd: Option<String>,
    pub env: BTreeMap<String, String>,
    pub timeout_secs: u64,
    /// The verdict CP computed for this call. Runtime validates the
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
    // Callers without an execution spec have no access declaration; the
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

/// Build the MXC job policy from the resolved root set.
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
    // `request.narrowing` is the verdict CP computed for this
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
        "MXC job root scope"
    );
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
    // The SDK path must not depend on `wxc-exec.exe`. The field stays populated
    // for the serialized plan contract/debug tooling, but resolving the
    // executable is deliberately not a launch precondition.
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
    // The worker identifies itself through its argv (`--file-worker`),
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

pub(crate) fn policy_env_error(error: MxcEnvError) -> JobEngineError {
    JobEngineError::PolicyDenied(format!("{}: {error}", error.code()))
}
