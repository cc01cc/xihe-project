use serde::{Deserialize, Serialize};
use std::ffi::OsString;
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::sync::Mutex as StdMutex;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Duration;
use tokio::io::{AsyncBufReadExt, BufReader};
use tokio::process::Command;
use tracing::info;
use xihe_runtime::error::RuntimeError;
use xihe_runtime::fs;
const WORKSPACE: &str = "/workspace";
const JOB_DIR: &str = "/tmp/xihe-jobs";
const JOB_CAP: usize = 1024 * 1024;
const JOB_TTL_SECS: u64 = 15 * 60;
// Coding/Isolated gateways reach this service through a Docker-assigned loopback
// host port. Binding all container interfaces is required because Windows native
// hosts cannot route directly to Docker Desktop's Linux bridge IP.
/// PLAN-0317 T2.2（决策 #13）：oneshot 执行期间的中止信号。
/// 宿主在超时/取消时向 stdin 写中止帧（EOF 兜底）；容器侧监听后对当前进程组
/// 执行两阶段终止。oneshot 进程一次只执行一个操作，故用进程级静态状态。
static ONESHOT_ABORTED: AtomicBool = AtomicBool::new(false);
static ONESHOT_PGID: StdMutex<Option<i32>> = StdMutex::new(None);
fn abort_requested() -> bool {
    ONESHOT_ABORTED.load(Ordering::SeqCst)
}
/// 标记中止并对已登记的进程组执行两阶段终止（SIGTERM → 1s → SIGKILL）。
fn mark_oneshot_aborted(reason: &str) {
    if ONESHOT_ABORTED.swap(true, Ordering::SeqCst) {
        return;
    }
    info!(target: "timeout", reason, "oneshot abort received");
    let pgid = *ONESHOT_PGID.lock().expect("oneshot pgid poisoned");
    if let Some(pgid) = pgid {
        tokio::spawn(terminate_process_group(pgid));
    }
}
async fn terminate_process_group(pgid: i32) {
    let _ = Command::new("sh")
        .arg("-c")
        .arg(format!("/bin/kill -TERM -- -{pgid} 2>/dev/null"))
        .status()
        .await;
    tokio::time::sleep(Duration::from_secs(1)).await;
    let _ = Command::new("sh")
        .arg("-c")
        .arg(format!(
            "/bin/kill -9 -- -{pgid} 2>/dev/null; kill -9 {pgid} 2>/dev/null"
        ))
        .status()
        .await;
}
fn register_oneshot_pgid(pgid: Option<i32>) {
    *ONESHOT_PGID.lock().expect("oneshot pgid poisoned") = pgid;
}
fn cancelled_error() -> RuntimeError {
    RuntimeError::Cancelled {
        detail: "container runtime aborted by host request".to_string(),
        confirmed: true,
    }
}
#[tokio::main]
async fn main() {
    let args: Vec<String> = std::env::args().collect();
    if args.iter().any(|a| a == "--oneshot") {
        if let Err(e) = oneshot_main().await {
            let resp = serde_json::json!({
                "ok": false,
                "error": {"code": "ONESHOT_ERROR", "message": e.to_string()},
                "error_code": "ONESHOT_ERROR"
            });
            println!("{}", serde_json::to_string(&resp).unwrap());
            std::process::exit(1);
        }
        return;
    }
    eprintln!("xihe-container-runtime daemon mode retired (PLAN-0347 T1.5); use --oneshot");
    std::process::exit(2);
}
// ── Oneshot dispatcher ───────────────────────────────────────────────────
#[derive(serde::Deserialize)]
#[allow(dead_code)]
struct OperationRequest {
    operation: String,
    payload: serde_json::Value,
    request_id: Option<String>,
}
#[derive(serde::Serialize)]
struct OperationResponse {
    ok: bool,
    result: serde_json::Value,
    #[serde(skip_serializing_if = "Option::is_none")]
    error: Option<OperationError>,
    #[serde(skip_serializing_if = "Option::is_none")]
    error_code: Option<String>,
    #[serde(rename = "requestId", skip_serializing_if = "Option::is_none")]
    request_id: Option<String>,
}
#[derive(serde::Serialize)]
struct OperationError {
    code: String,
    message: String,
}
async fn oneshot_main() -> anyhow::Result<()> {
    let stdin = tokio::io::stdin();
    let mut reader = BufReader::new(stdin);
    let mut line = String::new();
    let n = reader.read_line(&mut line).await?;
    if n == 0 {
        anyhow::bail!("empty stdin for oneshot");
    }
    let req: OperationRequest = serde_json::from_str(line.trim())?;
    let request_id = req.request_id.clone();
    // PLAN-0317 T2.2：宿主在执行期间保持 stdin 打开；并发监听中止帧/EOF，
    // 命中即对当前操作登记过的进程组执行两阶段终止。
    tokio::spawn(async move {
        let mut extra = String::new();
        loop {
            extra.clear();
            match reader.read_line(&mut extra).await {
                Ok(0) => {
                    mark_oneshot_aborted("stdin closed");
                    break;
                }
                Ok(_) => {
                    if extra.contains("\"abort\"") {
                        mark_oneshot_aborted("abort frame");
                        break;
                    }
                }
                Err(_) => {
                    mark_oneshot_aborted("stdin read error");
                    break;
                }
            }
        }
    });
    // 中止在操作开始前到达：不执行操作，直接回 CANCELLED（confirmed=true）。
    let result = if abort_requested() {
        Err(cancelled_error())
    } else {
        dispatch_operation(&req).await
    };
    let resp = match result {
        Ok(val) => OperationResponse {
            ok: true,
            result: val,
            error: None,
            error_code: None,
            request_id,
        },
        Err(e) => {
            let (code, msg) = map_runtime_error(&e);
            OperationResponse {
                ok: false,
                result: serde_json::Value::Null,
                error: Some(OperationError {
                    code: code.clone(),
                    message: msg.clone(),
                }),
                error_code: Some(code),
                request_id,
            }
        }
    };
    let out = serde_json::to_string(&resp)?;
    println!("{out}");
    Ok(())
}
fn map_runtime_error(e: &RuntimeError) -> (String, String) {
    match e {
        RuntimeError::PathTraversal { path } => ("PATH_TRAVERSAL".to_string(), path.clone()),
        RuntimeError::SymlinkEscape { path, resolved } => (
            "SYMLINK_ESCAPE".to_string(),
            format!("{path} -> {resolved}"),
        ),
        RuntimeError::InvalidPath(msg) => ("INVALID_PATH".to_string(), msg.clone()),
        RuntimeError::FileNotFound(msg) => ("FILE_NOT_FOUND".to_string(), msg.clone()),
        RuntimeError::FileConflict { .. } => ("FILE_CONFLICT".to_string(), e.to_string()),
        RuntimeError::WorkspaceNotFound(msg) => ("WORKSPACE_NOT_FOUND".to_string(), msg.clone()),
        // PLAN-0308 T3.4（决策 #31）：守卫到界必须是独立错误码，host 侧据此补全署名并保持
        // Timeout 语义（此前落到 EXEC_FAILED，被 host 归成 Docker 错误、丢掉超时归因）。
        RuntimeError::Timeout { .. } => ("TIMEOUT".to_string(), e.to_string()),
        RuntimeError::Cancelled { .. } => ("CANCELLED".to_string(), e.to_string()),
        _ => ("EXEC_FAILED".to_string(), e.to_string()),
    }
}
// ── Helpers shared by the submodules above (task-1269 hoist) ──────────────
/// Largest file-worker response we buffer in one call (BL-372).
pub(crate) const JOB_DIR_SLOTS: usize = 100;
pub(crate) const JOB_PREVIEW_BYTES: usize = 256;
/// PLAN-0308 T3.4（决策 #31②）：按**字节**上限截断，且截断点必须落在字符边界上
/// （此前按字节下标直接切片，多字节内容会 panic）。返回 (文本, 是否发生截断)。
pub(crate) fn truncate_utf8_safe(text: &str, limit: usize) -> (String, bool) {
    if text.len() <= limit {
        return (text.to_string(), false);
    }
    let mut cut = limit;
    while cut > 0 && !text.is_char_boundary(cut) {
        cut -= 1;
    }
    (
        format!("{}\n[truncated to {cut} bytes]", &text[..cut]),
        true,
    )
}
pub(crate) fn is_safe_job_id(job_id: &str) -> bool {
    !job_id.is_empty()
        && !job_id.contains('/')
        && !job_id.contains('\\')
        && !job_id.contains("..")
        && !job_id.contains('\0')
        && job_id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
}
/// PLAN-0366 T1.3 实证：容器 PID1 不回收子进程，退出后的 `<defunct>` 会让
/// `kill -0` 继续成功 → 真实取消恒报 `failed`（终止未确认）。按 PGID 匹配
/// 非 Z 状态进程才算存活。
pub(crate) fn process_group_alive(pid: i32) -> bool {
    std::process::Command::new("sh")
        .arg("-c")
        .arg(format!(
            "ps -eo pgid=,stat= 2>/dev/null | awk -v pgid={pid} '$1==pgid && $2 !~ /^Z/ {{found=1}} END {{exit found?0:1}}'"
        ))
        .status()
        .map(|s| s.success())
        .unwrap_or(false)
}
pub(crate) fn is_utf8_boundary(bytes: &[u8], index: usize) -> bool {
    index >= bytes.len() || (bytes[index] & 0b1100_0000) != 0b1000_0000
}
/// 把 `[offset, offset+limit)` 收缩到完整 rune 范围：起点向前对齐，终点回退。
pub(crate) fn utf8_safe_chunk(
    bytes: &[u8],
    offset: Option<usize>,
    limit: Option<usize>,
) -> (usize, usize) {
    let mut start = offset.unwrap_or(0).min(bytes.len());
    while start < bytes.len() && !is_utf8_boundary(bytes, start) {
        start += 1;
    }
    let end_limit = limit.map_or(bytes.len(), |limit| start.saturating_add(limit));
    let mut end = end_limit.min(bytes.len());
    while end > start && !is_utf8_boundary(bytes, end) {
        end -= 1;
    }
    (start, end)
}
#[path = "container_runtime/exec.rs"]
mod exec;
#[path = "container_runtime/jobs.rs"]
mod jobs;
#[path = "container_runtime/oneshot.rs"]
mod oneshot;
use oneshot::dispatch_operation;
#[path = "container_runtime/patch.rs"]
mod patch;
#[path = "container_runtime/sync_output.rs"]
mod sync_output;
#[cfg(test)]
mod tests {
    use super::*;
    use crate::jobs::*;
    use crate::patch::*;

