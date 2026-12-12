//! Synchronous shell execution.

use super::*;
use crate::sync_output::{ExecResult, retain_sync_output};

pub(super) async fn exec_shell_command(
    command: &str,
    args: Vec<String>,
    timeout: Option<u64>,
    truncate_limit: Option<u64>,
    workspace_id: &str,
) -> Result<ExecResult, RuntimeError> {
    let timeout_dur = Duration::from_secs(timeout.unwrap_or(30));
    let limit = truncate_limit.unwrap_or(4096) as usize;
    let mut cmd = Command::new("sh");
    cmd.arg("-c").arg(command);
    cmd.arg("xihe-shell");
    for a in &args {
        cmd.arg(a);
    }
    cmd.stdout(std::process::Stdio::piped());
    cmd.stderr(std::process::Stdio::piped());
    // Put the command in its own process group so the whole group can be signalled.
    // Otherwise it inherits the oneshot session's PGID, `kill -- -pid` misses it
    // (and can hit container services), and children are orphaned.
    #[cfg(unix)]
    cmd.process_group(0);
    let mut child = cmd
        .spawn()
        .map_err(|e| RuntimeError::Command(format!("spawn failed: {e}")))?;
    // Register the process group for abort signalling; if an abort already arrived,
    // terminate the group now instead of running a command nobody waits for.
    let pgid = child.id().map(|id| id as i32);
    register_oneshot_pgid(pgid);
    if abort_requested() {
        if let Some(pgid) = pgid {
            terminate_process_group(pgid).await;
        }
        register_oneshot_pgid(None);
        return Err(cancelled_error());
    }
    let stdout_pipe = child.stdout.take();
    let stderr_pipe = child.stderr.take();
    let stdout_handle = tokio::spawn(async move {
        if let Some(mut pipe) = stdout_pipe {
            let mut buf = Vec::new();
            let mut tmp = [0u8; 8192];
            use tokio::io::AsyncReadExt;
            loop {
                match pipe.read(&mut tmp).await {
                    Ok(0) => break,
                    Ok(n) => {
                        // Capture budget = JOB_CAP (1 MiB per stream). Output past the
                        // threshold still goes to the retained bundle, while the in-memory
                        // carrier stays capped at JOB_CAP; the rest is drained, not buffered.
                        // Read by remaining capacity so one extend cannot overshoot the cap
                        // by a whole read block.
                        if buf.len() < JOB_CAP {
                            let take = n.min(JOB_CAP - buf.len());
                            buf.extend_from_slice(&tmp[..take]);
                        }
                    }
                    Err(_) => break,
                }
            }
            buf
        } else {
            Vec::new()
        }
    });
    let stderr_handle = tokio::spawn(async move {
        if let Some(mut pipe) = stderr_pipe {
            let mut buf = Vec::new();
            let mut tmp = [0u8; 8192];
            use tokio::io::AsyncReadExt;
            loop {
                match pipe.read(&mut tmp).await {
                    Ok(0) => break,
                    Ok(n) => {
                        // Same capture budget and remaining-capacity rule as stdout above.
                        if buf.len() < JOB_CAP {
                            let take = n.min(JOB_CAP - buf.len());
                            buf.extend_from_slice(&tmp[..take]);
                        }
                    }
                    Err(_) => break,
                }
            }
            buf
        } else {
            Vec::new()
        }
    });
    let wait_fut = child.wait();
    let status = match tokio::time::timeout(timeout_dur, wait_fut).await {
        Ok(Ok(s)) => s,
        Ok(Err(e)) => return Err(RuntimeError::Command(format!("wait failed: {e}"))),
        Err(_) => {
            let pid = child.id();
            if let Some(pid) = pid {
                // Phase 1: SIGTERM (graceful)
                let _ = Command::new("sh")
                    .arg("-c")
                    .arg(format!("/bin/kill -TERM -- -{pid} 2>/dev/null"))
                    .status()
                    .await;
                // Phase 2: Wait 1s for graceful termination
                let graceful = tokio::time::timeout(Duration::from_secs(1), child.wait()).await;
                if graceful.is_err() {
                    // Phase 3: SIGKILL (force)
                    let _ = Command::new("sh")
                        .arg("-c")
                        .arg(format!(
                            "/bin/kill -9 -- -{pid} 2>/dev/null; kill -9 {pid} 2>/dev/null"
                        ))
                        .status()
                        .await;
                    let _ = tokio::time::timeout(Duration::from_secs(2), child.wait()).await;
                }
            }
            register_oneshot_pgid(None);
            // 中止信号先于守卫到界时，语义是"被取消"而非"超时"。
            if abort_requested() {
                return Err(cancelled_error());
            }
            // The guard value comes from the authorization (derived and sent by the
            // host); the sandbox reports only what it can know: layer name, mechanism,
            // and guard seconds.
            return Err(RuntimeError::guard_timeout(timeout_dur.as_secs()));
        }
    };
    register_oneshot_pgid(None);
    // 进程已结束时中止信号不再有意义（未被杀死就不是取消）。
    if abort_requested() && !status.success() {
        return Err(cancelled_error());
    }
    let stdout_bytes = stdout_handle
        .await
        .map_err(|e| RuntimeError::Command(e.to_string()))?;
    let stderr_bytes = stderr_handle
        .await
        .map_err(|e| RuntimeError::Command(e.to_string()))?;
    // Wire preview (stderr uses the same threshold); output past the limit is
    // written in full to the retained bundle and returned as artifact_id.
    let (stdout_final, stderr_final, artifact_id, stdout_truncated, stderr_truncated) =
        retain_sync_output(
            Path::new(JOB_DIR),
            workspace_id,
            &stdout_bytes,
            &stderr_bytes,
            limit,
        );
    Ok(ExecResult {
        stdout: stdout_final,
        stderr: stderr_final,
        exit_code: status.code().unwrap_or(-1),
        success: status.success(),
        artifact_id,
        stdout_truncated,
        stderr_truncated,
    })
}
