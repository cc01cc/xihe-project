use super::*;

#[derive(Clone, Debug)]
pub(crate) struct WorkspaceEventEndpoint {
    pub(crate) base_url: String,
    pub(crate) token: String,
}

impl WorkspaceEventEndpoint {
    pub(crate) fn from_env() -> Self {
        Self {
            base_url: std::env::var("XIHE_CP_URL")
                .unwrap_or_else(|_| "http://127.0.0.1:12631".to_string())
                .trim_end_matches('/')
                .to_string(),
            token: xihe_runtime::runtime_auth::service_token().unwrap_or_default(),
        }
    }
}

#[derive(Clone, Debug, Deserialize, Eq, PartialEq, Serialize)]
pub(crate) struct SpooledWorkspaceEvent {
    pub(crate) source_event_id: String,
    pub(crate) workspace_id: String,
    pub(crate) root_id: String,
    pub(crate) path: String,
    pub(crate) change_type: String,
}

#[derive(Debug)]
pub(crate) struct RetryState {
    pub(crate) attempts: u32,
    pub(crate) next_attempt_at: Instant,
}

#[derive(Debug)]
pub(crate) struct WorkspaceEventSpool {
    pub(crate) root: PathBuf,
    pub(crate) capacity: usize,
    pub(crate) file_gate: AsyncMutex<()>,
    pub(crate) retries: AsyncMutex<HashMap<String, RetryState>>,
}

#[derive(Debug, Eq, PartialEq)]
pub(crate) enum WorkspaceEventSpoolError {
    Overflow,
    Io(String),
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(crate) enum EventDelivery {
    Accepted,
    Retry,
    DeadLetter(u16),
}

impl WorkspaceEventSpool {
    pub(crate) fn new(root: PathBuf, capacity: usize) -> Self {
        Self {
            root,
            capacity: capacity.max(1),
            file_gate: AsyncMutex::new(()),
            retries: AsyncMutex::new(HashMap::new()),
        }
    }
    pub(crate) async fn enqueue(
        &self,
        workspace_id: &str,
        root_id: &str,
        path: &str,
        change_type: &str,
    ) -> Result<SpooledWorkspaceEvent, WorkspaceEventSpoolError> {
        let _guard = self.file_gate.lock().await;
        tokio::fs::create_dir_all(&self.root)
            .await
            .map_err(|error| WorkspaceEventSpoolError::Io(error.to_string()))?;
        if self.pending_file_count_unlocked().await? >= self.capacity {
            return Err(WorkspaceEventSpoolError::Overflow);
        }
        let event = SpooledWorkspaceEvent {
            source_event_id: uuid::Uuid::new_v4().to_string(),
            workspace_id: workspace_id.to_string(),
            root_id: root_id.to_string(),
            path: path.to_string(),
            change_type: change_type.to_string(),
        };
        self.write_unlocked(&event).await?;
        Ok(event)
    }
    pub(crate) async fn pending(&self) -> Result<Vec<SpooledWorkspaceEvent>, String> {
        let _guard = self.file_gate.lock().await;
        self.read_pending_unlocked()
            .await
            .map_err(|error| match error {
                WorkspaceEventSpoolError::Overflow => "spool overflow".to_string(),
                WorkspaceEventSpoolError::Io(detail) => detail,
            })
    }

    pub(crate) async fn due(&self) -> Result<Vec<SpooledWorkspaceEvent>, String> {
        let pending = self.pending().await?;
        let now = Instant::now();
        let retries = self.retries.lock().await;
        Ok(pending
            .into_iter()
            .filter(|event| {
                retries
                    .get(&event.source_event_id)
                    .map(|retry| retry.next_attempt_at <= now)
                    .unwrap_or(true)
            })
            .collect())
    }

    pub(crate) async fn remove(&self, source_event_id: &str) {
        let _guard = self.file_gate.lock().await;
        let path = self.path_for(source_event_id);
        if let Err(error) = tokio::fs::remove_file(&path).await
            && error.kind() != std::io::ErrorKind::NotFound
        {
            warn!(
                "workspace event spool remove failed sourceEventId={} errorCode=SPOOL_REMOVE_FAILED",
                source_event_id
            );
        }
        drop(_guard);
        self.retries.lock().await.remove(source_event_id);
    }

