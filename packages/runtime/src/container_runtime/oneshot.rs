//! Oneshot stdin protocol and operation dispatch.
//!
//! task-1269: moved verbatim out of `container_runtime.rs` (pure split, no behaviour change).

use super::*;
use crate::exec::exec_shell_command;
use crate::jobs::{
    cancel_job, cleanup_expired_jobs, enforce_job_timeouts, get_job, list_jobs,
    mark_jobs_paused_at, read_job_output_json_at, resolve_job_timeout, resume_jobs_paused_at,
    start_background_job,
};
use crate::patch::apply_patch;
use crate::sync_output::read_command_output_page;

pub(super) async fn dispatch_operation(
    req: &OperationRequest,
) -> Result<serde_json::Value, RuntimeError> {
    match req.operation.as_str() {
        "read_file" => {
            let path = req
                .payload
                .get("path")
                .and_then(|v| v.as_str())
                .ok_or_else(|| RuntimeError::InvalidPath("missing path".into()))?;
            let content = fs::read_file(path, WORKSPACE).await?;
            Ok(serde_json::json!({"content": content}))
        }
        // PLAN-292 T6: binary-safe read for image previews — fs::read_file_range
        // detects binary content and returns base64 with is_binary=true.
        "read_file_range" => {
            let path = req
                .payload
                .get("path")
                .and_then(|v| v.as_str())
                .ok_or_else(|| RuntimeError::InvalidPath("missing path".into()))?;
            let offset = req
                .payload
                .get("offset")
                .and_then(|v| v.as_u64())
                .map(|v| v as usize);
            let limit = req
                .payload
                .get("limit")
                .and_then(|v| v.as_u64())
                .map(|v| v as usize);
            let result = fs::read_file_range(path, offset, limit, WORKSPACE).await?;
            Ok(serde_json::json!({
                "content": result.content,
                "total_lines": result.total_lines,
                "is_binary": result.is_binary,
            }))
        }
        "write_file" => {
            let path = req
                .payload
                .get("path")
                .and_then(|v| v.as_str())
                .ok_or_else(|| RuntimeError::InvalidPath("missing path".into()))?;
            let content = req
                .payload
                .get("content")
                .and_then(|v| v.as_str())
                .unwrap_or("");
            let msg = fs::write_file_checked(
                path,
                content,
                WORKSPACE,
                req.payload
                    .get("expectedSha256")
                    .or_else(|| req.payload.get("expected_sha256"))
                    .and_then(|v| v.as_str()),
            )
            .await?;
            Ok(serde_json::json!({"message": msg}))
        }
        "list_directory" => {
            let path = req
                .payload
                .get("path")
                .and_then(|v| v.as_str())
                .ok_or_else(|| RuntimeError::InvalidPath("missing path".into()))?;
            let entries = tokio::task::spawn_blocking({
                let p = path.to_string();
                move || fs::list_directory(&p, WORKSPACE)
            })
            .await
            .map_err(|e| RuntimeError::InvalidPath(e.to_string()))??;
            Ok(serde_json::json!({"entries": entries}))
        }
        "glob" => {
            let pattern = req
                .payload
                .get("pattern")
                .and_then(|v| v.as_str())
                .ok_or_else(|| RuntimeError::InvalidPath("missing pattern".into()))?;
            let path = req
                .payload
                .get("path")
                .and_then(|v| v.as_str())
                .ok_or_else(|| RuntimeError::InvalidPath("missing path".into()))?;
            let matches = tokio::task::spawn_blocking({
                let pat = pattern.to_string();
                let p = path.to_string();
                move || fs::glob_files(&pat, &p, WORKSPACE)
            })
            .await
            .map_err(|e| RuntimeError::InvalidPath(e.to_string()))??;
            Ok(serde_json::json!({"matches": matches}))
        }
        "grep" => {
            let pattern = req
                .payload
                .get("pattern")
                .and_then(|v| v.as_str())
                .ok_or_else(|| RuntimeError::InvalidPath("missing pattern".into()))?;
            let path = req
                .payload
                .get("path")
                .and_then(|v| v.as_str())
                .ok_or_else(|| RuntimeError::InvalidPath("missing path".into()))?;
            let matches = tokio::task::spawn_blocking({
                let pat = pattern.to_string();
                let p = path.to_string();
                move || fs::grep_files(&pat, &p, WORKSPACE)
            })
            .await
            .map_err(|e| RuntimeError::InvalidPath(e.to_string()))??;
            Ok(serde_json::json!({"matches": matches}))
        }
        "get_file_info" => {
            let path = req
                .payload
                .get("path")
                .and_then(|v| v.as_str())
                .ok_or_else(|| RuntimeError::InvalidPath("missing path".into()))?;
            let info = tokio::task::spawn_blocking({
                let p = path.to_string();
                move || fs::get_file_info(&p, WORKSPACE)
            })
            .await
            .map_err(|e| RuntimeError::InvalidPath(e.to_string()))??;
            Ok(serde_json::to_value(info).unwrap())
        }
        "watch_directory" => {
            let path = req
                .payload
                .get("path")
                .and_then(|v| v.as_str())
                .ok_or_else(|| RuntimeError::InvalidPath("missing path".into()))?;
            let events = tokio::task::spawn_blocking({
                let p = path.to_string();
                move || fs::watch_directory(&p, WORKSPACE)
            })
            .await
            .map_err(|e| RuntimeError::InvalidPath(e.to_string()))??;
            Ok(serde_json::json!({"events": events}))
        }
        "edit_file" => {
            let file_path = req
                .payload
                .get("file_path")
                .and_then(|v| v.as_str())
                .ok_or_else(|| RuntimeError::InvalidPath("missing file_path".into()))?;
            let old_string = req
                .payload
                .get("old_string")
                .and_then(|v| v.as_str())
                .unwrap_or("");
            let new_string = req
                .payload
                .get("new_string")
                .and_then(|v| v.as_str())
                .unwrap_or("");
            let replace_all = req
                .payload
                .get("replace_all")
                .and_then(|v| v.as_bool())
                .unwrap_or(false);
            let res = fs::edit_file_checked(
                file_path,
                old_string,
                new_string,
                replace_all,
                WORKSPACE,
                req.payload
                    .get("expectedSha256")
                    .or_else(|| req.payload.get("expected_sha256"))
                    .and_then(|v| v.as_str()),
            )
            .await?;
            Ok(serde_json::to_value(res).unwrap())
        }
        "delete_file" => {
            let path = req
                .payload
                .get("path")
                .and_then(|v| v.as_str())
                .ok_or_else(|| RuntimeError::InvalidPath("missing path".into()))?;
            let msg = fs::delete_file(path, WORKSPACE).await?;
            Ok(serde_json::json!({"message": msg}))
        }
        "delete_directory" => {
            let path = req
                .payload
                .get("path")
                .and_then(|v| v.as_str())
                .ok_or_else(|| RuntimeError::InvalidPath("missing path".into()))?;
            let recursive = req
                .payload
                .get("recursive")
                .and_then(|v| v.as_bool())
                .unwrap_or(false);
            let msg = fs::delete_directory(path, recursive, WORKSPACE).await?;
            Ok(serde_json::json!({"message": msg}))
        }
        "move_file" => {
            let from = req
                .payload
                .get("from")
                .and_then(|v| v.as_str())
                .ok_or_else(|| RuntimeError::InvalidPath("missing from".into()))?;
            let to = req
                .payload
                .get("to")
                .and_then(|v| v.as_str())
                .ok_or_else(|| RuntimeError::InvalidPath("missing to".into()))?;
            let msg = fs::move_file(from, to, WORKSPACE).await?;
            Ok(serde_json::json!({"message": msg}))
        }
        "copy_file" => {
            let from = req
                .payload
                .get("from")
                .and_then(|v| v.as_str())
                .ok_or_else(|| RuntimeError::InvalidPath("missing from".into()))?;
            let to = req
                .payload
                .get("to")
                .and_then(|v| v.as_str())
                .ok_or_else(|| RuntimeError::InvalidPath("missing to".into()))?;
            let msg = fs::copy_file(from, to, WORKSPACE).await?;
            Ok(serde_json::json!({"message": msg}))
        }
        "mkdir" => {
            let path = req
                .payload
                .get("path")
                .and_then(|v| v.as_str())
                .ok_or_else(|| RuntimeError::InvalidPath("missing path".into()))?;
            let msg = fs::mkdir(path, WORKSPACE).await?;
            Ok(serde_json::json!({"message": msg}))
        }
        "extract_pdf_text" => {
            let path = req
                .payload
                .get("path")
                .and_then(|v| v.as_str())
                .ok_or_else(|| RuntimeError::InvalidPath("missing path".into()))?;
            let text = fs::extract_pdf_text(path, WORKSPACE).await?;
            Ok(serde_json::json!({"content": text}))
        }
        "execute_command" => {
            // PLAN-0381 T2.1：workspaceId 随请求落到 bundle 归属（读侧校验用）。
            let workspace_id = req
                .payload
                .get("workspaceId")
                .and_then(|v| v.as_str())
                .ok_or_else(|| RuntimeError::InvalidPath("missing workspaceId".into()))?
                .to_string();
            let command = req
                .payload
                .get("command")
                .and_then(|v| v.as_str())
                .ok_or_else(|| RuntimeError::InvalidPath("missing command".into()))?
                .to_string();
            let args: Vec<String> = req
                .payload
                .get("args")
                .and_then(|v| v.as_array())
                .map(|arr| {
                    arr.iter()
                        .filter_map(|x| x.as_str().map(|s| s.to_string()))
                        .collect()
                })
                .unwrap_or_default();
            let timeout = req.payload.get("timeout").and_then(|v| v.as_u64());
            let truncate_limit = req.payload.get("truncate_limit").and_then(|v| v.as_u64());
            let res =
                exec_shell_command(&command, args, timeout, truncate_limit, &workspace_id).await?;
            Ok(serde_json::to_value(res).unwrap())
        }
        "start_background_process" => {
            let workspace_id = req
                .payload
                .get("workspaceId")
                .and_then(|v| v.as_str())
                .unwrap_or("unknown")
                .to_string();
            let command = req
                .payload
                .get("command")
                .and_then(|v| v.as_str())
                .ok_or_else(|| RuntimeError::InvalidPath("missing command".into()))?
                .to_string();
            let args: Vec<String> = req
                .payload
                .get("args")
                .and_then(|v| v.as_array())
                .map(|arr| {
                    arr.iter()
                        .filter_map(|x| x.as_str().map(|s| s.to_string()))
                        .collect()
                })
                .unwrap_or_default();
            // PLAN-0317 T3.3（决策 #3）：timeout 落实为任务运行时限（None→60 分钟默认，0→不限）。
            let timeout_secs =
                resolve_job_timeout(req.payload.get("timeoutSecs").and_then(|v| v.as_u64()));
            let job_id = start_background_job(&workspace_id, &command, args, timeout_secs).await?;
            Ok(serde_json::json!({"jobId": job_id}))
        }
        "list_background_processes" => {
            let jobs = list_jobs()?;
            Ok(serde_json::json!({"jobs": jobs}))
        }
        "get_background_process" => {
            let job_id = req
                .payload
                .get("jobId")
                .and_then(|v| v.as_str())
                .ok_or_else(|| RuntimeError::InvalidPath("missing jobId".into()))?;
            let job = get_job(job_id)?;
            Ok(serde_json::to_value(job).unwrap())
        }
        "cancel_background_process" => {
            let job_id = req
                .payload
                .get("jobId")
                .and_then(|v| v.as_str())
                .ok_or_else(|| RuntimeError::InvalidPath("missing jobId".into()))?;
            let res = cancel_job(job_id)?;
            Ok(serde_json::json!({"status": res}))
        }
        "read_command_output" => {
            // PLAN-0381 T2.2（m2-contract.md §2）：stream 选择 + workspace 归属
            // 校验 + 结构化分页直出（offset/nextOffset/sizeBytes/truncated/…）。
            let artifact_id = req
                .payload
                .get("artifact_id")
                .and_then(|v| v.as_str())
                .ok_or_else(|| RuntimeError::InvalidPath("missing artifact_id".into()))?;
            let workspace_id = req
                .payload
                .get("workspaceId")
                .and_then(|v| v.as_str())
                .ok_or_else(|| RuntimeError::InvalidPath("missing workspaceId".into()))?;
            let stream = req
                .payload
                .get("stream")
                .and_then(|v| v.as_str())
                .unwrap_or("stdout");
            let offset = req
                .payload
                .get("offset")
                .and_then(|v| v.as_u64())
                .map(|v| v as usize);
            let limit = req
                .payload
                .get("limit")
                .and_then(|v| v.as_u64())
                .map(|v| v as usize);
            read_command_output_page(
                Path::new(JOB_DIR),
                artifact_id,
                stream,
                offset,
                limit,
                workspace_id,
            )
        }
        // PLAN-0344 T1.2：CP 续看端点的结构化分页读（字节游标 + UTF-8 边界）。
        "read_job_output" => {
            let job_id = req
                .payload
                .get("jobId")
                .and_then(|v| v.as_str())
                .ok_or_else(|| RuntimeError::InvalidPath("missing jobId".into()))?;
            let stream = req
                .payload
                .get("stream")
                .and_then(|v| v.as_str())
                .unwrap_or("stdout");
            let offset = req
                .payload
                .get("offset")
                .and_then(|v| v.as_u64())
                .map(|v| v as usize);
            let limit = req
                .payload
                .get("limit")
                .and_then(|v| v.as_u64())
                .map(|v| v as usize);
            read_job_output_json_at(Path::new(JOB_DIR), job_id, stream, offset, limit)
        }
        "cleanup_jobs" => {
            let cleaned = cleanup_expired_jobs()?;
            // PLAN-0317 T3.3：同一通道顺带落实运行时限（宿主每 5 分钟驱动一次）。
            let timed_out = enforce_job_timeouts()?;
            Ok(serde_json::json!({"cleaned": cleaned, "timedOut": timed_out}))
        }
        // PLAN-0344 T1.3（决策 #3）：暂停/恢复时的 job 计时记账。
        "mark_jobs_paused" => {
            let marked =
                mark_jobs_paused_at(Path::new(JOB_DIR), chrono::Utc::now(), process_group_alive)?;
            Ok(serde_json::json!({"marked": marked}))
        }
        "resume_jobs_paused" => {
            let resumed = resume_jobs_paused_at(Path::new(JOB_DIR), chrono::Utc::now())?;
            Ok(serde_json::json!({"resumed": resumed}))
        }
        "apply_patch" => {
            let patches = req
                .payload
                .get("patches")
                .and_then(|v| v.as_array())
                .ok_or_else(|| RuntimeError::InvalidPath("missing patches array".into()))?;
            let result = apply_patch(patches)?;
            Ok(serde_json::to_value(result).unwrap())
        }
        _ => Err(RuntimeError::InvalidPath(format!(
            "unknown operation {}",
            req.operation
        ))),
    }
}
