use super::*;

/// How a registered execution ended: a cancel request uses the
/// reported value to tell "terminated for sure" from "gave up waiting".
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ExecutionEnd {
    /// The execution finished on its own before (or despite) the cancel.
    Completed,
    /// Abort sequence ran; `confirmed` is true when the container answered.
    Cancelled { confirmed: bool },
}

pub(crate) struct InFlightEntry {
    pub(crate) workspace_id: String,
    pub(crate) container: String,
    pub(crate) exec_id: Option<String>,
    pub(crate) token: CancellationToken,
    pub(crate) outcome: tokio::sync::watch::Sender<Option<ExecutionEnd>>,
    /// 未确认终止的条目保留在注册表，供追偿重试；上限后放弃。
    pub(crate) retain_unconfirmed: bool,
    pub(crate) retry_attempts: u32,
    /// CP 在 gate 分配的 invocation id（迟到终止新 target）；可空。
    pub(crate) invocation_id: Option<String>,
}

/// A confirmed late termination that CP can correlate to a durable MCP invocation.
#[derive(Debug, Clone)]
pub struct LateTermination {
    pub tool_call_id: String,
    pub workspace_id: String,
    pub confirmed: bool,
    /// CP-assigned MCP invocation that owns the durable execution record.
    pub invocation_id: String,
}

/// 追偿重试上限：超过后放弃并告警（交由容器生命周期兜底）。
pub(crate) const LATE_RETRY_MAX_ATTEMPTS: u32 = 5;

/// Handles returned when an execution registers itself.
pub struct ExecutionRegistration {
    pub token: CancellationToken,
    pub outcome: tokio::sync::watch::Sender<Option<ExecutionEnd>>,
}

/// Host-side registry of executions that are still running, keyed by the
/// canonical `toolCallId` shared with CP and Runtime.
///
/// A cancel request looks the execution up by that key **within its workspace**
/// (no cross-workspace termination) and triggers its [`CancellationToken`]; the
/// abort sequence then reports back through the watch channel.
#[derive(Default)]
pub struct InFlightExecutions {
    pub(crate) inner: StdMutex<HashMap<String, InFlightEntry>>,
}

impl InFlightExecutions {
    pub fn new() -> Self {
        Self::default()
    }

    /// Registers a running execution with the CP-assigned invocation id, carried
    /// into the late-termination report so CP can resolve the new target.
    pub fn register_with_invocation(
        &self,
        workspace_id: &str,
        tool_call_id: &str,
        invocation_id: Option<String>,
    ) -> ExecutionRegistration {
        let token = CancellationToken::new();
        let (outcome, _rx) = tokio::sync::watch::channel(None);
        let mut map = self.inner.lock().expect("in-flight registry poisoned");
        // A second registration for the same item replaces the previous token;
        // the old execution then becomes unaddressable, which is logged by the
        // caller rather than silently ignored.
        if let Some(previous) = map.insert(
            tool_call_id.to_string(),
            InFlightEntry {
                workspace_id: workspace_id.to_string(),
                container: String::new(),
                exec_id: None,
                token: token.clone(),
                outcome: outcome.clone(),
                retain_unconfirmed: false,
                retry_attempts: 0,
                invocation_id,
            },
        ) {
            previous.token.cancel();
        }
        ExecutionRegistration { token, outcome }
    }

    /// 登记 exec 句柄（create/start exec 成功后），供追偿检查。
    pub fn attach_exec(&self, tool_call_id: &str, container: &str, exec_id: &str) {
        let mut map = self.inner.lock().expect("in-flight registry poisoned");
        if let Some(entry) = map.get_mut(tool_call_id) {
            entry.container = container.to_string();
            entry.exec_id = Some(exec_id.to_string());
        }
    }

    /// 终止未确认时保留条目（不注销），等待追偿重试。
    pub fn retain_for_retry(&self, tool_call_id: &str) {
        let mut map = self.inner.lock().expect("in-flight registry poisoned");
        if let Some(entry) = map.get_mut(tool_call_id) {
            entry.retain_unconfirmed = true;
        }
    }

    /// Removes an execution once it has finished (any exit path). Unconfirmed
    /// terminations are retained for the late-retry loop instead.
    pub fn unregister(&self, tool_call_id: &str) {
        let mut map = self.inner.lock().expect("in-flight registry poisoned");
        if map
            .get(tool_call_id)
            .is_some_and(|entry| entry.retain_unconfirmed)
        {
            return;
        }
        map.remove(tool_call_id);
    }

    /// Requests termination inside `workspace_id`; `None` when nothing is in
    /// flight for that item in that workspace (callers map this to 404).
    /// Idempotent: repeated requests keep the token cancelled.
    pub fn request_termination(
        &self,
        workspace_id: &str,
        tool_call_id: &str,
    ) -> Option<tokio::sync::watch::Receiver<Option<ExecutionEnd>>> {
        let map = self.inner.lock().expect("in-flight registry poisoned");
        match map.get(tool_call_id) {
            Some(entry) if entry.workspace_id == workspace_id => {
                entry.token.cancel();
                Some(entry.outcome.subscribe())
            }
            _ => None,
        }
    }

