//! Synchronous command output: wire preview and retained bundles.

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
    /// Whether this stream's wire preview was truncated. The flag is omitted when
    /// false, so an absent field reads as false. `stdout_truncated || stderr_truncated`
    /// is true exactly when a stream passed the preview threshold, which is also the
    /// condition that writes a retained bundle.
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub(super) stdout_truncated: bool,
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub(super) stderr_truncated: bool,
}

/// Wire preview plus retained-bundle write.
///
/// When neither stream exceeds the preview threshold the text is returned as is
/// with no bundle. If either stream exceeds it, both streams' full captured bytes
/// go to the existing TTL carrier (`JOB_DIR/<uuid>`, distinguished by having no
/// `command` file), the over-limit stream is truncated to `truncate_limit` bytes on
/// a UTF-8 boundary for the wire, and `*_truncated` is set. A failed bundle write
/// (budget full / IO) leaves `artifact_id=None` while the flags stay true, so the
/// caller still sees the explicit "truncated with no reference" state.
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

/// Named form of the existing 100-directory cap: background jobs and sync bundles
/// each count independently up to 100 (same registered value, two counters).
/// Writes a sync command's full (capture-capped) output into the existing job carrier.
///
/// Expired entries are reclaimed first to free a slot. A directory without a
/// `command` file is a bundle, so the two budgets never compete. Any failed write
/// removes the partial bundle and returns None: an incomplete bundle must never
/// become a readable reference.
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

/// Paged read with workspace-ownership validation.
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
