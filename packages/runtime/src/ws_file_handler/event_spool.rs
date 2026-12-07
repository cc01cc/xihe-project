//! Workspace-event spool and delivery split out of `ws_file_handler.rs`.

use std::collections::HashMap;
use std::path::{Path as FsPath, PathBuf};
use std::sync::{Arc, OnceLock};
use std::time::{Duration, Instant};

use percent_encoding::{AsciiSet, CONTROLS, utf8_percent_encode};
use serde::{Deserialize, Serialize};
use tokio::io::AsyncWriteExt;
use tokio::sync::Mutex as AsyncMutex;
use tracing::warn;
use xihe_runtime::event_keys::{FILE_CHANGED, SNAPSHOT_REQUIRED};

static EVENT_CLIENT: OnceLock<reqwest::Client> = OnceLock::new();
static WORKSPACE_EVENT_SPOOL: OnceLock<Arc<WorkspaceEventSpool>> = OnceLock::new();
static WORKSPACE_EVENT_RETRY_STARTED: OnceLock<()> = OnceLock::new();
const WORKSPACE_EVENT_SPOOL_DEFAULT_CAPACITY: usize = 1024;
const WORKSPACE_EVENT_RETRY_INTERVAL: Duration = Duration::from_secs(1);
const WORKSPACE_EVENT_RETRY_MAX: Duration = Duration::from_secs(30);
const PATH_SEGMENT_ENCODE_SET: &AsciiSet = &CONTROLS
    .add(b' ')
    .add(b'"')
    .add(b'#')
    .add(b'%')
    .add(b'/')
    .add(b'?')
    .add(b'\\');

#[derive(Clone, Debug)]
pub(super) struct WorkspaceEventEndpoint {
    pub(super) base_url: String,
    pub(super) token: String,
}

impl WorkspaceEventEndpoint {
    fn from_env() -> Self {
        Self {
            base_url: std::env::var("XIHE_CP_URL")
                .unwrap_or_else(|_| "http://127.0.0.1:12631".to_string())
                .trim_end_matches('/')
                .to_string(),
            token: std::env::var("XIHE_CP_API_TOKEN")
                .unwrap_or_else(|_| "dev-token-not-secure".to_string()),
        }
    }
}

#[derive(Clone, Debug, Deserialize, Eq, PartialEq, Serialize)]
pub(super) struct SpooledWorkspaceEvent {
    pub(super) source_event_id: String,
    pub(super) workspace_id: String,
    pub(super) root_id: String,
    pub(super) path: String,
    pub(super) change_type: String,
}

#[derive(Debug)]
pub(super) struct RetryState {
    attempts: u32,
    next_attempt_at: Instant,
}

#[derive(Debug)]
pub(crate) struct WorkspaceEventSpool {
    root: PathBuf,
    capacity: usize,
    file_gate: AsyncMutex<()>,
    retries: AsyncMutex<HashMap<String, RetryState>>,
}

#[derive(Debug, Eq, PartialEq)]
pub(crate) enum WorkspaceEventSpoolError {
    Overflow,
    Io(String),
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(super) enum EventDelivery {
    Accepted,
    Retry,
    DeadLetter(u16),
}

impl WorkspaceEventSpool {
    pub(super) fn new(root: PathBuf, capacity: usize) -> Self {
        Self {
            root,
            capacity: capacity.max(1),
            file_gate: AsyncMutex::new(()),
            retries: AsyncMutex::new(HashMap::new()),
        }
    }