    /// 模式切换时取消该 Workspace 仍在飞的全部一次性执行。
    /// 返回实际取消的条目数；幂等（重复调用返回 0）。
    pub fn cancel_workspace(&self, workspace_id: &str) -> usize {
        let map = self.inner.lock().expect("in-flight registry poisoned");
        let mut cancelled = 0;
        for entry in map.values() {
            if entry.workspace_id == workspace_id && !entry.token.is_cancelled() {
                entry.token.cancel();
                cancelled += 1;
            }
        }
        cancelled
    }

    pub fn len(&self) -> usize {
        self.inner
            .lock()
            .expect("in-flight registry poisoned")
            .len()
    }

    pub fn is_empty(&self) -> bool {
        self.len() == 0
    }

    /// Executions currently registered for one workspace (cancel-retained entries
    /// included). A pure registry read: no container probe, so counting can never
    /// resurrect a stopped sandbox.
    #[cfg(test)]
    pub fn count_for_workspace(&self, workspace_id: &str) -> usize {
        self.inner
            .lock()
            .expect("in-flight registry poisoned")
            .values()
            .filter(|entry| entry.workspace_id == workspace_id)
            .count()
    }

    /// 注册条目携带的 invocation id（迟到终止新 target 的来源）。
    /// 纯读取，不做容器探测。
    #[cfg(test)]
    pub fn invocation_id_for(&self, tool_call_id: &str) -> Option<String> {
        self.inner
            .lock()
            .expect("in-flight registry poisoned")
            .get(tool_call_id)
            .and_then(|entry| entry.invocation_id.clone())
    }

    /// 对未确认终止的保留条目做追偿——通过
    /// `inspect_exec` 判定原执行是否仍在运行：
    ///   * 已结束（或 exec 已消失）→ 视为迟到终止成功，回调 CP；
    ///   * 仍运行 → 计数重试；超过上限则放弃并告警（交由容器生命周期兜底）。
    pub async fn retry_unconfirmed(&self, docker: &Docker) -> Vec<LateTermination> {
        let candidates: Vec<(String, String, String, u32, Option<String>)> = {
            let map = self.inner.lock().expect("in-flight registry poisoned");
            map.iter()
                .filter(|(_, entry)| entry.retain_unconfirmed)
                .filter_map(|(tool_call_id, entry)| {
                    entry.exec_id.as_ref().map(|exec_id| {
                        (
                            tool_call_id.clone(),
                            entry.workspace_id.clone(),
                            exec_id.clone(),
                            entry.retry_attempts,
                            entry.invocation_id.clone(),
                        )
                    })
                })
                .collect()
        };
        let mut late = Vec::new();
        for (tool_call_id, workspace_id, exec_id, attempts, invocation_id) in candidates {
            let still_running = match docker.inspect_exec(&exec_id).await {
                Ok(info) => info.running.unwrap_or(false),
                Err(error) => {
                    tracing::debug!(
                        tool_call_id = %tool_call_id,
                        error = %error,
                        "late-termination: exec no longer inspectable, treating as finished"
                    );
                    false
                }
            };
            if still_running {
                let exhausted = {
                    let mut map = self.inner.lock().expect("in-flight registry poisoned");
                    match map.get_mut(&tool_call_id) {
                        Some(entry) => {
                            entry.retry_attempts = attempts + 1;
                            entry.retry_attempts >= LATE_RETRY_MAX_ATTEMPTS
                        }
                        None => false,
                    }
                };
                if exhausted {
                    tracing::warn!(
                        tool_call_id = %tool_call_id,
                        attempts = attempts + 1,
                        "late-termination retries exhausted; leaving termination to container lifecycle"
                    );
                    self.inner
                        .lock()
                        .expect("in-flight registry poisoned")
                        .remove(&tool_call_id);
                }
                continue;
            }
            if let Some(entry) = self
                .inner
                .lock()
                .expect("in-flight registry poisoned")
                .remove(&tool_call_id)
            {
                let _ = entry
                    .outcome
                    .send(Some(ExecutionEnd::Cancelled { confirmed: true }));
            }
            match invocation_id {
                Some(invocation_id) => {
                    tracing::info!(tool_call_id = %tool_call_id,
                        "late-termination confirmed after unconfirmed cancel");
                    late.push(LateTermination {
                        tool_call_id,
                        workspace_id,
                        confirmed: true,
                        invocation_id,
                    });
                }
                None => tracing::warn!(tool_call_id = %tool_call_id,
                    "late termination confirmed without an MCP invocation; no callback target exists"),
            }
        }
        late
    }
}

/// Removes the in-flight entry on every exit path of an execution.
pub(crate) struct InFlightGuard {
    pub(crate) registry: Arc<InFlightExecutions>,
    pub(crate) tool_call_id: String,
}
