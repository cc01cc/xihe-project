use super::*;

/// **NOT on the production path.**
///
/// Production one-shot execution goes through `job_engine::start_windows`, which
/// validates cwd via `job_engine::validate_cwd` for BOTH execution modes. This
/// entry point has no production caller; only this module's own `#[cfg(test)]`
/// code calls it.
///
/// It is also **weaker** than the production path:
///
/// - grants come from `request.filesystem` (caller-supplied) instead of being
///   derived from the workspace by `build_host_job` / `build_mxc_job`;
/// - the host branch (`execute_host`) performs no path check at all;
/// - `cwd` is mandatory here, while `validate_cwd` falls back to the first
///   writable grant when no cwd is supplied.
///
/// Do not re-wire it — route new callers through `job_engine`. Re-wiring this
/// function is equivalent to bypassing `job_engine::validate_cwd`, and it would
/// look like reusing an existing strong check.
///
/// `tests/dead_code_wiring_guard.rs` enforces the no-new-callers part.
pub async fn execute(request: ProcessRequest) -> Result<ProcessResult> {
    if request.contract_version != CONTRACT_VERSION {
        return Err(RuntimeError::Unsupported {
            capability: "process contract".to_string(),
            reason: format!("unsupported contractVersion {:?}", request.contract_version),
        });
    }
    if request.program.trim().is_empty() {
        return Err(RuntimeError::InvalidPath(
            "process program is required".to_string(),
        ));
    }
    if request.timeout_ms == 0 {
        return Err(RuntimeError::ProcessTimeout {
            detail: "process timeout must be greater than zero".to_string(),
        });
    }
    let cwd = request
        .cwd
        .as_ref()
        .ok_or_else(|| RuntimeError::InvalidPath("process cwd is required".to_string()))?;
    if !cwd.is_dir() {
        return Err(RuntimeError::InvalidPath(
            "process cwd must be an existing directory".to_string(),
        ));
    }
    if request.execution_mode == "windows-mxc" && !cwd_within_grants(cwd, &request.filesystem) {
        return Err(RuntimeError::Unsupported {
            capability: "cwd".to_string(),
            reason: "CWD_OUTSIDE_GRANT".to_string(),
        });
    }
    let capability = match request.execution_mode.as_str() {
        "windows-host" => probe_windows_host()?,
        "windows-mxc" => probe_mxc().await?,
        other => {
            return Err(RuntimeError::Unsupported {
                capability: "executionMode".to_string(),
                reason: format!("unsupported process execution mode {other:?}"),
            });
        }
    };
    if !capability.available {
        return Err(RuntimeError::Unsupported {
            capability: capability.backend_kind,
            reason: capability
                .reason
                .unwrap_or_else(|| "CAPABILITY_UNAVAILABLE".to_string()),
        });
    }
    if request
        .backend_kind
        .as_deref()
        .is_some_and(|kind| kind != capability.backend_kind)
    {
        return Err(RuntimeError::Unsupported {
            capability: "backendKind".to_string(),
            reason: "PROCESS_BACKEND_MISMATCH".to_string(),
        });
    }
    match request.execution_mode.as_str() {
        "windows-host" => execute_host(request).await,
        "windows-mxc" => execute_mxc(request).await,
        _ => unreachable!("execution mode was probed above"),
    }
}

/// Same status as execute: test-only, weaker than `job_engine::validate_cwd`.
/// See `execute` above before reusing this helper.
pub(crate) fn cwd_within_grants(cwd: &Path, filesystem: &FilesystemPolicy) -> bool {
    let Ok(cwd) = std::fs::canonicalize(cwd) else {
        return false;
    };
    filesystem
        .read_only_roots
        .iter()
        .chain(filesystem.read_write_roots.iter())
        .filter_map(|root| std::fs::canonicalize(root).ok())
        .any(|root| {
            let cwd = cwd.to_string_lossy().to_ascii_lowercase();
            let root = root.to_string_lossy().to_ascii_lowercase();
            cwd == root || cwd.starts_with(&(root + "\\"))
        })
}

