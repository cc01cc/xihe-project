//! stdio MCP 会话承载：windows-host / windows-mxc 都走宿主长驻子进程。
//! Docker MCP 冻结，不提供 host fallback，也不保留容器执行分支。
//!
//! 规范：`plans/PLAN-0347-XH-backend-seam-bridge/spec/session-lifecycle.md`。
//! 要点：`(workspace, serverId)` 一条会话；非 TTY；换行分隔 JSON-RPC；v1 FIFO 单飞；
//! 预算 3 次 + 退避 1/5/15s + 冷却 5 分钟（半开）；终止先关 stdin，
//! 超时后按宿主 PID 杀整棵进程树。

use std::collections::{HashMap, VecDeque};
use std::io::ErrorKind;
use std::path::PathBuf;
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};
use serde_json::Value;
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio::sync::{RwLock, mpsc, oneshot, watch};
use tokio_util::sync::CancellationToken;
use tracing::{info, warn};

use crate::backend::Capability;
use crate::error::{Result, RuntimeError};
use crate::plugin::spec::INHERITED_ENV_KEYS;

/// 双向帧上限（spec §5）。
pub const MAX_FRAME_BYTES: usize = 1024 * 1024;
/// 配置轮询周期（沿用 30s，CHN-2 语义）。
pub const CONFIG_POLL_INTERVAL: Duration = Duration::from_secs(30);
/// 会话层读超时兜底；调用方（CP/Agent）工具等待值优先。
pub const DEFAULT_REQUEST_TIMEOUT: Duration = Duration::from_secs(600);
/// 同一故障周期最多重启次数（决策 #8）。
pub const RESTART_BUDGET: u32 = 3;
/// 退避阶梯（决策 #8）。
pub const BACKOFF_SECS: [u64; 3] = [1, 5, 15];
/// 预算耗尽后的冷却窗口（决策 #8）。
pub const FAILURE_COOLDOWN: Duration = Duration::from_secs(300);

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum SessionStateKind {
    Starting,
    Ready,
    Restarting,
    Failed,
    Stopped,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct SessionSnapshot {
    pub server_id: String,
    pub state: SessionStateKind,
    pub attempt: u32,
    pub last_error: Option<String>,
    /// 进入当前状态的时间（Unix 毫秒）。
    pub since_ms: u64,
    pub epoch: u64,
}

#[derive(Debug, Clone, PartialEq)]
pub struct StdioServerSpec {
    pub server_id: String,
    pub command: String,
    pub args: Vec<String>,
    /// CP 配置 hash（变化视为新故障周期并重建会话）。
    pub spec_hash: String,
}

/// Where the stdio MCP server process runs. Both Windows execution modes use
/// the same host-long-lived child; Docker is a terminal `UNSUPPORTED` state.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum McpExecutionLane {
    Host,
    Mxc,
    DockerFrozen,
    Unsupported,
}

impl McpExecutionLane {
    pub fn from_execution_mode(mode: &str) -> Self {
        match mode {
            "windows-host" => Self::Host,
            "windows-mxc" => Self::Mxc,
            "docker" => Self::DockerFrozen,
            _ => Self::Unsupported,
        }
    }

    /// Read-only capability projection for the execution lane. It states where
    /// the stdio MCP process runs; it does not alter the spawn path.
    pub fn capability(&self) -> Value {
        match self {
            Self::Host => serde_json::json!({
                "lane": "host",
                "processHost": "windows-host",
                "hostProcess": true,
                "entersMxcSandbox": false,
                "pathScopeAdvisoryOnly": true,
                "available": true,
            }),
            Self::Mxc => serde_json::json!({
                "lane": "mxc",
                "processHost": "windows-host",
                "hostProcess": true,
                "entersMxcSandbox": false,
                "pathScopeAdvisoryOnly": false,
                "available": true,
            }),
            Self::DockerFrozen => serde_json::json!({
                "lane": "docker-frozen",
                "processHost": "windows-host",
                "hostProcess": false,
                "entersMxcSandbox": false,
                "pathScopeAdvisoryOnly": false,
                "available": false,
                "reason": self.unsupported_reason(),
            }),
            Self::Unsupported => serde_json::json!({
                "lane": "unsupported",
                "processHost": "windows-host",
                "hostProcess": false,
                "entersMxcSandbox": false,
                "pathScopeAdvisoryOnly": false,
                "available": false,
                "reason": self.unsupported_reason(),
            }),
        }
    }

