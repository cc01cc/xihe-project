use super::*;

impl McpSessionManager {
    /// 停止单个会话（配置删除路径）。
    pub async fn stop_server(&self, workspace_id: &str, server_id: &str) {
        let handle = self
            .sessions
            .write()
            .await
            .remove(&(workspace_id.to_string(), server_id.to_string()));
        if let Some(handle) = handle {
            handle.cancel.cancel();
            let _ = handle.tx.send(Command::Shutdown);
            let _ = tokio::time::timeout(Duration::from_secs(5), wait_done(&handle)).await;
            info!(
                workspace_id,
                server_id, "mcp session stopped (config removed)"
            );
        }
    }

    /// 容器重建/evict/destroy 路径：清空该 workspace 的全部会话（缺口 A/C 修复）。
    pub async fn cleanup_workspace(&self, workspace_id: &str) {
        let handles: Vec<(String, SessionHandle)> = {
            let mut sessions = self.sessions.write().await;
            let keys: Vec<_> = sessions
                .keys()
                .filter(|(ws, _)| ws == workspace_id)
                .cloned()
                .collect();
            keys.into_iter()
                .filter_map(|key| sessions.remove(&key).map(|handle| (key.1, handle)))
                .collect()
        };
        for (server_id, handle) in handles {
            handle.cancel.cancel();
            let _ = handle.tx.send(Command::Shutdown);
            let _ = tokio::time::timeout(Duration::from_secs(5), wait_done(&handle)).await;
            info!(
                workspace_id,
                server_id, "mcp session cleaned up with workspace"
            );
        }
    }

    /// 进程退出前的统一清理（优雅关闭路径）。
    pub async fn shutdown_all(&self) {
        let handles: Vec<SessionHandle> = {
            let mut sessions = self.sessions.write().await;
            sessions.drain().map(|(_, handle)| handle).collect()
        };
        for handle in handles {
            handle.cancel.cancel();
            let _ = handle.tx.send(Command::Shutdown);
            let _ = tokio::time::timeout(Duration::from_secs(5), wait_done(&handle)).await;
        }
    }

    pub(crate) async fn ensure_session(
        &self,
        workspace_id: &str,
        spec: &StdioServerSpec,
        execution_mode: &str,
        workspace_path: &std::path::Path,
    ) -> SessionHandle {
        // Keep the expected-spec table current even on the direct request path
        // (config reconcile prunes/rebuilds from this table).
        self.specs.write().await.insert(
            (workspace_id.to_string(), spec.server_id.clone()),
            spec.clone(),
        );
        let key = (workspace_id.to_string(), spec.server_id.clone());
        let lane = McpExecutionLane::from_execution_mode(execution_mode);
        // 命中且 spec 未变 → 复用（hash 变化视为新周期，重建）。
        {
            let sessions = self.sessions.read().await;
            if let Some(handle) = sessions.get(&key)
                && handle.spec_hash == spec.spec_hash
                && handle.lane == lane
                && !handle.cancel.is_cancelled()
                && !handle.tx.is_closed()
                && handle.snapshot.read().await.state != SessionStateKind::Stopped
            {
                return handle.clone();
            }
        }
        let stale = {
            let mut sessions = self.sessions.write().await;
            if let Some(handle) = sessions.get(&key)
                && handle.spec_hash == spec.spec_hash
                && handle.lane == lane
                && !handle.cancel.is_cancelled()
                && !handle.tx.is_closed()
                && handle.snapshot.read().await.state != SessionStateKind::Stopped
            {
                return handle.clone();
            }
            sessions.remove(&key)
        };
        if let Some(handle) = stale {
            handle.cancel.cancel();
            let _ = handle.tx.send(Command::Shutdown);
            let _ = tokio::time::timeout(Duration::from_secs(5), wait_done(&handle)).await;
        }
        let mut sessions = self.sessions.write().await;
        if let Some(handle) = sessions.get(&key)
            && handle.spec_hash == spec.spec_hash
            && handle.lane == lane
            && !handle.cancel.is_cancelled()
            && !handle.tx.is_closed()
            && handle.snapshot.read().await.state != SessionStateKind::Stopped
        {
            return handle.clone();
        }
        let epoch = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_millis() as u64)
            .unwrap_or(0);
        let snapshot = Arc::new(RwLock::new(SessionSnapshot {
            server_id: spec.server_id.clone(),
            state: SessionStateKind::Starting,
            attempt: 0,
            last_error: None,
            since_ms: epoch,
            epoch,
        }));
        let (tx, rx) = mpsc::unbounded_channel();
        let cancel = CancellationToken::new();
        let (done_tx, done_rx) = watch::channel(false);
        let driver = SessionDriver {
            lane,
            workspace_path: workspace_path.to_path_buf(),
            workspace_id: workspace_id.to_string(),
            spec: spec.clone(),
            cmd_rx: rx,
            snapshot: snapshot.clone(),
            capability: self.capability.clone(),
            cancel: cancel.clone(),
            done: done_tx,
            policy: RestartPolicy::new(),
            running: None,
        };
        tokio::spawn(driver.run());
        let handle = SessionHandle {
            tx,
            snapshot,
            cancel,
            done: done_rx,
            spec_hash: spec.spec_hash.clone(),
            lane,
        };
        sessions.insert(key, handle.clone());
        info!(
            workspace_id,
            server_id = %spec.server_id,
            epoch,
            "mcp session created"
        );
        handle
    }

    pub(crate) async fn retire_session(&self, key: (String, String), handle: &SessionHandle) {
        let removed = {
            let mut sessions = self.sessions.write().await;
            if sessions
                .get(&key)
                .is_some_and(|current| current.tx.same_channel(&handle.tx))
            {
                sessions.remove(&key)
            } else {
                None
            }
        };
        if let Some(handle) = removed {
            handle.cancel.cancel();
            let _ = handle.tx.send(Command::Shutdown);
            let _ = tokio::time::timeout(Duration::from_secs(5), wait_done(&handle)).await;
        }
    }
}
