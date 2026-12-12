use super::*;

/// Waits (bounded by the cancel timeout) until the job object reports no
/// process; records a `taskkill` fallback when the default path fails.
pub(crate) struct TerminateReport {
    pub(crate) confirmed: bool,
    pub(crate) reclaimed: u32,
    pub(crate) taskkill_fallback: bool,
}

pub(crate) fn terminate_and_confirm(entry: &Arc<JobEntry>) -> TerminateReport {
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
            "cancel used the recorded taskkill fallback"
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
pub(crate) fn terminate_sdk(entry: &Arc<JobEntry>, timed_out: bool) -> bool {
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

pub(crate) fn reap_child(entry: &Arc<JobEntry>) -> Option<i32> {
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
                "child reap failed"
            );
            None
        }
    }
}
