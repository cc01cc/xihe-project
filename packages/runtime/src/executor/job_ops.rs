//! Router-level command/background job surface.
//!
//! task-1269: moved verbatim out of `executor.rs` (pure split, no behaviour change).

use super::*;

impl WorkspaceExecutionRouter {
    pub async fn execute_command(
        &self,
        workspace_id: &str,
        command: &str,
        args: Vec<String>,
        timeout: Option<u64>,
        truncate_limit: Option<u64>,
    ) -> Result<Value> {
        // PLAN-0308 T3.4（决策 #31）：容器守卫由**授权值**派生，不再由调用方或容器默认值决定——
        // 时间守卫 = 本跳生效等待值（含 per-call / ENV / 预热增量）；输出守卫 = CP 下发的上限。
        // 调用方显式给更小的值仅作收窄（超出授权无效）。
        let guard_seconds =
            tool_timeout::time_guard(tool_timeout::current_or_resolve().seconds, timeout);
        let guard_limit =
            tool_timeout::output_limit_guard(tool_timeout::current_output_limit(), truncate_limit);
        // PLAN-0381 T2.1：workspaceId 随请求下发，retained bundle 落归属记录
        // （read 侧 fail-closed 校验，m2-contract.md §1/§2）。
        let payload = serde_json::json!({"workspaceId": workspace_id, "command": command, "args": args, "timeout": guard_seconds, "truncate_limit": guard_limit});
        self.exec_oneshot(workspace_id, "execute_command", payload)
            .await
    }

    #[allow(clippy::too_many_arguments)]
    pub async fn execute_command_in_root(
        &self,
        workspace_id: &str,
        boundary: &fs::RootBoundary,
        cwd: &str,
        command: &str,
        args: Vec<String>,
        timeout: Option<u64>,
        truncate_limit: Option<u64>,
    ) -> Result<Value> {
        let roots = self.ensurer.declared_roots(workspace_id).await?;
        let scope = crate::call_scope::narrow_to_cwd(&roots, cwd)
            .map_err(|error| RuntimeError::InvalidPath(format!("call scope {error}: cwd={cwd}")))?;
        let cwd_root = scope
            .roots
            .roots
            .first()
            .ok_or_else(|| RuntimeError::InvalidPath("CWD_ROOT_REQUIRED".into()))?;
        if cwd_root.root_id != boundary.root_id {
            return Err(RuntimeError::InvalidPath(format!(
                "CWD_ROOT_MISMATCH: cwd selects rootId={} but the call selected rootId={}",
                cwd_root.root_id, boundary.root_id
            )));
        }
        let guard_seconds =
            tool_timeout::time_guard(tool_timeout::current_or_resolve().seconds, timeout);
        let guard_limit =
            tool_timeout::output_limit_guard(tool_timeout::current_output_limit(), truncate_limit);
        let payload = serde_json::json!({
            "workspaceId": workspace_id,
            "rootId": boundary.root_id,
            "cwd": cwd,
            "command": command,
            "args": args,
            "timeout": guard_seconds,
            "truncate_limit": guard_limit
        });
        self.exec_oneshot_in_root(workspace_id, boundary, "execute_command", payload)
            .await
    }

    pub async fn start_background_process(
        &self,
        workspace_id: &str,
        command: &str,
        args: Vec<String>,
        timeout_secs: Option<u64>,
    ) -> Result<String> {
        let mut payload =
            serde_json::json!({"workspaceId": workspace_id, "command": command, "args": args});
        // PLAN-0317 T3.3：把工具面的 timeout 落实为任务运行时限（容器侧 None→默认 60 分钟）。
        if let Some(timeout_secs) = timeout_secs {
            payload["timeoutSecs"] = serde_json::json!(timeout_secs);
        }
        let val = self
            .exec_oneshot(workspace_id, "start_background_process", payload)
            .await?;
        Ok(val
            .get("jobId")
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .to_string())
    }