/// Same status as execute: test-only, weaker than `job_engine::validate_cwd`.
/// See `execute` above before reusing this helper.
pub(crate) async fn execute_host(request: ProcessRequest) -> Result<ProcessResult> {
    #[cfg(not(windows))]
    {
        let _ = request;
        return Err(RuntimeError::Unsupported {
            capability: "windows-host".to_string(),
            reason: "UNSUPPORTED_PLATFORM".to_string(),
        });
    }

    #[cfg(windows)]
    {
        let mut command = tokio::process::Command::new(&request.program);
        command
            .args(&request.args)
            .current_dir(request.cwd.as_ref().expect("validated cwd"))
            .envs(&request.env)
            .kill_on_drop(true);
        command.stdout(Stdio::piped()).stderr(Stdio::piped());
        hide_console_window(&mut command);
        let mut child = command.spawn().map_err(RuntimeError::Io)?;
        let pid = child.id();
        let captured = match capture_capped(
            &mut child,
            request.timeout_ms,
            request.output_limit_bytes,
            "process",
        )
        .await
        {
            Ok(captured) => captured,
            Err(error) => {
                if let Some(pid) = pid
                    && matches!(error, RuntimeError::ProcessTimeout { .. })
                {
                    // Cleanup runs exactly when the child misbehaved, so the cleanup leg
                    // fails exactly when we most need the original error. Propagating it (`?`)
                    // replaced `ProcessTimeout` with `ProcessTreeCleanupFailed`, which flips the
                    // caller's retry/idempotency decision on a run whose child may still be alive.
                    // Keep the original error; log the cleanup failure instead of promoting it.
                    if let Err(cleanup_error) = terminate_process_tree(pid).await {
                        tracing::warn!(
                            pid,
                            error = %cleanup_error,
                            original = %error,
                            "process tree cleanup failed after timeout; keeping the original error"
                        );
                    }
                }
                return Err(error);
            }
        };
        Ok(ProcessResult {
            exit_code: captured.exit_code,
            timed_out: false,
            stdout: captured.stdout,
            stderr: captured.stderr,
            stdout_truncated: captured.stdout_truncated,
            stderr_truncated: captured.stderr_truncated,
        })
    }
}

pub(crate) async fn execute_mxc(request: ProcessRequest) -> Result<ProcessResult> {
    #[cfg(not(windows))]
    {
        let _ = request;
        return Err(RuntimeError::Unsupported {
            capability: "windows-mxc".to_string(),
            reason: "UNSUPPORTED_PLATFORM".to_string(),
        });
    }

    #[cfg(windows)]
    {
        // Production executes the policy in-process through mxc-sdk.
        // `wxc-exec.exe` is a debug/probe path only and must never be a
        // precondition here.
        let cwd = request.cwd.clone().expect("validated cwd");
        let config = build_mxc_policy_checked(&MxcPolicyRequest {
            program: request.program.clone(),
            args: request.args.clone(),
            cwd,
            env: request.env.clone(),
            timeout_ms: request.timeout_ms,
            read_only_roots: request.filesystem.read_only_roots.clone(),
            read_write_roots: request.filesystem.read_write_roots.clone(),
        })
        .map_err(|error| RuntimeError::Command(format!("{}: {error}", error.code())))?;
        let policy_json = serde_json::to_string(&config)
            .map_err(|error| RuntimeError::Command(format!("serialize MXC policy: {error}")))?;
        let policy_json = crate::mxc_sdk::policy_for_sdk(&policy_json)
            .map_err(|error| RuntimeError::Command(error.to_string()))?;
        let (process, streams) = crate::mxc_sdk::MxcJobProcess::spawn(&policy_json)
            .map_err(|error| RuntimeError::Command(error.to_string()))?;
        let captured = capture_mxc_sdk(
            process,
            streams,
            request.timeout_ms,
            request.output_limit_bytes,
        )
        .await?;
        Ok(ProcessResult {
            exit_code: captured.exit_code,
            timed_out: false,
            stdout: captured.stdout,
            stderr: captured.stderr,
            stdout_truncated: captured.stdout_truncated,
            stderr_truncated: captured.stderr_truncated,
        })
    }
}

#[cfg(windows)]
pub(crate) async fn capture_mxc_sdk(
    process: crate::mxc_sdk::MxcJobProcess,
    streams: crate::mxc_sdk::MxcJobStreams,
    timeout_ms: u64,
    output_limit_bytes: Option<u64>,
) -> Result<CappedCapture> {
    let cap = output_limit_bytes
        .unwrap_or(DEFAULT_OUTPUT_CAP_BYTES)
        .max(1024) as usize;
    let stdout_task = streams
        .stdout
        .map(|stream| tokio::task::spawn_blocking(move || read_capped_blocking(stream, cap)));
    let stderr_task = streams
        .stderr
        .map(|stream| tokio::task::spawn_blocking(move || read_capped_blocking(stream, cap)));
    let process = Arc::new(process);
    let outcome = tokio::task::spawn_blocking(move || process.wait_bounded(timeout_ms))
        .await
        .map_err(|error| RuntimeError::Command(format!("MXC SDK wait join: {error}")))?
        .map_err(|error| RuntimeError::Command(error.to_string()))?;
    if outcome.timed_out {
        return Err(RuntimeError::ProcessTimeout {
            detail: format!("MXC process exceeded {timeout_ms}ms"),
        });
    }
    let (stdout, stdout_truncated) = match stdout_task {
        Some(task) => task
            .await
            .map_err(|error| RuntimeError::Command(format!("MXC stdout join: {error}")))?,
        None => (Vec::new(), false),
    };
    let (stderr, stderr_truncated) = match stderr_task {
        Some(task) => task
            .await
            .map_err(|error| RuntimeError::Command(format!("MXC stderr join: {error}")))?,
        None => (Vec::new(), false),
    };
    Ok(CappedCapture {
        exit_code: outcome.exit_code,
        stdout: String::from_utf8_lossy(&stdout).into_owned(),
        stderr: String::from_utf8_lossy(&stderr).into_owned(),
        stdout_truncated,
        stderr_truncated,
    })
}