    /// The only process carrier this lane supports. Both Windows execution
    /// modes share the host child; Docker and unknown modes have none.
    pub fn process_carrier(&self) -> Option<&'static str> {
        match self {
            Self::Host | Self::Mxc => Some("windows-host"),
            Self::DockerFrozen | Self::Unsupported => None,
        }
    }

    pub fn is_host(&self) -> bool {
        matches!(self, Self::Host | Self::Mxc)
    }

    pub fn code(&self) -> &'static str {
        match self {
            Self::Host => "host",
            Self::Mxc => "mxc",
            Self::DockerFrozen => "docker-frozen",
            Self::Unsupported => "unsupported",
        }
    }

    pub fn unsupported_reason(&self) -> Option<String> {
        match self {
            Self::Host | Self::Mxc => None,
            Self::DockerFrozen => {
                Some("UNSUPPORTED: Docker is frozen for stdio MCP; no host fallback".to_string())
            }
            Self::Unsupported => {
                Some("UNSUPPORTED: stdio MCP requires windows-host or windows-mxc".to_string())
            }
        }
    }
}

/// CP stdio 配置拉取：`Err` 与「空配置」必须可区分（CHN-2），调用方在错误时保留现有会话。
pub async fn fetch_stdio_specs(
    cp_url: &str,
    api_token: &str,
    workspace_id: &str,
) -> std::result::Result<(String, Vec<StdioServerSpec>), String> {
    let url = format!("{cp_url}/internal/v1/workspaces/{workspace_id}/stdio-servers");
    let resp = reqwest::Client::new()
        .get(&url)
        .bearer_auth(api_token)
        .send()
        .await
        .map_err(|error| format!("stdio-servers request failed: {error}"))?;
    if !resp.status().is_success() {
        return Err(format!("stdio-servers returned {}", resp.status()));
    }
    let config = resp
        .json::<Value>()
        .await
        .map_err(|error| format!("failed to parse stdio-servers: {error}"))?;
    let hash = config
        .get("hash")
        .and_then(Value::as_str)
        .unwrap_or("")
        .to_string();
    let mut specs = Vec::new();
    if let Some(servers) = config.get("servers").and_then(Value::as_array) {
        for server in servers {
            let server_id = server.get("name").and_then(Value::as_str).unwrap_or("");
            if server_id.is_empty() {
                continue;
            }
            let config_obj = server.get("config");
            let command = config_obj
                .and_then(|c| c.get("command"))
                .and_then(Value::as_str)
                .unwrap_or("");
            if command.is_empty() {
                continue;
            }
            let args: Vec<String> = config_obj
                .and_then(|c| c.get("args"))
                .and_then(Value::as_array)
                .map(|values| {
                    values
                        .iter()
                        .filter_map(|value| value.as_str().map(String::from))
                        .collect()
                })
                .unwrap_or_default();
            specs.push(StdioServerSpec {
                server_id: server_id.to_string(),
                command: command.to_string(),
                args,
                spec_hash: hash.clone(),
            });
        }
    }
    Ok((hash, specs))
}

/// 纯重启策略：预算 / 退避 / 冷却（决策 #8），可单测。
#[derive(Debug, Default, Clone)]
pub struct RestartPolicy {
    attempt: u32,
    failed_since: Option<Instant>,
}

#[derive(Debug, PartialEq)]
pub enum PolicyOutcome {
    RetryIn(Duration),
    /// 预算耗尽：进入 Failed，冷却 5 分钟（半开）。
    Exhausted,
}

impl RestartPolicy {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn attempt(&self) -> u32 {
        self.attempt
    }

    pub fn on_success(&mut self) {
        self.attempt = 0;
        self.failed_since = None;
    }

    pub fn on_failure(&mut self) -> PolicyOutcome {
        self.attempt = self.attempt.saturating_add(1);
        if self.attempt > RESTART_BUDGET {
            self.failed_since = Some(Instant::now());
            PolicyOutcome::Exhausted
        } else {
            let index = (self.attempt as usize - 1).min(BACKOFF_SECS.len() - 1);
            PolicyOutcome::RetryIn(Duration::from_secs(BACKOFF_SECS[index]))
        }
    }

