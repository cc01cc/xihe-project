use super::*;

impl McpSessionManager {
    pub fn new() -> Result<Self> {
        Ok(Self {
            sessions: RwLock::new(HashMap::new()),
            specs: RwLock::new(HashMap::new()),
            capability: Arc::new(RwLock::new(Capability::declared())),
        })
    }

    /// 当前缓存的会话规格（调用路径惰性补齐用）。
    pub async fn spec(&self, workspace_id: &str, server_id: &str) -> Option<StdioServerSpec> {
        self.specs
            .read()
            .await
            .get(&(workspace_id.to_string(), server_id.to_string()))
            .cloned()
    }

    /// 用 CP 期望配置对账本地 spec 表；返回需停止的 server（被删除或 spec hash 变化的）。
    pub async fn reconcile_specs(
        &self,
        workspace_id: &str,
        specs: Vec<StdioServerSpec>,
    ) -> Vec<String> {
        let mut store = self.specs.write().await;
        let mut to_stop = Vec::new();
        let desired: std::collections::HashSet<&str> =
            specs.iter().map(|spec| spec.server_id.as_str()).collect();
        let stale: Vec<(String, String)> = store
            .iter()
            .filter(|((ws, _), _)| ws == workspace_id)
            .filter(|((_, sid), existing)| {
                !desired.contains(sid.as_str())
                    || specs
                        .iter()
                        .any(|spec| spec.server_id == *sid && spec.spec_hash != existing.spec_hash)
            })
            .map(|(key, _)| key.clone())
            .collect();
        for key in stale {
            store.remove(&key);
            to_stop.push(key.1);
        }
        for spec in specs {
            store.insert((workspace_id.to_string(), spec.server_id.clone()), spec);
        }
        to_stop
    }

    /// `session` 能力观测：首次成功 attach → probed ok；create/start 失败 → probed false + reason。
    pub async fn capability(&self) -> Capability {
        self.capability.read().await.clone()
    }

    /// 发送一帧并等待其响应（同 key FIFO 单飞；排队等待受 deadline 约束）。
    pub async fn request(
        &self,
        workspace_id: &str,
        spec: &StdioServerSpec,
        execution_mode: &str,
        workspace_path: &std::path::Path,
        frame: Vec<u8>,
        timeout: Duration,
    ) -> Result<Value> {
        if frame.len() + 1 > MAX_FRAME_BYTES {
            return Err(RuntimeError::McpSessionBusy {
                workspace_id: workspace_id.to_string(),
                server_id: spec.server_id.clone(),
                detail: format!("request frame exceeds {MAX_FRAME_BYTES} bytes"),
            });
        }
        let lane = McpExecutionLane::from_execution_mode(execution_mode);
        if let Some(reason) = lane.unsupported_reason() {
            return Err(RuntimeError::Unsupported {
                capability: "mcp.stdio.lane".to_string(),
                reason,
            });
        }
        let handle = self
            .ensure_session(workspace_id, spec, execution_mode, workspace_path)
            .await;
        let deadline = Instant::now() + timeout;
        let (respond, wait) = oneshot::channel();
        handle
            .tx
            .send(Command::Request {
                frame,
                deadline,
                respond,
            })
            .map_err(|_| RuntimeError::McpSessionUnavailable {
                workspace_id: workspace_id.to_string(),
                server_id: spec.server_id.clone(),
                detail: "session driver stopped".to_string(),
            })?;
        let mut cancellation = CancelOnDrop {
            token: handle.cancel.clone(),
            armed: true,
        };
        match tokio::time::timeout(timeout, wait).await {
            Ok(Ok(result)) => {
                cancellation.disarm();
                result
            }
            Ok(Err(_)) => {
                cancellation.disarm();
                Err(RuntimeError::McpSessionUnavailable {
                    workspace_id: workspace_id.to_string(),
                    server_id: spec.server_id.clone(),
                    detail: "session driver dropped request".to_string(),
                })
            }
            Err(_) => {
                cancellation.disarm();
                self.retire_session((workspace_id.to_string(), spec.server_id.clone()), &handle)
                    .await;
                Err(RuntimeError::McpSessionBusy {
                    workspace_id: workspace_id.to_string(),
                    server_id: spec.server_id.clone(),
                    detail: "request timed out while queued/running".to_string(),
                })
            }
        }
    }

    /// 状态快照（查询路由的数据源；只读宿主注册表）。
    pub async fn servers(&self, workspace_id: &str) -> Vec<SessionSnapshot> {
        let sessions = self.sessions.read().await;
        let mut snapshots = Vec::new();
        for ((ws, _), handle) in sessions.iter() {
            if ws == workspace_id {
                snapshots.push(handle.snapshot.read().await.clone());
            }
        }
        snapshots.sort_by(|a, b| a.server_id.cmp(&b.server_id));
        snapshots
    }
}
