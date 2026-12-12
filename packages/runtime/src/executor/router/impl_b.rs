use super::*;

impl WorkspaceExecutionRouter {
    pub(crate) async fn ensure(
        &self,
        workspace_id: &str,
    ) -> Result<crate::gateway::XiheRuntimeInstance> {
        // 若本次 ensure 会激活一个暂停容器（unpause 路径），恢复后把暂停时长
        // 计入 job 计时，避免「解冻即 timeout」的误杀。
        // paused 判定为内存态，不产生额外 exec。
        let was_paused = self.ensurer.workspace_is_paused(workspace_id).await;
        let instance = self
            .ensurer
            .ensure_workspace_materialized(workspace_id)
            .await?;
        if was_paused {
            match self
                .exec_oneshot_existing(workspace_id, "resume_jobs_paused", Value::Null)
                .await
            {
                Ok(value) => {
                    let resumed = value.get("resumed").and_then(|v| v.as_u64()).unwrap_or(0);
                    if resumed > 0 {
                        tracing::info!(
                            workspace_id,
                            resumed,
                            "job pause clock folded back into runtime budget"
                        );
                    }
                }
                Err(error) => {
                    tracing::warn!(
                        workspace_id,
                        error = %error,
                        "job pause clock resume failed; timeout budget keeps wall clock"
                    );
                }
            }
        }
        // CP 切换执行模式会推进 generation，本次物化因此拿到
        // 新模式；旧模式遗留的 Job 与一次性执行必须在这里终止，避免旧句柄、
        // 旧进程跨越模式存活（CP 侧另有 WORKSPACE_BUSY 兜底 durable job）。
        let current_mode = instance.execution_mode.clone();
        let previous_mode = self
            .mode_by_workspace
            .lock()
            .expect("mode map poisoned")
            .insert(workspace_id.to_string(), current_mode.clone());
        if let Some(previous_mode) = previous_mode.filter(|mode| mode != &current_mode) {
            let jobs = self.job_engine.terminate_workspace(workspace_id);
            let inflight = self.in_flight.cancel_workspace(workspace_id);
            tracing::info!(
                workspace_id,
                previous_mode,
                current_mode,
                jobs,
                inflight,
                "execution mode switch terminated previous executions"
            );
        }
        Ok(instance)
    }

    /// Delegate to the single implementation in `workspace.rs` so the
    /// stack prefix cannot drift between the two call sites.
    pub(crate) fn container_name(workspace_id: &str) -> String {
        crate::workspace::container_name(workspace_id)
    }

    pub(crate) async fn exec_oneshot(
        &self,
        workspace_id: &str,
        operation: &str,
        payload: Value,
    ) -> Result<Value> {
        validate_file_operation_payload(operation, &payload)?;
        let instance = self.ensure(workspace_id).await?;
        // The mode travels with the materialized instance: re-fetching the spec
        // here would let a concurrent mode switch route a stale instance.
        if instance.execution_mode != "docker" {
            let execution_mode = instance.execution_mode.clone();
            return self
                .execute_direct_attach_operation(
                    workspace_id,
                    &instance.workspace_path,
                    None,
                    &execution_mode,
                    operation,
                    payload,
                )
                .await;
        }
        self.exec_oneshot_inner(workspace_id, operation, payload)
            .await
    }

    /// Route one file operation to its explicitly selected declared root.
    /// The operation resolves against that root's own host path; there is
    /// no first-root fallback (serving another root would be a boundary lie).
    ///
    /// There is no primary/secondary privilege split.
    /// `declared_root_operation_support` decides by `(execution mode, access)`;
    /// `windows-host` resolves each root on the host, `windows-mxc` grants every
    /// declared root in the policy and routes the file worker by `rootId`, and
    /// `docker` still fails closed with an explicit per-root code because it has
    /// no per-root mount mapping.
    pub(crate) async fn exec_oneshot_in_root(
        &self,
        workspace_id: &str,
        boundary: &fs::RootBoundary,
        operation: &str,
        payload: Value,
    ) -> Result<Value> {
        let root_id = boundary.root_id.as_str();
        validate_file_operation_payload(operation, &payload)?;
        let instance = self.ensure(workspace_id).await?;
        declared_root_operation_support(&instance.execution_mode, operation).map_err(|reason| {
            RuntimeError::Unsupported {
                capability: format!("file-operation:{operation}:root:{root_id}"),
                reason,
            }
        })?;
        let root_path = boundary.host_path.to_string_lossy().into_owned();
        if matches!(operation, "execute_command" | "start_background_process") {
            return self
                .execute_direct_attach_operation(
                    workspace_id,
                    &root_path,
                    Some(root_id),
                    &instance.execution_mode,
                    operation,
                    payload,
                )
                .await;
        }
        if instance.execution_mode == "windows-mxc" {
            return self
                .execute_mxc_file_operation(
                    workspace_id,
                    &instance.workspace_path,
                    root_id,
                    operation,
                    payload,
                    None,
                )
                .await;
        }
        self.execute_direct_attach_operation(
            workspace_id,
            &root_path,
            Some(root_id),
            &instance.execution_mode,
            operation,
            payload,
        )
        .await
    }
}
