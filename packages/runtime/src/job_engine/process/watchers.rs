use super::*;

#[cfg(windows)]
pub(crate) fn spawn_watcher(entry: Arc<JobEntry>, timeout_ms: u64) {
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
                            "timeout terminate failed"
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
                        "unexpected process wait result"
                    );
                    entry.finish(JobStatus::Failed, None);
                }
            }
        });
}

#[cfg(windows)]
pub(crate) fn spawn_sdk_watcher(entry: Arc<JobEntry>, timeout_ms: u64) {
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

pub(crate) fn wait_until_empty(entry: &Arc<JobEntry>, timeout: Duration) -> bool {
    let started = std::time::Instant::now();
    loop {
        match entry.job_object.pids() {
            Ok(pids) if pids.is_empty() => return true,
            Ok(_) => {}
            Err(error) => {
                tracing::warn!(
                    job_id = %entry.job_id,
                    error = %error,
                    "job object pid query failed while confirming cancel"
                );
            }
        }
        if started.elapsed() >= timeout {
            if let Ok(active) = entry.job_object.active_processes() {
                tracing::warn!(
                    job_id = %entry.job_id,
                    active,
                    "job tree still active after the cancel window"
                );
            }
            return false;
        }
        std::thread::sleep(CANCEL_POLL_INTERVAL);
    }
}

pub(crate) fn taskkill_tree(entry: &Arc<JobEntry>) {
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
        // The cleanup path must not flash a console window either.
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
            "taskkill fallback did not report success"
        ),
        Err(error) => tracing::warn!(
            job_id = %entry.job_id,
            error = %error,
            "taskkill fallback could not be spawned"
        ),
    }
}
