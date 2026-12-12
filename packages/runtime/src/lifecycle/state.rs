use super::*;

/// Canonical lifecycle states.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum LifecycleState {
    Creating,
    Ready,
    Paused,
    Stopped,
    Failed,
    Destroying,
}

impl LifecycleState {
    pub fn as_str(&self) -> &'static str {
        match self {
            Self::Creating => "creating",
            Self::Ready => "ready",
            Self::Paused => "paused",
            Self::Stopped => "stopped",
            Self::Failed => "failed",
            Self::Destroying => "destroying",
        }
    }

    /// Legal transitions only. Anything else is rejected loudly.
    pub(crate) fn allows(&self, to: Self) -> bool {
        use LifecycleState::*;
        matches!(
            (self, to),
            (Creating, Ready)
                | (Creating, Failed)
                | (Creating, Destroying)
                | (Ready, Paused)
                | (Ready, Stopped)
                | (Ready, Failed)
                | (Ready, Destroying)
                | (Paused, Ready)
                | (Paused, Stopped)
                | (Paused, Failed)
                | (Paused, Destroying)
                | (Stopped, Ready)
                | (Stopped, Failed)
                | (Stopped, Destroying)
                | (Failed, Ready)
                | (Failed, Stopped)
                | (Failed, Destroying)
                | (Destroying, Failed)
                | (Destroying, Destroying) // destroy is idempotent while in flight
        )
    }
}

/// Single in-process gate shared by Workspace materialization and explicit
/// deletion. Each Workspace has one async mutex; it has no TTL or persistence.
#[derive(Debug, Default)]
pub struct WorkspaceOperationLock {
    pub(crate) locks: StdMutex<HashMap<String, Arc<Mutex<()>>>>,
}

/// Owned guard identifies the Workspace whose operation is serialized.
pub struct WorkspaceOperationGuard {
    pub(crate) workspace_id: String,
    pub(crate) _guard: OwnedMutexGuard<()>,
}

impl WorkspaceOperationGuard {
    pub fn workspace_id(&self) -> &str {
        &self.workspace_id
    }
}

impl WorkspaceOperationLock {
    pub fn new() -> Self {
        Self::default()
    }

    pub(crate) fn lock_for(&self, ws_id: &str) -> Arc<Mutex<()>> {
        let mut locks = self.locks.lock().unwrap_or_else(PoisonError::into_inner);
        locks
            .entry(ws_id.to_string())
            .or_insert_with(|| Arc::new(Mutex::new(())))
            .clone()
    }

    /// Serialize a materialization operation with other workspace operations.
    pub async fn lock(&self, ws_id: &str) -> WorkspaceOperationGuard {
        WorkspaceOperationGuard {
            workspace_id: ws_id.to_string(),
            _guard: self.lock_for(ws_id).lock_owned().await,
        }
    }

    /// Explicit deletion is best-effort and must not wait past the CP callback
    /// window when another workspace operation is still in flight.
    pub fn try_lock(&self, ws_id: &str) -> Result<WorkspaceOperationGuard, RuntimeError> {
        self.lock_for(ws_id)
            .try_lock_owned()
            .map(|guard| WorkspaceOperationGuard {
                workspace_id: ws_id.to_string(),
                _guard: guard,
            })
            .map_err(|_| RuntimeError::WorkspaceBusy {
                workspace_id: ws_id.to_string(),
            })
    }
}

/// Single authoritative write path. Owns all registry state mutations.
pub struct Lifecycle {
    pub(crate) registry: Arc<WorkspaceRegistry>,
    pub(crate) operation_lock: Arc<WorkspaceOperationLock>,
    /// Serializes registry state writes; the operation lock separately spans
    /// per-Workspace materialization and explicit deletion.
    pub(crate) transitions: Mutex<()>,
}