    #[test]
    fn file_conflict_maps_to_file_conflict_code() {
        let (code, _) = map_runtime_error(&RuntimeError::FileConflict {
            path: "guarded.txt".to_string(),
        });
        assert_eq!(code, "FILE_CONFLICT");
    }

    #[test]
    fn oneshot_response_echoes_request_id() {
        let ok = serde_json::to_value(OperationResponse {
            ok: true,
            result: serde_json::json!({"status": "ok"}),
            error: None,
            error_code: None,
            request_id: Some("oneshot-req-ok".to_string()),
        })
        .expect("success json");
        assert_eq!(ok["requestId"], "oneshot-req-ok");
        let failed = serde_json::to_value(OperationResponse {
            ok: false,
            result: serde_json::Value::Null,
            error: Some(OperationError {
                code: "INVALID_PATH".to_string(),
                message: "bad".to_string(),
            }),
            error_code: Some("INVALID_PATH".to_string()),
            request_id: Some("oneshot-req-err".to_string()),
        })
        .expect("error json");
        assert_eq!(failed["requestId"], "oneshot-req-err");
    }

    use crate::sync_output::*;
    #[cfg(unix)]
    use std::time::Instant;
    use tempfile::TempDir;
    include!("container_runtime/tests_core.rs");
    include!("container_runtime_parity_tests.rs");
    include!("container_runtime/tests_exec.rs");
    include!("container_runtime/tests_sync.rs");
    include!("container_runtime/tests_cleanup.rs");
}