    pub(super) async fn enqueue(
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

    pub(super) async fn pending(&self) -> Result<Vec<SpooledWorkspaceEvent>, String> {
        let _guard = self.file_gate.lock().await;
        self.read_pending_unlocked()
            .await
            .map_err(|error| match error {
                WorkspaceEventSpoolError::Overflow => "spool overflow".to_string(),
                WorkspaceEventSpoolError::Io(detail) => detail,
            })
    }

    async fn due(&self) -> Result<Vec<SpooledWorkspaceEvent>, String> {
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

    async fn remove(&self, source_event_id: &str) {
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

    async fn mark_retry(&self, source_event_id: &str) {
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

    async fn read_pending_unlocked(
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

    async fn pending_file_count_unlocked(&self) -> Result<usize, WorkspaceEventSpoolError> {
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

    async fn write_unlocked(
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

    fn path_for(&self, source_event_id: &str) -> PathBuf {
        self.root.join(format!("{source_event_id}.json"))
    }
}

fn retry_delay(attempts: u32) -> Duration {
    let multiplier = 1u64 << attempts.min(6);
    Duration::from_millis((250 * multiplier).min(WORKSPACE_EVENT_RETRY_MAX.as_millis() as u64))
}

fn workspace_event_spool() -> Arc<WorkspaceEventSpool> {
    WORKSPACE_EVENT_SPOOL
        .get_or_init(|| {
            let capacity = std::env::var("XIHE_WORKSPACE_EVENT_SPOOL_CAPACITY")
                .ok()
                .and_then(|value| value.parse::<usize>().ok())
                .unwrap_or(WORKSPACE_EVENT_SPOOL_DEFAULT_CAPACITY);
            Arc::new(WorkspaceEventSpool::new(
                xihe_runtime::device::resolve_state_dir().join("workspace-event-spool"),
                capacity,
            ))
        })
        .clone()
}

pub(crate) async fn start_workspace_event_spool() {
    let spool = workspace_event_spool();
    if WORKSPACE_EVENT_RETRY_STARTED.set(()).is_ok() {
        let endpoint = WorkspaceEventEndpoint::from_env();
        tokio::spawn(async move {
            let mut ticker = tokio::time::interval(WORKSPACE_EVENT_RETRY_INTERVAL);
            ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
            loop {
                ticker.tick().await;
                match spool.due().await {
                    Ok(events) => {
                        for event in events {
                            deliver_spooled_event(&spool, &endpoint, &event).await;
                        }
                    }
                    Err(error) => warn!(
                        "workspace event spool scan failed errorCode=SPOOL_SCAN_FAILED reason={}",
                        error
                    ),
                }
            }
        });
    }
}

/// Best-effort Runtime -> CP notification. File operations stay successful
/// when the event surface is unavailable; UI will recover through snapshot
/// refresh after reconnect or a sequence gap.
///
/// `root_id` is the declared root that owns this path. A blank id is dropped;
/// the event surface never substitutes the workspace id.
pub(crate) async fn report_workspace_event(
    workspace_id: &str,
    root_id: &str,
    path: &str,
    change_type: &str,
) {
    let root_id = root_id.trim();
    if root_id.is_empty() {
        warn!(
            "workspace event skipped due to missing root attribution workspaceId={} errorCode=ROOT_ID_REQUIRED",
            workspace_id
        );
        return;
    }
    let endpoint = WorkspaceEventEndpoint::from_env();
    let spool = workspace_event_spool();
    report_workspace_event_with(&spool, &endpoint, workspace_id, root_id, path, change_type).await;
}

pub(super) async fn report_workspace_event_with(
    spool: &WorkspaceEventSpool,
    endpoint: &WorkspaceEventEndpoint,
    workspace_id: &str,
    root_id: &str,
    path: &str,
    change_type: &str,
) {
    let Some(normalized_path) = normalized_relative_path(path) else {
        warn!(
            "workspace event skipped due to invalid relative path workspaceId={} errorCode=INVALID_WORKSPACE_PATH",
            workspace_id
        );
        return;
    };
    match spool
        .enqueue(workspace_id, root_id, &normalized_path, change_type)
        .await
    {
        Ok(event) => {
            deliver_spooled_event(spool, endpoint, &event).await;
        }
        Err(WorkspaceEventSpoolError::Overflow) => {
            warn!(
                "workspace event spool overflow workspaceId={} errorCode=WORKSPACE_EVENT_SPOOL_OVERFLOW",
                workspace_id
            );
            report_workspace_snapshot_required_with(endpoint, workspace_id).await;
        }
        Err(WorkspaceEventSpoolError::Io(error)) => {
            warn!(
                "workspace event spool write failed workspaceId={} errorCode=WORKSPACE_EVENT_SPOOL_WRITE_FAILED reason={}",
                workspace_id, error
            );
            report_workspace_snapshot_required_with(endpoint, workspace_id).await;
        }
    }
}

fn normalized_relative_path(path: &str) -> Option<String> {
    let normalized = path.replace('\\', "/");
    if normalized.is_empty()
        || normalized.starts_with('/')
        || normalized.contains(':')
        || normalized.split('/').any(|part| part == "..")
    {
        None
    } else {
        Some(normalized)
    }
}

pub(super) async fn deliver_spooled_event(
    spool: &WorkspaceEventSpool,
    endpoint: &WorkspaceEventEndpoint,
    event: &SpooledWorkspaceEvent,
) -> EventDelivery {
    let delivery = post_spooled_event(endpoint, event).await;
    match delivery {
        EventDelivery::Accepted => spool.remove(&event.source_event_id).await,
        EventDelivery::DeadLetter(status) => {
            spool.remove(&event.source_event_id).await;
            warn!(
                "workspace event dead-lettered sourceEventId={} workspaceId={} status={} outcome=discarded",
                event.source_event_id, event.workspace_id, status
            );
        }
        EventDelivery::Retry => {
            spool.mark_retry(&event.source_event_id).await;
        }
    }
    delivery
}

async fn post_spooled_event(
    endpoint: &WorkspaceEventEndpoint,
    event: &SpooledWorkspaceEvent,
) -> EventDelivery {
    let payload = serde_json::json!({
        "kind": FILE_CHANGED.key,
        "path": event.path,
        "changeType": event.change_type,
        "rootId": event.root_id,
        "source": "runtime",
        "sourceEventId": event.source_event_id,
    });
    match post_workspace_event(endpoint, &event.workspace_id, payload).await {
        Ok(status) if status.is_success() => EventDelivery::Accepted,
        Ok(status) if status.is_client_error() => EventDelivery::DeadLetter(status.as_u16()),
        Ok(status) => {
            warn!(
                "workspace event publish will retry workspaceId={} sourceEventId={} status={}",
                event.workspace_id, event.source_event_id, status
            );
            EventDelivery::Retry
        }
        Err(error) => {
            warn!(
                "workspace event publish will retry workspaceId={} sourceEventId={} errorCode=WORKSPACE_EVENT_PUBLISH_FAILED reason={}",
                event.workspace_id, event.source_event_id, error
            );
            EventDelivery::Retry
        }
    }
}

async fn report_workspace_snapshot_required_with(
    endpoint: &WorkspaceEventEndpoint,
    workspace_id: &str,
) {
    let result = post_workspace_event(endpoint, workspace_id, snapshot_required_payload()).await;
    match result {
        Ok(status) if status.is_success() => {}
        Ok(status) => warn!(
            "workspace snapshot_required publish rejected workspaceId={} status={}",
            workspace_id, status
        ),
        Err(error) => warn!(
            "workspace snapshot_required publish failed workspaceId={} errorCode=WORKSPACE_EVENT_PUBLISH_FAILED reason={}",
            workspace_id, error
        ),
    }
}

async fn post_workspace_event(
    endpoint: &WorkspaceEventEndpoint,
    workspace_id: &str,
    payload: serde_json::Value,
) -> Result<reqwest::StatusCode, reqwest::Error> {
    let client = EVENT_CLIENT.get_or_init(|| {
        reqwest::Client::builder()
            .timeout(Duration::from_secs(2))
            .build()
            .expect("workspace event client should build")
    });
    let response = client
        .post(format!(
            "{}/internal/v1/runtime/workspaces/{}/events",
            endpoint.base_url,
            utf8_percent_encode(workspace_id, PATH_SEGMENT_ENCODE_SET)
        ))
        .bearer_auth(&endpoint.token)
        .json(&payload)
        .send()
        .await?;
    Ok(response.status())
}

pub(crate) async fn report_workspace_snapshot_required(workspace_id: &str) {
    report_workspace_snapshot_required_with(&WorkspaceEventEndpoint::from_env(), workspace_id)
        .await;
}

/// PLAN-0639 M7 (VM14 / D39-5b③): report a file event with deepest-root attribution.
///
/// The workspace watcher is installed on one root (normally the primary one) but a
/// declared root may be **nested** inside it. Emitting such a path as a change of
/// the parent root would (a) route the UI refresh to the wrong tree group and
/// (b) claim files the parent root's slice deliberately excludes (VM13). So the
/// absolute host path is matched against every declared root and the **longest**
/// match wins; the emitted `path` is then relative to that root, which is the
/// only shape CP accepts (`report_workspace_event` validates it as relative).
///
/// `fallback_root` is the watcher's own declared root, used when no deeper
/// declared root contains the changed path.
pub(crate) async fn report_workspace_event_attributed(
    workspace_id: &str,
    spec_roots: &[(String, PathBuf)],
    fallback_root: (&str, &FsPath),
    absolute_path: &FsPath,
    change_type: &str,
) {
    let target = normalized_host_path(absolute_path);
    let (root_id, relative) = match deepest_declared_root(spec_roots, &target) {
        Some(attributed) => attributed,
        None => {
            let fallback = normalized_host_path(fallback_root.1);
            match path_relative_to(&fallback, &target) {
                Some(relative) => (fallback_root.0.to_string(), relative),
                None => {
                    warn!(
                        "workspace event dropped: no matching declared root workspaceId={} path={}",
                        workspace_id, target
                    );
                    return;
                }
            }
        }
    };
    report_workspace_event(workspace_id, &root_id, &relative, change_type).await;
}

/// PLAN-0639 M7 (VM14): the declared root that owns `target`, i.e. the **deepest**
/// root whose normalized path strictly contains it. `None` when no declared root
/// matches (the caller then falls back to the watcher's own root).
///
/// Pure (no IO, no async) so the attribution rule is unit-testable without a
/// watcher, a workspace or a CP stub.
pub(super) fn deepest_declared_root(
    spec_roots: &[(String, PathBuf)],
    target: &str,
) -> Option<(String, String)> {
    let mut best: Option<(String, String, usize)> = None;
    for (root_id, root_path) in spec_roots {
        let root = normalized_host_path(root_path);
        let Some(relative) = path_relative_to(&root, target) else {
            continue;
        };
        let depth = root.len();
        if best
            .as_ref()
            .map(|(_, _, current)| depth > *current)
            .unwrap_or(true)
        {
            best = Some((root_id.clone(), relative, depth));
        }
    }
    best.map(|(root_id, relative, _)| (root_id, relative))
}

/// Host path → normalized POSIX form used only for comparisons and for the
/// workspace-relative `path` field (Windows canonicalize emits `\\?\`; the
/// contract never carries host paths).
pub(super) fn normalized_host_path(path: &FsPath) -> String {
    let raw = path.to_string_lossy();
    let stripped = raw.strip_prefix(r"\\?\").unwrap_or(&raw);
    stripped.replace('\\', "/")
}

/// `target` relative to `root`, or `None` when `target` is not strictly inside
/// `root`. Comparison is case-insensitive (Windows); the returned slice keeps the
/// original casing/separators of `target`.
pub(super) fn path_relative_to(root: &str, target: &str) -> Option<String> {
    if root.is_empty() || target.len() <= root.len() {
        return None;
    }
    let root_lower = root.to_ascii_lowercase();
    let target_lower = target.to_ascii_lowercase();
    if !target_lower.starts_with(&root_lower) {
        return None;
    }
    let rest = &target[root.len()..];
    let rest = rest.strip_prefix('/')?;
    if rest.is_empty() {
        None
    } else {
        Some(rest.to_string())
    }
}

pub(super) fn snapshot_required_payload() -> serde_json::Value {
    serde_json::json!({
        "kind": SNAPSHOT_REQUIRED.key,
        "source": "runtime",
        "reason": "overflow",
    })
}