    /// 冷却结束后的下一次触发开启新一轮预算（半开）。
    pub fn cooldown_elapsed(&self) -> bool {
        self.failed_since
            .map(|since| since.elapsed() >= FAILURE_COOLDOWN)
            .unwrap_or(true)
    }

    pub fn reset_for_half_open(&mut self) {
        self.attempt = 0;
        self.failed_since = None;
    }
}

/// 从缓冲中切出完整行（含边界处理）；调用方负责上限判定。
pub fn split_complete_lines(buf: &mut Vec<u8>) -> Vec<Vec<u8>> {
    let mut lines = Vec::new();
    while let Some(pos) = buf.iter().position(|b| *b == b'\n') {
        let mut line: Vec<u8> = buf.drain(..=pos).collect();
        line.pop(); // 去掉 '\n'
        lines.push(line);
    }
    lines
}

enum Command {
    Request {
        frame: Vec<u8>,
        deadline: Instant,
        respond: oneshot::Sender<Result<Value>>,
    },
    Shutdown,
}

#[derive(Clone)]
struct SessionHandle {
    tx: mpsc::UnboundedSender<Command>,
    snapshot: Arc<RwLock<SessionSnapshot>>,
    cancel: CancellationToken,
    done: watch::Receiver<bool>,
    spec_hash: String,
    /// A session is bound to one lane; switching lanes must rebuild, not reuse.
    lane: McpExecutionLane,
}

struct CancelOnDrop {
    token: CancellationToken,
    armed: bool,
}

impl CancelOnDrop {
    fn disarm(&mut self) {
        self.armed = false;
    }
}

impl Drop for CancelOnDrop {
    fn drop(&mut self) {
        if self.armed {
            self.token.cancel();
        }
    }
}

async fn wait_done(handle: &SessionHandle) {
    let mut done = handle.done.clone();
    if !*done.borrow() {
        let _ = done.wait_for(|finished| *finished).await;
    }
}