    pub async fn start_background_process_in_root(
        &self,
        workspace_id: &str,
        boundary: &fs::RootBoundary,
        cwd: &str,
        command: &str,
        args: Vec<String>,
        timeout_secs: Option<u64>,
    ) -> Result<String> {
        let roots = self.ensurer.declared_roots(workspace_id).await?;
        let scope = crate::call_scope::narrow_to_cwd(&roots, cwd)
            .map_err(|error| RuntimeError::InvalidPath(format!("call scope {error}: cwd={cwd}")))?;
        let cwd_root = scope
            .roots
            .roots
            .first()
            .ok_or_else(|| RuntimeError::InvalidPath("CWD_ROOT_REQUIRED".into()))?;
        if cwd_root.root_id != boundary.root_id {
            return Err(RuntimeError::InvalidPath(format!(
                "CWD_ROOT_MISMATCH: cwd selects rootId={} but the call selected rootId={}",
                cwd_root.root_id, boundary.root_id
            )));
        }
        let mut payload = serde_json::json!({
            "workspaceId": workspace_id,
            "rootId": boundary.root_id,
            "cwd": cwd,
            "command": command,
            "args": args
        });
        if let Some(timeout_secs) = timeout_secs {
            payload["timeoutSecs"] = serde_json::json!(timeout_secs);
        }
        let val = self
            .exec_oneshot_in_root(workspace_id, boundary, "start_background_process", payload)
            .await?;
        Ok(val
            .get("jobId")
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .to_string())
    }

    pub async fn list_background_processes(&self, workspace_id: &str) -> Result<Value> {
        let payload = serde_json::json!({"workspaceId": workspace_id});
        self.exec_oneshot(workspace_id, "list_background_processes", payload)
            .await
    }

    pub async fn get_background_process(&self, workspace_id: &str, job_id: &str) -> Result<Value> {
        let payload = serde_json::json!({"workspaceId": workspace_id, "jobId": job_id});
        self.exec_oneshot(workspace_id, "get_background_process", payload)
            .await
    }

    pub async fn cancel_background_process(
        &self,
        workspace_id: &str,
        job_id: &str,
    ) -> Result<Value> {
        let payload = serde_json::json!({"workspaceId": workspace_id, "jobId": job_id});
        self.exec_oneshot(workspace_id, "cancel_background_process", payload)
            .await
    }

    /// Reclaims expired finished jobs inside an already-materialized
    /// container. Deliberately skips materialization and the activity
    /// timestamp so the periodic maintenance loop cannot keep an idle
    /// workspace active (see PLAN-0317 T1.1).
    pub async fn cleanup_jobs(&self, workspace_id: &str) -> Result<Value> {
        self.exec_oneshot_existing(workspace_id, "cleanup_jobs", Value::Null)
            .await
    }

    /// PLAN-0344 T1.3：容器暂停前给运行中 job 打暂停标记（容器仍可 exec）。
    pub async fn mark_jobs_paused(&self, workspace_id: &str) -> Result<Value> {
        self.exec_oneshot_existing(workspace_id, "mark_jobs_paused", Value::Null)
            .await
    }

    /// PLAN-0344 T1.3：destroy 前枚举仍存活（status=running）的 jobId。
    /// 走 existing 通道：不触发 materialize / 活动时间刷新，也不受 destroying
    /// 闸门影响（容器尚在，最后一次读账）。
    pub async fn list_running_job_ids(&self, workspace_id: &str) -> Result<Vec<String>> {
        let value = self
            .exec_oneshot_existing(workspace_id, "list_background_processes", Value::Null)
            .await?;
        let ids = value
            .get("jobs")
            .and_then(|jobs| jobs.as_array())
            .map(|jobs| {
                jobs.iter()
                    .filter(|job| {
                        job.get("status").and_then(|status| status.as_str()) == Some("running")
                    })
                    .filter_map(|job| {
                        job.get("jobId")
                            .and_then(|job_id| job_id.as_str())
                            .map(str::to_string)
                    })
                    .collect()
            })
            .unwrap_or_default();
        Ok(ids)
    }

    /// PLAN-0381 T2.2：结构化分页读（stream 选择 + workspace 归属校验 +
    /// offset/nextOffset/sizeBytes/truncated 直出，m2-contract.md §2）。
    pub async fn read_command_output(
        &self,
        workspace_id: &str,
        artifact_id: &str,
        stream: &str,
        offset: Option<usize>,
        limit: Option<usize>,
    ) -> Result<Value> {
        let payload = serde_json::json!({
            "artifact_id": artifact_id,
            "workspaceId": workspace_id,
            "stream": stream,
            "offset": offset,
            "limit": limit,
        });
        self.exec_oneshot(workspace_id, "read_command_output", payload)
            .await
    }

    /// PLAN-0344 T1.2：CP 续看端点的结构化 job 输出分页（字节游标 / UTF-8 安全）。
    pub async fn read_job_output(
        &self,
        workspace_id: &str,
        job_id: &str,
        stream: &str,
        offset: Option<usize>,
        limit: Option<usize>,
    ) -> Result<Value> {
        let payload = serde_json::json!({
            "workspaceId": workspace_id,
            "jobId": job_id,
            "stream": stream,
            "offset": offset,
            "limit": limit,
        });
        self.exec_oneshot(workspace_id, "read_job_output", payload)
            .await
    }
}
