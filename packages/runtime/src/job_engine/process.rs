use std::fs;
use std::io::Read;
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::atomic::Ordering;
use std::sync::Arc;
use std::time::Duration;

use super::{
    output, sys, JobEngineError, JobEntry, JobStatus, LaunchPlan, OutputStream,
    CANCEL_CONFIRM_TIMEOUT, CANCEL_POLL_INTERVAL, SPAWN_RETRY_DELAYS_MS,
    TRANSIENT_SPAWN_ERROR_CODES,
};

pub(super) fn spawn_pump<R: Read + Send + 'static>(
    reader: R,
    path: PathBuf,
    entry: Arc<JobEntry>,
    stream: OutputStream,
) {
    let _ = std::thread::Builder::new()
        .name(format!("job-pump-{}", stream.as_str()))
        .spawn(move || {
            let counters = match stream {
                OutputStream::Stdout => &entry.stdout,
                OutputStream::Stderr => &entry.stderr,
            };
            output::pump_stream(reader, &path, counters);
        });
}

#[cfg(windows)]
pub(super) fn spawn_watcher(entry: Arc<JobEntry>, timeout_ms: u64) {
    let handle = entry
        .child
        .lock()
        .expect("job child poisoned")
        .as_ref()
        .map(|child| {
            use std::os::windows::io::AsRawHandle;
            child.as_raw_handle() as isize
        });
    let Some(process) = handle else {
        return;
    };
    let deadline = if timeout_ms == 0 {
        None
    } else {
        Some(timeout_ms)
    };
    let _ = std::thread::Builder::new()
        .name(format!("job-watch-{}", entry.job_id))
        .spawn(move || {
            let wait = sys::wait_for_exit(process, deadline);
            match wait {
                sys::WAIT_TIMEOUT => {
                    if let Err(error) = entry.job_object.terminate(1) {
                        tracing::warn!(
                            job_id = %entry.job_id,
                            error = %error,
                            "PLAN-0393: timeout terminate failed"
                        );
                    }
                    let code = reap_child(&entry);
                    entry.finish(JobStatus::TimedOut, code);
                }
                sys::WAIT_OBJECT_0 => {
                    let code = reap_child(&entry);
                    let status = if entry.cancel_requested.load(Ordering::SeqCst) {
                        JobStatus::Cancelled
                    } else if code == Some(0) {
                        JobStatus::Succeeded
                    } else {
                        JobStatus::Failed
                    };
                    entry.finish(status, code);
                }
                other => {
                    tracing::warn!(
                        job_id = %entry.job_id,
                        wait_result = other,
                        "PLAN-0393: unexpected process wait result"
                    );
                    entry.finish(JobStatus::Failed, None);
                }
            }
        });
}

#[cfg(windows)]
pub(super) fn spawn_sdk_watcher(entry: Arc<JobEntry>, timeout_ms: u64) {
    let _ = std::thread::Builder::new()
        .name(format!("job-sdk-watch-{}", entry.job_id))
        .spawn(move || {
            let deadline = (timeout_ms > 0)
                .then(|| std::time::Instant::now() + std::time::Duration::from_millis(timeout_ms));
            loop {
                if entry.cancel_requested.load(Ordering::SeqCst) {
                    if terminate_sdk(&entry, false) {
                        entry.finish(JobStatus::Cancelled, None);
                    } else {
                        entry.finish(JobStatus::Failed, None);
                    }
                    return;
                }
                if deadline.is_some_and(|deadline| std::time::Instant::now() >= deadline) {
                    if terminate_sdk(&entry, true) {
                        entry.finish(JobStatus::TimedOut, None);
                    } else {
                        entry.finish(JobStatus::Failed, None);
                    }
                    return;
                }
                let exited = {
                    let mut sdk = entry.sdk.lock().expect("job sdk poisoned");
                    let Some(process) = sdk.as_mut().map(|sdk| &sdk.process) else {
                        return;
                    };
                    match process.try_wait() {
                        Ok(code) => code,
                        Err(error) => {
                            tracing::warn!(
                                job_id = %entry.job_id,
                                error = %error,
                                "MXC SDK try_wait failed"
                            );
                            None
                        }
                    }
                };
                if let Some(code) = exited {
                    let status = if entry.cancel_requested.load(Ordering::SeqCst) {
                        JobStatus::Cancelled
                    } else if code == 0 {
                        JobStatus::Succeeded
                    } else {
                        JobStatus::Failed
                    };
                    let wait_result = {
                        let mut sdk = entry.sdk.lock().expect("job sdk poisoned");
                        sdk.as_mut().map(|sdk| sdk.process.wait())
                    };
                    if let Some(Err(error)) = wait_result {
                        tracing::warn!(
                            job_id = %entry.job_id,
                            code = error.code,
                            message = %error.message,
                            "MXC SDK wait failed"
                        );
                    }
                    entry.finish(status, Some(code));
                    return;
                }
                std::thread::sleep(Duration::from_millis(25));
            }
        });
}