/// 宿主侧会话管理器：`(workspace, serverId)` 一条会话，多调用者共享（决策 #20）。
pub struct McpSessionManager {
    sessions: RwLock<HashMap<(String, String), SessionHandle>>,
    /// CP 期望配置（reconcile 写入；调用路径在缓存未命中时惰性补齐）。
    specs: RwLock<HashMap<(String, String), StdioServerSpec>>,
    capability: Arc<RwLock<Capability>>,
}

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

    /// 状态快照（spec §6 查询路由的数据源；只读宿主注册表）。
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

    async fn ensure_session(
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

    async fn retire_session(&self, key: (String, String), handle: &SessionHandle) {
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

#[derive(Debug)]
enum LineEvent {
    Line(Vec<u8>),
    Closed(Option<String>),
}

struct HostRunning {
    child: tokio::process::Child,
    input: tokio::process::ChildStdin,
    line_rx: mpsc::UnboundedReceiver<LineEvent>,
    pending_lines: VecDeque<Vec<u8>>,
}

enum StartProcessFailure {
    ExecutableNotFound { command: String },
    Other(String),
}

struct SessionDriver {
    lane: McpExecutionLane,
    /// Host/MXC cwd: the materialized workspace root.
    workspace_path: PathBuf,
    workspace_id: String,
    spec: StdioServerSpec,
    cmd_rx: mpsc::UnboundedReceiver<Command>,
    snapshot: Arc<RwLock<SessionSnapshot>>,
    capability: Arc<RwLock<Capability>>,
    cancel: CancellationToken,
    done: watch::Sender<bool>,
    policy: RestartPolicy,
    running: Option<HostRunning>,
}

impl SessionDriver {
    async fn run(mut self) {
        loop {
            tokio::select! {
                _ = self.cancel.cancelled() => {
                    self.terminate().await;
                    self.set_state(SessionStateKind::Stopped, None).await;
                    break;
                }
                command = self.cmd_rx.recv() => {
                    match command {
                        None => break,
                        Some(Command::Shutdown) => {
                            self.terminate().await;
                            self.set_state(SessionStateKind::Stopped, None).await;
                            break;
                        }
                        Some(Command::Request {
                            frame,
                            deadline,
                            respond,
                        }) => {
                            if Instant::now() >= deadline {
                                let _ = respond.send(Err(RuntimeError::McpSessionBusy {
                                    workspace_id: self.workspace_id.clone(),
                                    server_id: self.spec.server_id.clone(),
                                    detail: "request expired while queued".to_string(),
                                }));
                                continue;
                            }
                            if let Err(error) = self.ensure_ready().await {
                                let _ = respond.send(Err(error));
                                continue;
                            }
                            let result = self.roundtrip(&frame, deadline).await;
                            match result {
                                Ok(value) => {
                                    self.policy.on_success();
                                    let _ = respond.send(Ok(value));
                                }
                                Err(error) => {
                                    self.record_failure(&error.to_string()).await;
                                    let _ = respond.send(Err(error));
                                }
                            }
                        }
                    }
                }
            }
        }
        let _ = self.done.send(true);
    }

    /// 就绪保障：无进程则按预算重启；Failed 且冷却结束则半开重试一轮。
    async fn ensure_ready(&mut self) -> Result<()> {
        if let Some((line_rx, pending_lines)) = self
            .running
            .as_mut()
            .map(|running| (&mut running.line_rx, &mut running.pending_lines))
        {
            if !line_rx.is_closed() || !pending_lines.is_empty() {
                return Ok(());
            }
            // 读通道已关闭：进程已退出。
            self.record_failure("mcp server process exited").await;
        }
        let failed_without_cooldown = self.snapshot.read().await.state == SessionStateKind::Failed
            && !self.policy.cooldown_elapsed();
        if failed_without_cooldown {
            let reason = self.last_error().await;
            return Err(RuntimeError::McpSessionFailed {
                workspace_id: self.workspace_id.clone(),
                server_id: self.spec.server_id.clone(),
                reason,
            });
        }
        if self.policy.cooldown_elapsed() && self.policy.attempt() > RESTART_BUDGET {
            self.policy.reset_for_half_open();
        }
        if let Some(reason) = self.lane.unsupported_reason() {
            self.set_state(SessionStateKind::Failed, Some(reason.clone()))
                .await;
            return Err(RuntimeError::Unsupported {
                capability: "mcp.stdio.lane".to_string(),
                reason,
            });
        }
        // 预算内立即重试（退避 1/5/15s）。spawn 成功不等于协议成功，
        // 因此 budget 只在首个完整 round-trip 成功后清零。
        loop {
            if self.cancel.is_cancelled() {
                return Err(RuntimeError::McpSessionUnavailable {
                    workspace_id: self.workspace_id.clone(),
                    server_id: self.spec.server_id.clone(),
                    detail: "session cancelled while starting".to_string(),
                });
            }
            match self.start_process().await {
                Ok(()) => {
                    self.set_state(SessionStateKind::Ready, None).await;
                    return Ok(());
                }
                Err(StartProcessFailure::ExecutableNotFound { command }) => {
                    self.terminate().await;
                    let error = RuntimeError::McpExecutableNotFound {
                        workspace_id: self.workspace_id.clone(),
                        server_id: self.spec.server_id.clone(),
                        command,
                    };
                    self.set_state(SessionStateKind::Failed, Some(error.to_string()))
                        .await;
                    return Err(error);
                }
                Err(StartProcessFailure::Other(reason)) => match self.policy.on_failure() {
                    PolicyOutcome::RetryIn(delay) => {
                        self.set_state(SessionStateKind::Restarting, Some(reason.clone()))
                            .await;
                        tokio::select! {
                            _ = self.cancel.cancelled() => {
                                return Err(RuntimeError::McpSessionUnavailable {
                                    workspace_id: self.workspace_id.clone(),
                                    server_id: self.spec.server_id.clone(),
                                    detail: "session cancelled during restart backoff".to_string(),
                                });
                            }
                            _ = tokio::time::sleep(delay) => {}
                        }
                    }
                    PolicyOutcome::Exhausted => {
                        self.terminate().await;
                        self.set_state(SessionStateKind::Failed, Some(reason.clone()))
                            .await;
                        return Err(RuntimeError::McpSessionFailed {
                            workspace_id: self.workspace_id.clone(),
                            server_id: self.spec.server_id.clone(),
                            reason,
                        });
                    }
                },
            }
        }
    }

    async fn last_error(&self) -> String {
        self.snapshot
            .read()
            .await
            .last_error
            .clone()
            .unwrap_or_else(|| "mcp session failed".to_string())
    }

    async fn record_failure(&mut self, reason: &str) {
        self.terminate().await;
        match self.policy.on_failure() {
            PolicyOutcome::RetryIn(_) => {
                self.set_state(SessionStateKind::Restarting, Some(reason.to_string()))
                    .await;
            }
            PolicyOutcome::Exhausted => {
                self.set_state(SessionStateKind::Failed, Some(reason.to_string()))
                    .await;
            }
        }
    }

    async fn start_process(&mut self) -> std::result::Result<(), StartProcessFailure> {
        match self.lane.process_carrier() {
            Some("windows-host") => self.start_host_process().await,
            _ => Err(StartProcessFailure::Other(
                self.lane
                    .unsupported_reason()
                    .unwrap_or_else(|| "MCP session has no process carrier".to_string()),
            )),
        }
    }

    async fn start_host_process(&mut self) -> std::result::Result<(), StartProcessFailure> {
        let mut command = tokio::process::Command::new(&self.spec.command);
        command
            .args(&self.spec.args)
            .current_dir(&self.workspace_path)
            .env_clear()
            .envs(mcp_host_env())
            .stdin(std::process::Stdio::piped())
            .stdout(std::process::Stdio::piped())
            .stderr(std::process::Stdio::piped())
            .kill_on_drop(true);
        #[cfg(unix)]
        command.process_group(0);
        #[cfg(windows)]
        {
            // Same console-hiding rule as the process guard: a console child of a
            // console-less Runtime must not pop a window.
            const CREATE_NO_WINDOW: u32 = 0x0800_0000;
            command.creation_flags(CREATE_NO_WINDOW);
        }
        let mut child = command.spawn().map_err(|error| {
            self.capability_failed(format!("host spawn failed: {error}"));
            if error.kind() == ErrorKind::NotFound {
                StartProcessFailure::ExecutableNotFound {
                    command: self.spec.command.clone(),
                }
            } else {
                StartProcessFailure::Other(format!("host spawn failed: {error}"))
            }
        })?;
        let (stdout, stderr, stdin) = match (|| -> std::result::Result<_, String> {
            let stdout = child
                .stdout
                .take()
                .ok_or_else(|| "host child has no stdout".to_string())?;
            let stderr = child
                .stderr
                .take()
                .ok_or_else(|| "host child has no stderr".to_string())?;
            let stdin = child
                .stdin
                .take()
                .ok_or_else(|| "host child has no stdin".to_string())?;
            Ok((stdout, stderr, stdin))
        })() {
            Ok(pipes) => pipes,
            Err(reason) => {
                reap_host_child(&self.workspace_id, &self.spec.server_id, child).await;
                return Err(StartProcessFailure::Other(reason));
            }
        };
        self.capability_ok().await;
        let (line_tx, line_rx) = mpsc::unbounded_channel();
        tokio::spawn(host_reader_task(stdout, stderr, line_tx));
        self.running = Some(HostRunning {
            child,
            input: stdin,
            line_rx,
            pending_lines: VecDeque::new(),
        });
        info!(
            workspace_id = %self.workspace_id,
            server_id = %self.spec.server_id,
            lane = self.lane.code(),
            command = %self.spec.command,
            "mcp session host process started"
        );
        Ok(())
    }

    async fn roundtrip(&mut self, frame: &[u8], deadline: Instant) -> Result<Value> {
        let request_id = serde_json::from_slice::<Value>(frame)
            .ok()
            .and_then(|value| value.get("id").cloned());
        let Some(running) = self.running.as_mut() else {
            return Err(RuntimeError::McpSessionUnavailable {
                workspace_id: self.workspace_id.clone(),
                server_id: self.spec.server_id.clone(),
                detail: "session process not running".to_string(),
            });
        };
        let mut bytes = frame.to_vec();
        if bytes.last() != Some(&b'\n') {
            bytes.push(b'\n');
        }
        running
            .input
            .write_all(&bytes)
            .await
            .map_err(|error| RuntimeError::McpSessionFailed {
                workspace_id: self.workspace_id.clone(),
                server_id: self.spec.server_id.clone(),
                reason: format!("write failed: {error}"),
            })?;
        running
            .input
            .flush()
            .await
            .map_err(|error| RuntimeError::McpSessionFailed {
                workspace_id: self.workspace_id.clone(),
                server_id: self.spec.server_id.clone(),
                reason: format!("flush failed: {error}"),
            })?;
        let cancel = self.cancel.clone();

        loop {
            let remaining = deadline.saturating_duration_since(Instant::now());
            if remaining.is_zero() {
                return Err(RuntimeError::McpSessionBusy {
                    workspace_id: self.workspace_id.clone(),
                    server_id: self.spec.server_id.clone(),
                    detail: "response wait exceeded deadline".to_string(),
                });
            }
            while let Some(line) = running.pending_lines.pop_front() {
                if let Some(value) = match_response(&line, request_id.as_ref()) {
                    return Ok(value);
                }
            }
            let event = tokio::select! {
                _ = cancel.cancelled() => {
                    return Err(RuntimeError::McpSessionFailed {
                        workspace_id: self.workspace_id.clone(),
                        server_id: self.spec.server_id.clone(),
                        reason: "request cancelled".to_string(),
                    });
                }
                result = tokio::time::timeout(remaining, running.line_rx.recv()) => result,
            };
            match event {
                Err(_) => {
                    return Err(RuntimeError::McpSessionBusy {
                        workspace_id: self.workspace_id.clone(),
                        server_id: self.spec.server_id.clone(),
                        detail: "response timeout".to_string(),
                    });
                }
                Ok(None) => {
                    return Err(RuntimeError::McpSessionFailed {
                        workspace_id: self.workspace_id.clone(),
                        server_id: self.spec.server_id.clone(),
                        reason: "session stream closed".to_string(),
                    });
                }
                Ok(Some(LineEvent::Closed(reason))) => {
                    return Err(RuntimeError::McpSessionFailed {
                        workspace_id: self.workspace_id.clone(),
                        server_id: self.spec.server_id.clone(),
                        reason: reason.unwrap_or_else(|| "session stream closed".to_string()),
                    });
                }
                Ok(Some(LineEvent::Line(line))) => {
                    if let Some(value) = match_response(&line, request_id.as_ref()) {
                        return Ok(value);
                    }
                    // 无 id 通知 / 非匹配响应：旁路记录，不计入响应（spec §5）。
                    warn!(
                        workspace_id = %self.workspace_id,
                        server_id = %self.spec.server_id,
                        frame = %String::from_utf8_lossy(&line),
                        "mcp session unsolicited frame ignored"
                    );
                }
            }
        }
    }

    /// 终止进程：先关 stdin 等待自然退出，超时后按宿主 PID 杀整棵进程树。
    async fn terminate(&mut self) {
        let Some(mut running) = self.running.take() else {
            return;
        };
        let _ = running.input.shutdown().await;
        if tokio::time::timeout(Duration::from_secs(3), running.child.wait())
            .await
            .is_ok()
        {
            return;
        }
        #[cfg(windows)]
        if let Some(pid) = running.child.id()
            && let Err(error) = crate::process_guard::terminate_process_tree(pid).await
        {
            warn!(
                workspace_id = %self.workspace_id,
                server_id = %self.spec.server_id,
                error = %error,
                "mcp session tree kill failed"
            );
        }
        let _ = running.child.start_kill();
        let _ = tokio::time::timeout(Duration::from_secs(3), running.child.wait()).await;
    }

    async fn capability_ok(&mut self) {
        *self.capability.write().await = Capability::probed_ok();
    }

    fn capability_failed(&self, reason: String) {
        if let Ok(mut capability) = self.capability.try_write() {
            *capability = Capability {
                declared: true,
                probed: Some(false),
                reason: Some(reason),
            };
        }
    }

    async fn set_state(&mut self, state: SessionStateKind, error: Option<String>) {
        let mut snapshot = self.snapshot.write().await;
        if snapshot.state != state || error.is_some() {
            info!(
                workspace_id = %self.workspace_id,
                server_id = %snapshot.server_id,
                from = ?snapshot.state,
                to = ?state,
                reason = error.as_deref().unwrap_or(""),
                "mcp_session_transition"
            );
        }
        snapshot.state = state;
        if let Some(error) = error {
            snapshot.last_error = Some(error);
        } else if state == SessionStateKind::Ready {
            snapshot.last_error = None;
        }
        snapshot.attempt = self.policy.attempt();
        snapshot.since_ms = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_millis() as u64)
            .unwrap_or(snapshot.since_ms);
    }
}

async fn reap_host_child(workspace_id: &str, server_id: &str, mut child: tokio::process::Child) {
    let _ = child.start_kill();
    if tokio::time::timeout(Duration::from_secs(3), child.wait())
        .await
        .is_err()
    {
        warn!(
            workspace_id,
            server_id, "mcp session child did not exit during start-failure cleanup"
        );
    }
}

/// Host/MXC lane reader: newline framing over the child's OS pipes. stderr is
/// logged, never parsed as JSON-RPC.
async fn host_reader_task(
    stdout: tokio::process::ChildStdout,
    stderr: tokio::process::ChildStderr,
    tx: mpsc::UnboundedSender<LineEvent>,
) {
    tokio::spawn(async move {
        let mut lines = BufReader::new(stderr).lines();
        while let Ok(Some(line)) = lines.next_line().await {
            warn!(
                frame = %crate::log_redact::redact_text(&line),
                "mcp session stderr"
            );
        }
    });
    let mut lines = BufReader::new(stdout).lines();
    loop {
        match lines.next_line().await {
            Ok(Some(line)) => {
                if line.len() > MAX_FRAME_BYTES {
                    let _ = tx.send(LineEvent::Closed(Some(format!(
                        "frame exceeds {MAX_FRAME_BYTES} bytes"
                    ))));
                    return;
                }
                if tx.send(LineEvent::Line(line.into_bytes())).is_err() {
                    return;
                }
            }
            Ok(None) => {
                let _ = tx.send(LineEvent::Closed(None));
                return;
            }
            Err(error) => {
                let _ = tx.send(LineEvent::Closed(Some(format!("stream error: {error}"))));
                return;
            }
        }
    }
}

/// 响应配对：仅当帧含 `id` 且与请求 id 一致时视为响应；无 id（通知）不计数。
pub fn match_response(line: &[u8], request_id: Option<&Value>) -> Option<Value> {
    let value = serde_json::from_slice::<Value>(line).ok()?;
    let response_id = value.get("id")?;
    if request_id.is_some_and(|id| id != response_id) {
        return None;
    }
    Some(value)
}

/// Host MCP children get the OS discovery keys they need, never the Runtime's
/// API tokens or provider credentials. CP-owned execution modes remain the
/// authority for network/egress policy.
fn mcp_host_env() -> HashMap<String, String> {
    mcp_host_env_from(std::env::vars_os())
}

fn mcp_host_env_from<I>(vars: I) -> HashMap<String, String>
where
    I: IntoIterator<Item = (std::ffi::OsString, std::ffi::OsString)>,
{
    const MCP_EXTRA_KEYS: &[&str] = &[
        "USERPROFILE",
        "APPDATA",
        "LOCALAPPDATA",
        "PROGRAMDATA",
        "PROGRAMFILES",
        "PROGRAMFILES(X86)",
        "PROGRAMW6432",
        "NUMBER_OF_PROCESSORS",
        "PROCESSOR_ARCHITECTURE",
        "PROCESSOR_IDENTIFIER",
    ];
    let mut env = HashMap::new();
    for (key, value) in vars {
        let Some(name) = key.to_str() else {
            continue;
        };
        let upper = name.to_ascii_uppercase();
        if !INHERITED_ENV_KEYS.contains(&upper.as_str())
            && !MCP_EXTRA_KEYS.contains(&upper.as_str())
        {
            continue;
        }
        let Some(text) = value.to_str() else {
            continue;
        };
        env.insert(upper, text.to_string());
    }
    env
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn restart_policy_backoff_then_cooldown_half_open() {
        let mut policy = RestartPolicy::new();
        assert_eq!(policy.attempt(), 0);
        assert_eq!(
            policy.on_failure(),
            PolicyOutcome::RetryIn(Duration::from_secs(1))
        );
        assert_eq!(
            policy.on_failure(),
            PolicyOutcome::RetryIn(Duration::from_secs(5))
        );
        assert_eq!(
            policy.on_failure(),
            PolicyOutcome::RetryIn(Duration::from_secs(15))
        );
        assert_eq!(policy.on_failure(), PolicyOutcome::Exhausted);
        assert_eq!(policy.attempt(), 4, "budget exhausted after 4 failures");
        assert!(!policy.cooldown_elapsed());
        policy.reset_for_half_open();
        assert_eq!(policy.attempt(), 0);
        assert!(policy.cooldown_elapsed());
        policy.on_success();
        assert_eq!(policy.attempt(), 0);
    }

    #[test]
    fn split_lines_handles_partial_and_batched_frames() {
        let mut buf = b"{\"id\":1}\n{\"id\":2}".to_vec();
        let lines = split_complete_lines(&mut buf);
        assert_eq!(lines, vec![b"{\"id\":1}".to_vec()]);
        assert_eq!(buf, b"{\"id\":2}".to_vec());
        buf.extend_from_slice(b"}\n");
        let lines = split_complete_lines(&mut buf);
        assert_eq!(lines, vec![b"{\"id\":2}}".to_vec()]);
        assert!(buf.is_empty());
    }

    #[test]
    fn lane_selector_host_and_mxc_are_host_lanes() {
        assert_eq!(
            McpExecutionLane::from_execution_mode("windows-host"),
            McpExecutionLane::Host
        );
        assert_eq!(
            McpExecutionLane::from_execution_mode("windows-mxc"),
            McpExecutionLane::Mxc
        );
        assert!(McpExecutionLane::from_execution_mode("windows-host").is_host());
        assert!(McpExecutionLane::from_execution_mode("windows-mxc").is_host());
    }

    #[test]
    fn host_mcp_env_keeps_os_keys_and_drops_runtime_secrets() {
        let env = mcp_host_env_from([
            ("Path".into(), "C:\\Windows\\System32".into()),
            ("USERPROFILE".into(), "C:\\Users\\test".into()),
            ("XIHE_CP_API_TOKEN".into(), "cp-secret".into()),
            ("OPENAI_API_KEY".into(), "provider-secret".into()),
        ]);
        assert_eq!(
            env.get("PATH").map(String::as_str),
            Some("C:\\Windows\\System32")
        );
        assert_eq!(
            env.get("USERPROFILE").map(String::as_str),
            Some("C:\\Users\\test")
        );
        assert!(!env.keys().any(|key| key.contains("TOKEN")));
        assert!(!env.keys().any(|key| key.contains("API_KEY")));
    }

    #[test]
    fn lane_selector_docker_is_frozen_and_unknown_is_unsupported() {
        assert_eq!(
            McpExecutionLane::from_execution_mode("docker"),
            McpExecutionLane::DockerFrozen
        );
        for mode in ["", "windows-sandbox", "mxc"] {
            let lane = McpExecutionLane::from_execution_mode(mode);
            assert_eq!(lane, McpExecutionLane::Unsupported, "mode={mode}");
            assert!(!lane.is_host(), "mode={mode} must not fall back to host");
            assert_eq!(lane.code(), "unsupported");
        }
        assert_eq!(
            McpExecutionLane::from_execution_mode("docker").unsupported_reason(),
            Some("UNSUPPORTED: Docker is frozen for stdio MCP; no host fallback".to_string())
        );
    }

    #[test]
    fn match_response_requires_matching_id() {
        let request_id = serde_json::json!(7);
        let response = serde_json::json!({"jsonrpc":"2.0","id":7,"result":{"ok":true}});
        let line = serde_json::to_vec(&response).unwrap();
        assert!(match_response(&line, Some(&request_id)).is_some());
        // 通知（无 id）不计入响应。
        let notification =
            serde_json::json!({"jsonrpc":"2.0","method":"notifications/tools/list_changed"});
        let line = serde_json::to_vec(&notification).unwrap();
        assert!(match_response(&line, Some(&request_id)).is_none());
        // 不匹配的 id 不计入响应。
        let other = serde_json::json!({"jsonrpc":"2.0","id":8,"result":{}});
        let line = serde_json::to_vec(&other).unwrap();
        assert!(match_response(&line, Some(&request_id)).is_none());
    }
}
