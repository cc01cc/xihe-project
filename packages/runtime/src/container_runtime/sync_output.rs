//! Synchronous command output: wire preview and retained bundles.
//!
//! task-1269: moved verbatim out of `container_runtime.rs` (pure split, no behaviour change).

use super::*;
use crate::jobs::{cleanup_expired_jobs_with, read_job_output_json_at};

#[derive(Serialize)]
pub(super) struct ExecResult {
    pub(super) stdout: String,
    pub(super) stderr: String,
    pub(super) exit_code: i32,
    pub(super) success: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub(super) artifact_id: Option<String>,
    /// PLAN-0381 T2.1：该 stream 的 wire 预览是否被截断（缺省 false 不序列化，
    /// 旧读者按缺省读）。`stdout_truncated||stderr_truncated` ≡ 超过预览阈值
    /// ≡ retained bundle 同一触发条件（m2-contract.md §1）。
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub(super) stdout_truncated: bool,
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub(super) stderr_truncated: bool,
}

/// PLAN-0381 T2.1（m2-contract.md §1）：wire 预览 + retained bundle 落盘。
///
/// 两 stream 均未超预览阈值 → 原文直出、无 bundle；任一超限 → 两 stream 的
/// 完整捕获字节写入既有 TTL 载体（`JOB_DIR/<uuid>`，无 `command` 文件的
/// 判别物），超限 stream 按 `truncate_limit` 字节 UTF-8 安全截断进 wire，
/// 并回传 `*_truncated` 标志。bundle 写失败（预算满/IO）→ `artifact_id=None`
/// 但标志仍为 true——调用方必须能看到「被截断且无引用」的显式状态。
pub(super) fn retain_sync_output(
    job_root: &Path,
    workspace_id: &str,
    stdout: &[u8],
    stderr: &[u8],
    limit: usize,
) -> (String, String, Option<String>, bool, bool) {
    let stdout_over = stdout.len() > limit;
    let stderr_over = stderr.len() > limit;
    let stdout_text = String::from_utf8_lossy(stdout).to_string();
    let stderr_text = String::from_utf8_lossy(stderr).to_string();
    let (stdout_final, _) = if stdout_over {
        truncate_utf8_safe(&stdout_text, limit)
    } else {
        (stdout_text, false)
    };
    let (stderr_final, _) = if stderr_over {
        truncate_utf8_safe(&stderr_text, limit)
    } else {
        (stderr_text, false)
    };
    let artifact_id = if stdout_over || stderr_over {
        write_sync_artifact(job_root, workspace_id, stdout, stderr)
    } else {
        None
    };
    (
        stdout_final,
        stderr_final,
        artifact_id,
        stdout_over,
        stderr_over,
    )
}

/// 既有 100 目录上限的具名化：后台 job 与同步 bundle **各自独立**计数到
/// 100（同一注册数值，两个计数器，m2-contract.md §4）。
/// PLAN-0381 T2.1：把同步命令的完整（有捕获上限）输出写进既有 job 载体。
///
/// 先跑一次 TTL 回收腾槽；无 `command` 文件的目录即 bundle（§1.3 判别物），
/// 与后台 job 预算互不挤占。任何写失败清理半成品并返回 None——不得把
/// 不完整 bundle 当作可读引用。
pub(super) fn write_sync_artifact(
    job_root: &Path,
    workspace_id: &str,
    stdout: &[u8],
    stderr: &[u8],
) -> Option<String> {
    std::fs::create_dir_all(job_root).ok()?;
    // best-effort：先回收过期目录给 bundle 让出槽位（读不到/杀不掉都不阻塞写）。
    let _ = cleanup_expired_jobs_with(job_root, JOB_TTL_SECS, process_group_alive);
    let bundles = std::fs::read_dir(job_root)
        .ok()?
        .filter_map(Result::ok)
        .filter(|entry| {
            let path = entry.path();
            path.is_dir() && !path.join("command").exists()
        })
        .count();
    if bundles >= JOB_DIR_SLOTS {
        return None;
    }
    let artifact_id = uuid::Uuid::new_v4().to_string();
    let dir = job_root.join(&artifact_id);
    if std::fs::create_dir_all(&dir).is_err() {
        return None;
    }
    let now = chrono::Utc::now().to_rfc3339();
    let writes = [
        std::fs::write(dir.join("stdout"), stdout),
        std::fs::write(dir.join("stderr"), stderr),
        std::fs::write(dir.join("meta"), "succeeded"),
        std::fs::write(dir.join("workspace_id"), workspace_id),
        std::fs::write(dir.join("started_at"), &now),
        std::fs::write(dir.join("updated_at"), &now),
    ];
    if writes.into_iter().any(|result| result.is_err()) {
        let _ = std::fs::remove_dir_all(&dir);
        return None;
    }
    Some(artifact_id)
}

/// PLAN-0381 T2.2（m2-contract.md §2）：带 workspace 归属校验的分页读。
///
/// 目录存在 → `workspace_id` 文件必须等于调用方 workspace（缺失/不等 =
/// fail-closed 拒绝）；目录不存在 → 交给 `read_job_output_json_at` 返回
/// 结构化 `available:false/job_missing`（过期、容器重建的显式不可用语义）。
pub(super) fn read_command_output_page(
    job_root: &Path,
    artifact_id: &str,
    stream: &str,
    offset: Option<usize>,
    limit: Option<usize>,
    workspace_id: &str,
) -> Result<serde_json::Value, RuntimeError> {
    if !is_safe_job_id(artifact_id) {
        return Err(RuntimeError::InvalidPath(format!(
            "invalid artifact id: {artifact_id}"
        )));
    }
    let dir = job_root.join(artifact_id);
    if dir.exists() {
        let owner = std::fs::read_to_string(dir.join("workspace_id"))
            .map(|raw| raw.trim().to_string())
            .unwrap_or_default();
        if owner.is_empty() || owner != workspace_id {
            return Err(RuntimeError::InvalidPath(format!(
                "artifact {artifact_id} is not readable from this workspace"
            )));
        }
    }
    read_job_output_json_at(job_root, artifact_id, stream, offset, limit)
}