    pub(crate) async fn mark_retry(&self, source_event_id: &str) {
        let mut retries = self.retries.lock().await;
        let attempts = retries
            .get(source_event_id)
            .map(|retry| retry.attempts.saturating_add(1))
            .unwrap_or(1);
        retries.insert(
            source_event_id.to_string(),
            RetryState {
                attempts,
                next_attempt_at: Instant::now() + retry_delay(attempts),
            },
        );
    }

    pub(crate) async fn read_pending_unlocked(
        &self,
    ) -> Result<Vec<SpooledWorkspaceEvent>, WorkspaceEventSpoolError> {
        let mut entries = match tokio::fs::read_dir(&self.root).await {
            Ok(entries) => entries,
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(Vec::new()),
            Err(error) => return Err(WorkspaceEventSpoolError::Io(error.to_string())),
        };
        let mut pending = Vec::new();
        while let Some(entry) = entries
            .next_entry()
            .await
            .map_err(|error| WorkspaceEventSpoolError::Io(error.to_string()))?
        {
            let path = entry.path();
            if path.extension().and_then(|value| value.to_str()) != Some("json") {
                continue;
            }
            let bytes = match tokio::fs::read(&path).await {
                Ok(bytes) => bytes,
                Err(error) => {
                    warn!(
                        "workspace event spool read failed file={} errorCode=SPOOL_READ_FAILED",
                        path.file_name()
                            .and_then(|value| value.to_str())
                            .unwrap_or("unknown")
                    );
                    if error.kind() == std::io::ErrorKind::NotFound {
                        continue;
                    }
                    return Err(WorkspaceEventSpoolError::Io(error.to_string()));
                }
            };
            match serde_json::from_slice::<SpooledWorkspaceEvent>(&bytes) {
                Ok(event) if uuid::Uuid::parse_str(&event.source_event_id).is_ok() => {
                    pending.push(event);
                }
                Ok(_) => warn!(
                    "workspace event spool ignored invalid identity file={}",
                    path.file_name()
                        .and_then(|value| value.to_str())
                        .unwrap_or("unknown")
                ),
                Err(_) => warn!(
                    "workspace event spool ignored invalid JSON file={}",
                    path.file_name()
                        .and_then(|value| value.to_str())
                        .unwrap_or("unknown")
                ),
            }
        }
        pending.sort_by(|left, right| left.source_event_id.cmp(&right.source_event_id));
        Ok(pending)
    }

    pub(crate) async fn pending_file_count_unlocked(
        &self,
    ) -> Result<usize, WorkspaceEventSpoolError> {
        let mut entries = match tokio::fs::read_dir(&self.root).await {
            Ok(entries) => entries,
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(0),
            Err(error) => return Err(WorkspaceEventSpoolError::Io(error.to_string())),
        };
        let mut count = 0;
        while let Some(entry) = entries
            .next_entry()
            .await
            .map_err(|error| WorkspaceEventSpoolError::Io(error.to_string()))?
        {
            if entry.path().extension().and_then(|value| value.to_str()) == Some("json") {
                count += 1;
            }
        }
        Ok(count)
    }

    pub(crate) async fn write_unlocked(
        &self,
        event: &SpooledWorkspaceEvent,
    ) -> Result<(), WorkspaceEventSpoolError> {
        let path = self.path_for(&event.source_event_id);
        let temporary = self.root.join(format!(".{}.tmp", event.source_event_id));
        let bytes = serde_json::to_vec(event)
            .map_err(|error| WorkspaceEventSpoolError::Io(error.to_string()))?;
        let write_result = async {
            let mut file = tokio::fs::File::create(&temporary).await?;
            file.write_all(&bytes).await?;
            file.sync_all().await?;
            drop(file);
            tokio::fs::rename(&temporary, &path).await
        }
        .await;
        if let Err(error) = write_result {
            let _ = tokio::fs::remove_file(&temporary).await;
            return Err(WorkspaceEventSpoolError::Io(error.to_string()));
        }
        Ok(())
    }

    pub(crate) fn path_for(&self, source_event_id: &str) -> PathBuf {
        self.root.join(format!("{source_event_id}.json"))
    }
}
