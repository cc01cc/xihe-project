use super::*;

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

pub(crate) enum Command {
    Request {
        frame: Vec<u8>,
        deadline: Instant,
        respond: oneshot::Sender<Result<Value>>,
    },
    Shutdown,
}

#[derive(Clone)]
pub(crate) struct SessionHandle {
    pub(crate) tx: mpsc::UnboundedSender<Command>,
    pub(crate) snapshot: Arc<RwLock<SessionSnapshot>>,
    pub(crate) cancel: CancellationToken,
    pub(crate) done: watch::Receiver<bool>,
    pub(crate) spec_hash: String,
    /// A session is bound to one lane; switching lanes must rebuild, not reuse.
    pub(crate) lane: McpExecutionLane,
}

pub(crate) struct CancelOnDrop {
    pub(crate) token: CancellationToken,
    pub(crate) armed: bool,
}

impl CancelOnDrop {
    pub(crate) fn disarm(&mut self) {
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

pub(crate) async fn wait_done(handle: &SessionHandle) {
    let mut done = handle.done.clone();
    if !*done.borrow() {
        let _ = done.wait_for(|finished| *finished).await;
    }
}

/// 宿主侧会话管理器：`(workspace, serverId)` 一条会话，多调用者共享。
pub struct McpSessionManager {
    pub(crate) sessions: RwLock<HashMap<(String, String), SessionHandle>>,
    /// CP 期望配置（reconcile 写入；调用路径在缓存未命中时惰性补齐）。
    pub(crate) specs: RwLock<HashMap<(String, String), StdioServerSpec>>,
    pub(crate) capability: Arc<RwLock<Capability>>,
}

#[derive(Debug)]
pub(crate) enum LineEvent {
    Line(Vec<u8>),
    Closed(Option<String>),
}

pub(crate) struct HostRunning {
    pub(crate) child: tokio::process::Child,
    pub(crate) input: tokio::process::ChildStdin,
    pub(crate) line_rx: mpsc::UnboundedReceiver<LineEvent>,
    pub(crate) pending_lines: VecDeque<Vec<u8>>,
}

pub(crate) enum StartProcessFailure {
    ExecutableNotFound { command: String },
    Other(String),
}

pub(crate) struct SessionDriver {
    pub(crate) lane: McpExecutionLane,
    /// Host/MXC cwd: the materialized workspace root.
    pub(crate) workspace_path: PathBuf,
    pub(crate) workspace_id: String,
    pub(crate) spec: StdioServerSpec,
    pub(crate) cmd_rx: mpsc::UnboundedReceiver<Command>,
    pub(crate) snapshot: Arc<RwLock<SessionSnapshot>>,
    pub(crate) capability: Arc<RwLock<Capability>>,
    pub(crate) cancel: CancellationToken,
    pub(crate) done: watch::Sender<bool>,
    pub(crate) policy: RestartPolicy,
    pub(crate) running: Option<HostRunning>,
}