/// Waits (bounded by the cancel timeout) until the job object reports no
/// process; records a `taskkill` fallback when the default path fails.
pub(super) struct TerminateReport {
    pub(super) confirmed: bool,
    pub(super) reclaimed: u32,
    pub(super) taskkill_fallback: bool,
}

pub(super) fn terminate_and_confirm(entry: &Arc<JobEntry>) -> TerminateReport {
    #[cfg(windows)]
    if entry.sdk.lock().expect("job sdk poisoned").is_some() {
        let confirmed = terminate_sdk(entry, false);
        return TerminateReport {
            confirmed,
            reclaimed: 0,
            taskkill_fallback: false,
        };
    }
    let before = entry.job_object.pids().unwrap_or_default();
    let default_ok = entry.job_object.terminate(1).is_ok();
    let mut fallback = !default_ok;
    if fallback {
        taskkill_tree(entry);
    }
    let mut confirmed = wait_until_empty(entry, CANCEL_CONFIRM_TIMEOUT);
    if !confirmed {
        // The default path did not clear the tree: record the fallback and try
        // once more before reporting `unconfirmed`.
        if !fallback {
            fallback = true;
            taskkill_tree(entry);
        }
        confirmed = wait_until_empty(entry, CANCEL_CONFIRM_TIMEOUT);
    }
    if fallback {
        tracing::warn!(
            job_id = %entry.job_id,
            confirmed,
            "PLAN-0393: cancel used the recorded taskkill fallback"
        );
    }
    TerminateReport {
        confirmed,
        reclaimed: before.len() as u32,
        taskkill_fallback: fallback,
    }
}

/// Stops the live SDK process and confirms it is gone before reporting the
/// termination as successful.
#[cfg(windows)]
pub(super) fn terminate_sdk(entry: &Arc<JobEntry>, timed_out: bool) -> bool {
    let sdk = entry.sdk.lock().expect("job sdk poisoned");
    let Some(process) = sdk.as_ref().map(|sdk| &sdk.process) else {
        return true;
    };
    let kill_result = if timed_out {
        process.kill_for_timeout()
    } else {
        process.kill()
    };
    if let Err(error) = kill_result {
        tracing::warn!(
            job_id = %entry.job_id,
            code = error.code,
            message = %error.message,
            "MXC SDK kill failed"
        );
        return false;
    }
    let started = std::time::Instant::now();
    loop {
        match process.try_wait() {
            Ok(None) => {}
            Ok(Some(_)) => return true,
            Err(error) => {
                tracing::warn!(
                    job_id = %entry.job_id,
                    code = error.code,
                    message = %error.message,
                    "MXC SDK termination probe failed"
                );
            }
        }
        if started.elapsed() >= CANCEL_CONFIRM_TIMEOUT {
            return false;
        }
        std::thread::sleep(CANCEL_POLL_INTERVAL);
    }
}

