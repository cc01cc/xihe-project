use axum::body::{Body, to_bytes};
use axum::{
    Json,
    extract::{Path, Query, State},
    http::StatusCode,
};
use percent_encoding::{AsciiSet, CONTROLS, utf8_percent_encode};
use serde::{Deserialize, Serialize};
use serde_json::Value;

// This module is compiled into the **bin** crate (declared in `main.rs`), not the
// `xihe_runtime` lib crate, so the event-key SSOT is reached by crate name —
// `crate::event_keys` would not resolve here.
use std::collections::HashMap;
use std::path::{Path as FsPath, PathBuf};
use std::sync::Arc;
use std::sync::OnceLock;
use std::time::{Duration, Instant};
use tokio::io::AsyncWriteExt;
use tokio::sync::Mutex as AsyncMutex;
use tracing::warn;
use xihe_runtime::event_keys::{FILE_CHANGED, SNAPSHOT_REQUIRED};

use crate::AppState;
use xihe_runtime::{error::RuntimeError, fs};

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
struct WorkspaceEventEndpoint {
    base_url: String,
    token: String,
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
struct SpooledWorkspaceEvent {
    source_event_id: String,
    workspace_id: String,
    root_id: String,
    path: String,
    change_type: String,
}

#[derive(Debug)]
struct RetryState {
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
enum EventDelivery {
    Accepted,
    Retry,
    DeadLetter(u16),
}

impl WorkspaceEventSpool {
    fn new(root: PathBuf, capacity: usize) -> Self {
        Self {
            root,
            capacity: capacity.max(1),
            file_gate: AsyncMutex::new(()),
            retries: AsyncMutex::new(HashMap::new()),
        }
    }

