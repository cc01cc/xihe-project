//! Synchronous shell execution.
//!
//! task-1269: moved verbatim out of `container_runtime.rs` (pure split, no behaviour change).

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
    // PLAN-0317 T2.2 修正：显式让命令成为新进程组的组长——否则它继承 oneshot
    // 会话的 PGID，`kill -- -pid` 打空（还会误杀容器内服务），子进程变孤儿。
    #[cfg(unix)]
    cmd.process_group(0);
    let mut child = cmd
        .spawn()
        .map_err(|e| RuntimeError::Command(format!("spawn failed: {e}")))?;
    // PLAN-0317 T2.2: 登记进程组供中止信号使用；若中止已到达则立即终止。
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
                        // PLAN-0381 T2.1：捕获预算 = 既有 JOB_CAP（1 MiB/stream，
                        // Frozen #2）——超过阈值的完整输出要落 retained bundle，
                        // 但载体本身按 JOB_CAP 封顶；超出部分继续排空、不入内存。
                        // 按剩余容量截读（review P2-5：整块 extend 会超封顶一个读块）。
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
                        // PLAN-0381 T2.1：捕获预算 = 既有 JOB_CAP（1 MiB/stream，
                        // Frozen #2）——超过阈值的完整输出要落 retained bundle，
                        // 但载体本身按 JOB_CAP 封顶；超出部分继续排空、不入内存。
                        // 按剩余容量截读（review P2-5：整块 extend 会超封顶一个读块）。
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
            // PLAN-0308 T3.4（决策 #31①）：守卫值来自授权（host 派生后下发）；
            // 沙盒只报它能确知的：层名 + 机制 + 守卫秒数。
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
    // PLAN-0381 T2.1/T2.2：wire 预览（stderr 对齐同一阈值）+ 超限时完整输出
    // 落 retained bundle 并回传 artifact_id（B3 修复点，m2-contract.md §1）。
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