fn wait_until_empty(entry: &Arc<JobEntry>, timeout: Duration) -> bool {
    let started = std::time::Instant::now();
    loop {
        match entry.job_object.pids() {
            Ok(pids) if pids.is_empty() => return true,
            Ok(_) => {}
            Err(error) => {
                tracing::warn!(
                    job_id = %entry.job_id,
                    error = %error,
                    "PLAN-0393: job object pid query failed while confirming cancel"
                );
            }
        }
        if started.elapsed() >= timeout {
            if let Ok(active) = entry.job_object.active_processes() {
                tracing::warn!(
                    job_id = %entry.job_id,
                    active,
                    "PLAN-0393: job tree still active after the cancel window"
                );
            }
            return false;
        }
        std::thread::sleep(CANCEL_POLL_INTERVAL);
    }
}

fn taskkill_tree(entry: &Arc<JobEntry>) {
    let pid = entry
        .child
        .lock()
        .expect("job child poisoned")
        .as_ref()
        .map(|child| child.id());
    let Some(pid) = pid else {
        return;
    };
    let mut command = Command::new("taskkill");
    command
        .args(["/T", "/F", "/PID", &pid.to_string()])
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null());
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        // task-890: the cleanup path must not flash a console window either.
        // Only CREATE_NO_WINDOW — JOB_CREATION_FLAGS also suspends the child,
        // which would stop taskkill from ever running.
        command.creation_flags(sys::CREATE_NO_WINDOW_FLAG);
    }
    let result = command.status();
    match result {
        Ok(status) if status.success() => {}
        Ok(status) => tracing::warn!(
            job_id = %entry.job_id,
            code = status.code().unwrap_or(-1),
            "PLAN-0393: taskkill fallback did not report success"
        ),
        Err(error) => tracing::warn!(
            job_id = %entry.job_id,
            error = %error,
            "PLAN-0393: taskkill fallback could not be spawned"
        ),
    }
}

pub(super) fn reap_child(entry: &Arc<JobEntry>) -> Option<i32> {
    #[cfg(windows)]
    if entry.sdk.lock().expect("job sdk poisoned").is_some() {
        let exit_code = {
            let mut sdk = entry.sdk.lock().expect("job sdk poisoned");
            sdk.as_mut()
                .and_then(|sdk| sdk.process.try_wait().ok().flatten())
        };
        if exit_code.is_none() {
            let exit_code = {
                let mut sdk = entry.sdk.lock().expect("job sdk poisoned");
                sdk.as_mut()
                    .and_then(|sdk| sdk.process.wait().ok().and_then(|result| result.exit_code))
            };
            return exit_code;
        }
        return exit_code;
    }
    let mut guard = entry.child.lock().expect("job child poisoned");
    let Some(child) = guard.as_mut() else {
        return entry.state.lock().expect("job state poisoned").exit_code;
    };
    match child.wait() {
        Ok(status) => status.code(),
        Err(error) => {
            tracing::warn!(
                job_id = %entry.job_id,
                error = %error,
                "PLAN-0393: child reap failed"
            );
            None
        }
    }
}

#[cfg_attr(not(windows), allow(dead_code))]
pub(super) fn build_command(plan: &LaunchPlan) -> Command {
    if plan.shell {
        let mut command = Command::new("cmd");
        command.arg("/C").arg(&plan.program).args(&plan.args);
        command
    } else {
        let mut command = Command::new(&plan.program);
        command.args(&plan.args);
        command
    }
}

#[cfg_attr(not(windows), allow(dead_code))]
pub(super) fn is_transient_spawn_error(error: &std::io::Error) -> bool {
    error
        .raw_os_error()
        .map(|code| TRANSIENT_SPAWN_ERROR_CODES.contains(&code))
        .unwrap_or(false)
}

#[cfg_attr(not(windows), allow(dead_code))]
pub(super) fn process_creation_message(error: &std::io::Error, attempts: usize) -> String {
    let detail = match error.raw_os_error() {
        Some(code) => {
            let hint = match code {
                8 => " ERROR_NOT_ENOUGH_MEMORY",
                14 => " ERROR_OUTOFMEMORY",
                1450 => " ERROR_NO_SYSTEM_RESOURCES",
                232 => " (0x800700E8 reported by CreateProcess)",
                _ => "",
            };
            let hresult = 0x8007_0000u32 | (code as u32);
            format!(" (os error {code}, 0x{hresult:08X}{hint})")
        }
        None => String::new(),
    };
    format!(
        "process creation failed after {attempts} attempt(s){detail}: {error}; \
         when the host is under memory pressure retry after other jobs finish"
    )
}