    async fn enqueue(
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

    async fn pending(&self) -> Result<Vec<SpooledWorkspaceEvent>, String> {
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
        if let Err(error) = tokio::fs::remove_file(&path).await {
            if error.kind() != std::io::ErrorKind::NotFound {
                warn!(
                    "workspace event spool remove failed sourceEventId={} errorCode=SPOOL_REMOVE_FAILED",
                    source_event_id
                );
            }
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
/// PLAN-0639 M1: `root_id` is the declared root that owns this path (defaults to the
/// workspace id for the legacy single-root shape).
pub(crate) async fn report_workspace_event(
    workspace_id: &str,
    root_id: &str,
    path: &str,
    change_type: &str,
) {
    let endpoint = WorkspaceEventEndpoint::from_env();
    let spool = workspace_event_spool();
    report_workspace_event_with(&spool, &endpoint, workspace_id, root_id, path, change_type).await;
}

async fn report_workspace_event_with(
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

async fn deliver_spooled_event(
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
/// `fallback_root` is the watcher's own root, used when no declared root matches
/// (legacy specs where the declared set is synthesized to just the primary root).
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
fn deepest_declared_root(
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
fn normalized_host_path(path: &FsPath) -> String {
    let raw = path.to_string_lossy();
    let stripped = raw.strip_prefix(r"\\?\").unwrap_or(&raw);
    stripped.replace('\\', "/")
}

/// `target` relative to `root`, or `None` when `target` is not strictly inside
/// `root`. Comparison is case-insensitive (Windows); the returned slice keeps the
/// original casing/separators of `target`.
fn path_relative_to(root: &str, target: &str) -> Option<String> {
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

fn snapshot_required_payload() -> serde_json::Value {
    serde_json::json!({
        "kind": SNAPSHOT_REQUIRED.key,
        "source": "runtime",
        "reason": "overflow",
    })
}

#[cfg(test)]
mod event_contract_tests {
    use super::{
        EventDelivery, WorkspaceEventEndpoint, WorkspaceEventSpool, deepest_declared_root,
        deliver_spooled_event, normalized_host_path, path_relative_to, report_workspace_event_with,
        snapshot_required_payload,
    };
    use axum::extract::State;
    use axum::http::StatusCode;
    use axum::routing::post;
    use axum::{Json, Router};
    use serde_json::Value;
    use std::collections::VecDeque;
    use std::path::{Path, PathBuf};
    use std::sync::Arc;
    use tokio::sync::Mutex;
    use tokio::task::JoinHandle;

    #[test]
    fn overflow_event_uses_reason_not_snapshot_version() {
        let payload = snapshot_required_payload();
        assert_eq!(payload["kind"], "snapshot_required");
        assert_eq!(payload["reason"], "overflow");
        assert!(payload.get("snapshotVersion").is_none());
    }

    fn roots() -> Vec<(String, PathBuf)> {
        vec![
            ("ws-1".to_string(), PathBuf::from("H:/ws/primary")),
            (
                "root-b".to_string(),
                PathBuf::from("H:/ws/primary/vendor/lib"),
            ),
        ]
    }

    /// PLAN-0639 M7 (VM14): an event under the nested declared root is attributed to
    /// that root, and the emitted path is relative to it — not to the primary root.
    #[test]
    fn deepest_declared_root_wins_for_a_nested_path() {
        let attributed =
            deepest_declared_root(&roots(), "H:/ws/primary/vendor/lib/src/a.rs").unwrap();
        assert_eq!(attributed.0, "root-b");
        assert_eq!(attributed.1, "src/a.rs");
    }

    /// A path only under the primary root keeps the primary attribution.
    #[test]
    fn primary_root_keeps_paths_outside_nested_roots() {
        let attributed = deepest_declared_root(&roots(), "H:/ws/primary/src/main.ts").unwrap();
        assert_eq!(attributed.0, "ws-1");
        assert_eq!(attributed.1, "src/main.ts");
    }

    /// Windows canonicalize prefixes `\\?\`; comparison must not depend on it.
    #[test]
    fn normalized_paths_strip_the_windows_extended_prefix() {
        assert_eq!(
            normalized_host_path(Path::new(r"\\?\H:\ws\primary\a.txt")),
            "H:/ws/primary/a.txt"
        );
    }

    /// Sibling-prefix must not be treated as containment (`/a/bc` is not inside `/a/b`).
    #[test]
    fn path_relative_to_requires_a_segment_boundary() {
        assert!(path_relative_to("H:/ws/primary", "H:/ws/primary-b/a.txt").is_none());
        assert_eq!(
            path_relative_to("H:/ws/primary", "H:/ws/primary/a.txt").as_deref(),
            Some("a.txt")
        );
    }

    /// Out-of-tree paths get no attribution, so the caller falls back (and otherwise
    /// drops the event) instead of inventing a root.
    #[test]
    fn unrelated_paths_have_no_declared_root() {
        assert!(deepest_declared_root(&roots(), "H:/elsewhere/a.txt").is_none());
        assert!(deepest_declared_root(&[], "H:/ws/primary/a.txt").is_none());
    }

    #[tokio::test]
    async fn spool_restart_restores_the_same_source_event_id() {
        let directory = tempfile::tempdir().expect("temporary spool root");
        let spool_path = directory.path().join("workspace-events");
        let spool = WorkspaceEventSpool::new(spool_path.clone(), 8);
        let original = spool
            .enqueue("ws-1", "root-b", "src/a.ts", "modified")
            .await
            .expect("enqueue");
        drop(spool);

        let reopened = WorkspaceEventSpool::new(spool_path, 8);
        let pending = reopened.pending().await.expect("reloaded spool");

        assert_eq!(vec![original], pending);
    }

    #[tokio::test]
    async fn server_500_retries_the_same_id_and_2xx_removes_the_spool_row() {
        let cp = CapturedCp::start(vec![
            StatusCode::INTERNAL_SERVER_ERROR,
            StatusCode::ACCEPTED,
        ])
        .await;
        let directory = tempfile::tempdir().expect("temporary spool root");
        let spool = WorkspaceEventSpool::new(directory.path().join("spool"), 8);
        let event = spool
            .enqueue("ws-500", "root-0", "src/main.ts", "modified")
            .await
            .expect("enqueue");

        let first = deliver_spooled_event(&spool, &cp.endpoint, &event).await;
        assert_eq!(EventDelivery::Retry, first);
        let pending = spool.pending().await.expect("pending after 500");
        assert_eq!(event.source_event_id, pending[0].source_event_id);

        let second = deliver_spooled_event(&spool, &cp.endpoint, &pending[0]).await;
        assert_eq!(EventDelivery::Accepted, second);
        assert!(
            spool.pending().await.expect("pending after 2xx").is_empty(),
            "2xx must evict the spool row"
        );

        let bodies = cp.bodies().await;
        assert_eq!(2, bodies.len());
        assert_eq!(bodies[0]["sourceEventId"], event.source_event_id.as_str());
        assert_eq!(
            bodies[1]["sourceEventId"],
            event.source_event_id.as_str(),
            "a retry must reuse the original identity"
        );
        assert_eq!("file_changed", bodies[1]["kind"]);
        assert_eq!("src/main.ts", bodies[1]["path"]);
    }

    #[tokio::test]
    async fn spool_overflow_emits_only_snapshot_required() {
        let cp = CapturedCp::start(vec![
            StatusCode::INTERNAL_SERVER_ERROR,
            StatusCode::ACCEPTED,
        ])
        .await;
        let directory = tempfile::tempdir().expect("temporary spool root");
        let spool = WorkspaceEventSpool::new(directory.path().join("spool"), 1);
        let endpoint = cp.endpoint.clone();

        report_workspace_event_with(
            &spool,
            &endpoint,
            "ws-overflow",
            "root-0",
            "first.ts",
            "modified",
        )
        .await;
        report_workspace_event_with(
            &spool,
            &endpoint,
            "ws-overflow",
            "root-0",
            "second.ts",
            "modified",
        )
        .await;

        let pending = spool.pending().await.expect("pending after overflow");
        assert_eq!(1, pending.len());
        assert_eq!("first.ts", pending[0].path);
        let bodies = cp.bodies().await;
        assert_eq!(2, bodies.len(), "overflow must not invent a file event");
        assert_eq!("file_changed", bodies[0]["kind"]);
        assert_eq!("snapshot_required", bodies[1]["kind"]);
        assert_eq!("overflow", bodies[1]["reason"]);
    }

    #[tokio::test]
    async fn client_error_is_an_explicit_dead_letter_and_is_discarded() {
        let cp = CapturedCp::start(vec![StatusCode::BAD_REQUEST]).await;
        let directory = tempfile::tempdir().expect("temporary spool root");
        let spool = WorkspaceEventSpool::new(directory.path().join("spool"), 8);
        let event = spool
            .enqueue("ws-400", "root-0", "bad/path.ts", "modified")
            .await
            .expect("enqueue");

        let delivery = deliver_spooled_event(&spool, &cp.endpoint, &event).await;

        assert_eq!(EventDelivery::DeadLetter(400), delivery);
        assert!(spool.pending().await.expect("pending after 4xx").is_empty());
    }

    #[derive(Clone)]
    struct StubState {
        statuses: Arc<Mutex<VecDeque<StatusCode>>>,
        bodies: Arc<Mutex<Vec<Value>>>,
    }

    struct CapturedCp {
        endpoint: WorkspaceEventEndpoint,
        state: StubState,
        task: JoinHandle<()>,
    }

    impl CapturedCp {
        async fn start(statuses: Vec<StatusCode>) -> Self {
            let state = StubState {
                statuses: Arc::new(Mutex::new(statuses.into())),
                bodies: Arc::new(Mutex::new(Vec::new())),
            };
            let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
                .await
                .expect("bind CP stub");
            let address = listener.local_addr().expect("CP stub address");
            let router = Router::new()
                .route(
                    "/internal/v1/runtime/workspaces/{workspace_id}/events",
                    post(stub_publish),
                )
                .with_state(state.clone());
            let task = tokio::spawn(async move {
                axum::serve(listener, router)
                    .await
                    .expect("CP stub should stay running");
            });
            Self {
                endpoint: WorkspaceEventEndpoint {
                    base_url: format!("http://{address}"),
                    token: "test-token".to_string(),
                },
                state,
                task,
            }
        }

        async fn bodies(&self) -> Vec<Value> {
            self.state.bodies.lock().await.clone()
        }
    }

    impl Drop for CapturedCp {
        fn drop(&mut self) {
            self.task.abort();
        }
    }

    async fn stub_publish(State(state): State<StubState>, Json(body): Json<Value>) -> StatusCode {
        state.bodies.lock().await.push(body);
        state
            .statuses
            .lock()
            .await
            .pop_front()
            .unwrap_or(StatusCode::ACCEPTED)
    }
}

/// PLAN-274 Decision 11: per-workspace fail-closed gate. Mutations must not
/// proceed when the Registry/Manager cross-map diverges for this workspace.
async fn ensure_workspace_consistent(
    app: &AppState,
    ws_id: &str,
) -> Result<(), (StatusCode, Json<Value>)> {
    let issues = app.registry.check_workspace_consistency(ws_id).await;
    if issues.is_empty() {
        return Ok(());
    }
    Err(problem(
        StatusCode::CONFLICT,
        "WORKSPACE_STATE_CONFLICT",
        &format!("workspace cross-map inconsistency: {}", issues.join("; ")),
    ))
}

// ---- Request / Response types ----

#[derive(Serialize, Deserialize)]
pub struct ReadFileRestRequest {
    pub path: String,
    pub max_bytes: Option<usize>,
    /// PLAN-0639 D39-5: declared root that owns `path`. Absent = primary root
    /// (root[0].id == workspaceId, legacy callers).
    #[serde(default, rename = "rootId")]
    pub root_id: Option<String>,
}

/// PLAN-0639 D39-5: shared REST wire shape for single-path file endpoints
/// (list / delete / mkdir / stat). `rootId` selects the declared root; absent
/// = primary root (legacy callers). These are the REST twins of the MCP tool
/// request structs in `main.rs`, extended with the optional rootId.
/// task-77: request body for `POST .../files/search`.
///
/// `query` is a case-insensitive substring on the entry NAME. There is
/// deliberately no glob parameter: glob has its own endpoint (`glob_files` /
/// the Agent `glob` tool), and mixing the two would leave callers guessing
/// which to use.
#[derive(Debug, Deserialize)]
pub struct SearchFilesRequest {
    pub query: String,
    #[serde(default)]
    pub path: Option<String>,
    #[serde(default)]
    pub limit: Option<usize>,
    #[serde(default, rename = "rootId")]
    pub root_id: Option<String>,
}

#[derive(Debug, Deserialize)]
pub struct RootFileRequest {
    pub path: String,
    #[serde(default, rename = "rootId")]
    pub root_id: Option<String>,
}

/// PLAN-0639 D39-5: write-binary carries `rootId` in the query string — the
/// request body is the raw file payload.
#[derive(Debug, Deserialize)]
pub struct WriteBinaryQuery {
    #[serde(default, rename = "rootId")]
    pub root_id: Option<String>,
}

/// PLAN-0639 D39-5 先定根、再解析: resolve the declared-root boundary for one
/// file request and hand it to the executor (which owns the executable-surface
/// policy, task-958).
///
/// * No `rootId` → primary root: the boundary is the materialized workspace
///   path, no extra spec fetch, byte-identical to pre-0639 behavior.
/// * `rootId` present → declared roots are read from the ExecutionSpec and the
///   requested root selected; unknown ids fail closed (`400`, via
///   `fs::select_root_boundary`).
/// * task-958/task-979 (R50/R54/R55): there is no read/write split at this
///   layer. The mode matrix lives one layer down
///   (`WorkspaceExecutionRouter::declared_root_operation_support`):
///   `windows-host` serves reads and writes from any declared root and
///   `windows-mxc` does too (policy grants every root, worker routes by
///   `rootId`), while `docker` fails closed with `PER_ROOT_READ_UNSUPPORTED` /
///   `PER_ROOT_EXECUTION_UNSUPPORTED` rather than silently being served from
///   the primary root (D39-5: serving the wrong root would be a boundary lie).
async fn resolve_request_root(
    app: &AppState,
    ws_id: &str,
    root_id: Option<&str>,
) -> Result<fs::RootBoundary, (StatusCode, Json<Value>)> {
    let instance = app.registry.get(ws_id).await.ok_or_else(|| {
        problem(
            StatusCode::NOT_FOUND,
            "WORKSPACE_NOT_FOUND",
            "workspace is not materialized in this runtime",
        )
    })?;
    let roots = if root_id.is_none() {
        Vec::new()
    } else {
        app.workspace_ensurer
            .declared_roots(ws_id)
            .await
            .map_err(map_error)?
            .paths()
    };
    fs::select_root_boundary(&instance.workspace_path, &roots, root_id).map_err(map_error)
}

/// PLAN-0639 M7 (VM12): a routed read hit a mode that cannot address the declared
/// root (docker/MXC container-path mapping). Fail closed with the same 501 shape
/// as the write gate instead of letting it surface as a generic 500.
fn per_root_read_unsupported(
    workspace_id: &str,
    boundary: &fs::RootBoundary,
    error: &RuntimeError,
) -> (StatusCode, Json<Value>) {
    let root_id = boundary.root_id.as_deref().unwrap_or("");
    let reason = match error {
        RuntimeError::Unsupported { reason, .. } => reason.as_str(),
        _ => "PER_ROOT_READ_UNSUPPORTED",
    };
    warn!(
        "declared-root read not routed workspaceId={} rootId={} reason={}",
        workspace_id, root_id, reason
    );
    problem(
        StatusCode::NOT_IMPLEMENTED,
        "PER_ROOT_READ_UNSUPPORTED",
        &format!("declared root {root_id:?} cannot be served in this runtime build: {reason}"),
    )
}

/// task-958: a declared-root write reached a mode that cannot address the
/// root (docker/MXC have no per-root mount mapping). Same 501 shape as the
/// read gate, with the wire code the REST consumers already handle.
fn per_root_write_unsupported(
    workspace_id: &str,
    boundary: &fs::RootBoundary,
    error: &RuntimeError,
) -> (StatusCode, Json<Value>) {
    let root_id = boundary.root_id.as_deref().unwrap_or("");
    let reason = match error {
        RuntimeError::Unsupported { reason, .. } => reason.as_str(),
        _ => "PER_ROOT_WRITE_UNSUPPORTED",
    };
    warn!(
        "declared-root write not routed workspaceId={} rootId={} reason={}",
        workspace_id, root_id, reason
    );
    problem(
        StatusCode::NOT_IMPLEMENTED,
        "PER_ROOT_EXECUTION_UNSUPPORTED",
        &format!("declared root {root_id:?} cannot be written in this execution mode: {reason}"),
    )
}

/// PLAN-0639 D39-5 再解析: authoritative two-stage validation of the request
/// path against its declared root boundary, before the executor dispatch.
/// `FileNotFound` is absence, not a guard failure — the executor owns
/// `found:false` / 404 semantics, so preflight lets it through unchanged.
fn preflight_read_path(
    path: &str,
    boundary: &fs::RootBoundary,
) -> Result<(), (StatusCode, Json<Value>)> {
    match fs::resolve_read_path_for_root(
        path,
        &boundary.host_path.to_string_lossy(),
        boundary.root_id.as_deref(),
    ) {
        Ok(_) | Err(RuntimeError::FileNotFound(_)) => Ok(()),
        Err(error) => Err(map_error(error)),
    }
}

/// Write-side variant of [`preflight_read_path`].
fn preflight_write_path(
    path: &str,
    boundary: &fs::RootBoundary,
) -> Result<(), (StatusCode, Json<Value>)> {
    fs::resolve_write_path_for_root(
        path,
        &boundary.host_path.to_string_lossy(),
        boundary.root_id.as_deref(),
    )
    .map(|_| ())
    .map_err(map_error)
}

#[derive(Serialize, Deserialize)]
pub struct ReadFileResult {
    /// PLAN-0427: false when the path resolves to no content (missing file or
    /// unmaterialized root) — a self-describing success, not an HTTP error.
    #[serde(default = "found_default")]
    pub found: bool,
    pub content: String,
    pub truncated: bool,
}

fn found_default() -> bool {
    // Deserialize compatibility for pre-0427 payloads: content-bearing bodies
    // are treated as found; empty bodies default via explicit set in tests.
    true
}

// ---- Error mapping ----

fn problem(status: StatusCode, code: &str, detail: &str) -> (StatusCode, Json<Value>) {
    (
        status,
        Json(serde_json::json!({
            "type": format!("https://xihe.dev/problems/{}", code.to_ascii_lowercase()),
            "title": status.canonical_reason().unwrap_or("Request failed"),
            "status": status.as_u16(),
            "code": code,
            "detail": detail,
            "requestId": uuid::Uuid::new_v4().to_string(),
        })),
    )
}

fn serde_map_error(e: serde_json::Error) -> (StatusCode, Json<Value>) {
    problem(
        StatusCode::BAD_GATEWAY,
        "EXECUTOR_RESPONSE_INVALID",
        &format!("executor response deserialization failed: {e}"),
    )
}

pub(crate) fn map_error(e: RuntimeError) -> (StatusCode, Json<Value>) {
    let status = match &e {
        RuntimeError::PathTraversal { .. } | RuntimeError::SymlinkEscape { .. } => {
            StatusCode::FORBIDDEN
        }
        RuntimeError::FileNotFound(_) => StatusCode::NOT_FOUND,
        RuntimeError::WorkspaceNotFound(_) => StatusCode::NOT_FOUND,
        RuntimeError::ExecutionSpecNotFound(_) | RuntimeError::McpSessionUnavailable { .. } => {
            StatusCode::NOT_FOUND
        }
        RuntimeError::ExecutionSpecUnavailable { .. }
        | RuntimeError::WorkspaceMaterializationFailed { .. }
        | RuntimeError::McpSessionFailed { .. }
        | RuntimeError::McpExecutableNotFound { .. }
        | RuntimeError::Docker(_) => StatusCode::SERVICE_UNAVAILABLE,
        RuntimeError::InvalidExecutionSpec { .. } => StatusCode::UNPROCESSABLE_ENTITY,
        RuntimeError::PayloadTooLarge { .. } => StatusCode::PAYLOAD_TOO_LARGE,
        RuntimeError::PartialRollbackFailed { .. } => StatusCode::CONFLICT,
        RuntimeError::InvalidPath(_) => StatusCode::BAD_REQUEST,
        RuntimeError::Io(_) => StatusCode::INTERNAL_SERVER_ERROR,
        _ => StatusCode::INTERNAL_SERVER_ERROR,
    };
    let code = match status {
        StatusCode::FORBIDDEN => "FORBIDDEN",
        StatusCode::NOT_FOUND => "FILE_NOT_FOUND",
        StatusCode::BAD_REQUEST => "INVALID_REQUEST",
        StatusCode::PAYLOAD_TOO_LARGE => "PAYLOAD_TOO_LARGE",
        StatusCode::CONFLICT if matches!(e, RuntimeError::PartialRollbackFailed { .. }) => {
            "PARTIAL_ROLLBACK_FAILED"
        }
        _ => "RUNTIME_ERROR",
    };
    problem(status, code, "Runtime file operation failed")
}

// ---- Handlers ----

pub async fn handle_read_file(
    State(app): State<Arc<AppState>>,
    Path(ws_id): Path<String>,
    Json(req): Json<ReadFileRestRequest>,
) -> Result<Json<ReadFileResult>, (StatusCode, Json<Value>)> {
    // PLAN-0345 T2.3 (decision #12): reads go through the Sandbox executor
    // router like MCP tools, closing the read-side executor-bypass. The
    // response shape is unchanged for REST consumers.
    app.ensure_workspace(&ws_id).await.map_err(map_error)?;
    ensure_workspace_consistent(&app, &ws_id).await?;
    // PLAN-0639 D39-5: rootId (absent = primary root) selects the declared
    // root boundary; the per-root two-stage check runs here, authoritatively,
    // before the executor dispatch.
    let boundary = resolve_request_root(&app, &ws_id, req.root_id.as_deref()).await?;
    preflight_read_path(&req.path, &boundary)?;
    // PLAN-0427 T2.1: absence is a domain fact, not an error — FileNotFound
    // (ENOENT classified in fs::resolve_canonical) answers 200 {found:false}.
    // Real traversal still fails via map_error below (403), and workspace
    // absence was already intercepted by ensure_workspace (404).
    let mut content = match app
        .router
        .read_file_in_root(&ws_id, &boundary, &req.path)
        .await
    {
        Ok(content) => content,
        Err(error @ RuntimeError::Unsupported { .. }) => {
            return Err(per_root_read_unsupported(&ws_id, &boundary, &error));
        }
        Err(RuntimeError::FileNotFound(_)) => {
            return Ok(Json(ReadFileResult {
                found: false,
                content: String::new(),
                truncated: false,
            }));
        }
        Err(e) => return Err(map_error(e)),
    };
    let truncated = if let Some(max) = req.max_bytes {
        if content.len() > max {
            content.truncate(max);
            true
        } else {
            false
        }
    } else {
        false
    };
    Ok(Json(ReadFileResult {
        found: true,
        content,
        truncated,
    }))
}

pub async fn handle_write_binary(
    State(app): State<Arc<AppState>>,
    Path((ws_id, raw_path)): Path<(String, String)>,
    Query(query): Query<WriteBinaryQuery>,
    body: Body,
) -> Result<Json<Value>, (StatusCode, Json<Value>)> {
    let path = percent_encoding::percent_decode_str(&raw_path)
        .decode_utf8()
        .map_err(|_| {
            (
                StatusCode::BAD_REQUEST,
                Json(serde_json::json!({
                    "type": "https://xihe.dev/problems/invalid-request",
                    "title": "Bad Request",
                    "status": 400,
                    "code": "INVALID_REQUEST",
                    "detail": "Invalid file path",
                    "requestId": uuid::Uuid::new_v4().to_string(),
                })),
            )
        })?;
    app.ensure_workspace(&ws_id).await.map_err(map_error)?;
    ensure_workspace_consistent(&app, &ws_id).await?;
    // PLAN-0639 D39-5: declared-root boundary + authoritative write preflight.
    let boundary = resolve_request_root(&app, &ws_id, query.root_id.as_deref()).await?;
    preflight_write_path(&path, &boundary)?;
    let body = to_bytes(
        body,
        xihe_runtime::executor::FILE_OPERATION_MAX_PAYLOAD_BYTES + 1,
    )
    .await
    .map_err(|_| {
        map_error(RuntimeError::PayloadTooLarge {
            actual: xihe_runtime::executor::FILE_OPERATION_MAX_PAYLOAD_BYTES + 1,
            limit: xihe_runtime::executor::FILE_OPERATION_MAX_PAYLOAD_BYTES,
        })
    })?;
    let msg = app
        .router
        .write_file_binary_in_root(&ws_id, &boundary, &path, &body)
        .await
        .map_err(|error| match error {
            error @ RuntimeError::Unsupported { .. } => {
                per_root_write_unsupported(&ws_id, &boundary, &error)
            }
            other => map_error(other),
        })?;
    Ok(Json(serde_json::json!({ "message": msg })))
}

pub async fn handle_list_directory(
    State(app): State<Arc<AppState>>,
    Path(ws_id): Path<String>,
    Json(req): Json<RootFileRequest>,
) -> Result<Json<fs::DirectoryListing>, (StatusCode, Json<Value>)> {
    // PLAN-0345 T2.3: router.list_directory (executor oneshot), same shape.
    app.ensure_workspace(&ws_id).await.map_err(map_error)?;
    ensure_workspace_consistent(&app, &ws_id).await?;
    // PLAN-0639 D39-5: declared-root boundary + authoritative read preflight.
    let boundary = resolve_request_root(&app, &ws_id, req.root_id.as_deref()).await?;
    preflight_read_path(&req.path, &boundary)?;
    let val = app
        .router
        .list_directory_in_root(&ws_id, &boundary, &req.path)
        .await
        .map_err(|error| match error {
            error @ RuntimeError::Unsupported { .. } => {
                per_root_read_unsupported(&ws_id, &boundary, &error)
            }
            other => map_error(other),
        })?;
    let entries: Vec<fs::FileInfo> =
        serde_json::from_value(val.get("entries").cloned().unwrap_or(val))
            .map_err(serde_map_error)?;
    Ok(Json(fs::DirectoryListing { entries }))
}

pub async fn handle_delete_file(
    State(app): State<Arc<AppState>>,
    Path(ws_id): Path<String>,
    Json(req): Json<RootFileRequest>,
) -> Result<Json<Value>, (StatusCode, Json<Value>)> {
    // PLAN-274 §3.2: mutations share the Sandbox executor with MCP tools.
    app.ensure_workspace(&ws_id).await.map_err(map_error)?;
    ensure_workspace_consistent(&app, &ws_id).await?;
    // PLAN-0639 D39-5: declared-root boundary + authoritative read preflight.
    let boundary = resolve_request_root(&app, &ws_id, req.root_id.as_deref()).await?;
    preflight_read_path(&req.path, &boundary)?;
    let msg = app
        .router
        .delete_file_in_root(&ws_id, &boundary, &req.path)
        .await
        .map_err(|error| match error {
            error @ RuntimeError::Unsupported { .. } => {
                per_root_write_unsupported(&ws_id, &boundary, &error)
            }
            other => map_error(other),
        })?;
    Ok(Json(serde_json::json!({ "message": msg })))
}

pub async fn handle_mkdir(
    State(app): State<Arc<AppState>>,
    Path(ws_id): Path<String>,
    Json(req): Json<RootFileRequest>,
) -> Result<Json<Value>, (StatusCode, Json<Value>)> {
    // PLAN-274 §3.2: mutations share the Sandbox executor with MCP tools.
    app.ensure_workspace(&ws_id).await.map_err(map_error)?;
    ensure_workspace_consistent(&app, &ws_id).await?;
    // PLAN-0639 D39-5: declared-root boundary + authoritative write preflight.
    let boundary = resolve_request_root(&app, &ws_id, req.root_id.as_deref()).await?;
    preflight_write_path(&req.path, &boundary)?;
    let msg = app
        .router
        .mkdir_in_root(&ws_id, &boundary, &req.path)
        .await
        .map_err(|error| match error {
            error @ RuntimeError::Unsupported { .. } => {
                per_root_write_unsupported(&ws_id, &boundary, &error)
            }
            other => map_error(other),
        })?;
    Ok(Json(serde_json::json!({ "message": msg })))
}

pub async fn handle_stat(
    State(app): State<Arc<AppState>>,
    Path(ws_id): Path<String>,
    Json(req): Json<RootFileRequest>,
) -> Result<Json<fs::FileInfo>, (StatusCode, Json<Value>)> {
    // PLAN-0345 T2.3: router.get_file_info (executor oneshot), same shape.
    app.ensure_workspace(&ws_id).await.map_err(map_error)?;
    ensure_workspace_consistent(&app, &ws_id).await?;
    // PLAN-0639 D39-5: declared-root boundary + authoritative read preflight.
    let boundary = resolve_request_root(&app, &ws_id, req.root_id.as_deref()).await?;
    preflight_read_path(&req.path, &boundary)?;
    let val = app
        .router
        .get_file_info_in_root(&ws_id, &boundary, &req.path)
        .await
        .map_err(|error| match error {
            error @ RuntimeError::Unsupported { .. } => {
                per_root_read_unsupported(&ws_id, &boundary, &error)
            }
            other => map_error(other),
        })?;
    let info: fs::FileInfo = serde_json::from_value(val).map_err(serde_map_error)?;
    Ok(Json(info))
}

/// task-77: one-shot filename search over a workspace subtree.
///
/// Runs the traversal on the Runtime host (same as `glob` / `grep`, which have
/// no file-service socket branch either), so the search sees the host-resolved
/// root boundary rather than a container view. The traversal itself lives in
/// `fs::search_files` and reuses the `ignore` walker, so `.gitignore` semantics
/// are identical to the Agent `glob` tool.
pub async fn handle_search_files(
    State(app): State<Arc<AppState>>,
    Path(ws_id): Path<String>,
    Json(req): Json<SearchFilesRequest>,
) -> Result<Json<fs::FileSearchResult>, (StatusCode, Json<Value>)> {
    app.ensure_workspace(&ws_id).await.map_err(map_error)?;
    ensure_workspace_consistent(&app, &ws_id).await?;
    // PLAN-0639 D39-5: declared-root boundary + authoritative read preflight.
    let boundary = resolve_request_root(&app, &ws_id, req.root_id.as_deref()).await?;
    let path = req.path.as_deref().unwrap_or(".");
    preflight_read_path(path, &boundary)?;
    // A filename search walks a whole subtree. Blocking the async runtime for
    // a multi-hundred-ms traversal would stall unrelated requests, so it runs
    // on a blocking thread.
    let host_path = boundary.host_path.to_string_lossy().to_string();
    let query = req.query;
    let limit = req.limit;
    let path_owned = path.to_string();
    let result = tokio::task::spawn_blocking(move || {
        fs::search_files(&query, &path_owned, &host_path, limit)
    })
    .await
    .map_err(|error| RuntimeError::Command(format!("search task: {error}")))
    .map_err(map_error)?
    .map_err(map_error)?;
    Ok(Json(result))
}

// ---- Tests ----

#[cfg(test)]
mod tests {
    use super::*;
    use crate::AppState;
    use std::sync::Arc;
    use std::sync::atomic::AtomicBool;
    use tempfile::TempDir;
    use tokio::sync::Mutex;
    use tokio::task::JoinHandle;
    use xihe_runtime::executor::WorkspaceExecutionRouter;
    use xihe_runtime::gateway::WorkspaceRegistry;
    use xihe_runtime::hydrate::{ExecutionSpecClient, WorkspaceEnsurer};
    use xihe_runtime::workspace::WorkspaceManager;

    include!("ws_file_handler/tests_handlers.rs");
}