/// Spawns a job child, retrying only transient resource-exhaustion failures.
///
/// `ERROR_NOT_ENOUGH_MEMORY` and friends can hit when several MXC jobs start at
/// the same moment; the scheduler is still making progress, so a short bounded
/// backoff is enough. Everything else (bad path, access denied) fails at once.
#[cfg_attr(not(windows), allow(dead_code))]
pub(super) fn spawn_with_bounded_retry(command: &mut Command) -> Result<Child, JobEngineError> {
    spawn_with_retry(|| command.spawn())
}

#[cfg_attr(not(windows), allow(dead_code))]
pub(super) fn spawn_with_retry<F>(mut spawn: F) -> Result<Child, JobEngineError>
where
    F: FnMut() -> std::io::Result<Child>,
{
    let mut retries = 0usize;
    loop {
        match spawn() {
            Ok(child) => return Ok(child),
            Err(error) => {
                if retries < SPAWN_RETRY_DELAYS_MS.len() && is_transient_spawn_error(&error) {
                    let delay_ms = SPAWN_RETRY_DELAYS_MS[retries];
                    retries += 1;
                    tracing::warn!(
                        os_error = error.raw_os_error().unwrap_or_default(),
                        attempt = retries,
                        delay_ms,
                        "job engine: transient process creation failure; retrying"
                    );
                    std::thread::sleep(Duration::from_millis(delay_ms));
                    continue;
                }
                return Err(JobEngineError::Unavailable(process_creation_message(
                    &error,
                    retries + 1,
                )));
            }
        }
    }
}

#[cfg_attr(not(windows), allow(dead_code))]
/// The `cwd` must resolve inside the authorized grants; anything else fails
/// closed (spec invariant #2).
pub(super) fn validate_cwd(plan: &LaunchPlan) -> Result<PathBuf, JobEngineError> {
    let candidate = match plan.cwd.clone() {
        Some(path) if !path.as_os_str().is_empty() => path,
        _ => plan
            .grants
            .read_write_roots
            .first()
            .cloned()
            .ok_or_else(|| {
                JobEngineError::InvalidPath(
                    "launch plan has no cwd and no writable grant".to_string(),
                )
            })?,
    };
    let canonical = fs::canonicalize(&candidate)
        .map_err(|error| JobEngineError::InvalidPath(format!("cwd is not accessible: {error}")))?;
    let mut roots: Vec<PathBuf> = Vec::new();
    roots.extend(plan.grants.read_write_roots.iter().cloned());
    roots.extend(plan.grants.read_only_roots.iter().cloned());
    let normalized = normalize_path(&canonical);
    let allowed = roots.iter().any(|root| {
        fs::canonicalize(root)
            .map(|canonical_root| path_is_within(&normalized, &normalize_path(&canonical_root)))
            .unwrap_or(false)
    });
    if allowed {
        Ok(canonical)
    } else {
        Err(JobEngineError::InvalidPath(format!(
            "cwd {} is outside the authorized grants",
            canonical.display()
        )))
    }
}

#[cfg_attr(not(windows), allow(dead_code))]
fn normalize_path(path: &Path) -> String {
    path.to_string_lossy()
        .replace('/', "\\")
        .trim_end_matches('\\')
        .to_lowercase()
}

#[cfg_attr(not(windows), allow(dead_code))]
pub(super) fn path_is_within(candidate: &str, root: &str) -> bool {
    if candidate == root {
        return true;
    }
    candidate
        .strip_prefix(root)
        .map(|rest| rest.starts_with('\\'))
        .unwrap_or(false)
}

pub(super) fn sanitize_job_id(job_id: &str) -> String {
    let mut sanitized: String = job_id
        .chars()
        .map(|value| {
            if value.is_ascii_alphanumeric() || value == '-' || value == '_' {
                value
            } else {
                '_'
            }
        })
        .take(96)
        .collect();
    if sanitized.is_empty() {
        sanitized.push_str("job");
    }
    sanitized
}

