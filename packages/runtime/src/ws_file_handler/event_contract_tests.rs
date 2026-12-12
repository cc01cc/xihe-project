//! Split out of `ws_file_handler.rs` to keep the file-size gate green.

use super::event_spool::{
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
pub(crate) fn overflow_event_uses_reason_not_snapshot_version() {
    let payload = snapshot_required_payload();
    assert_eq!(payload["kind"], "snapshot_required");
    assert_eq!(payload["reason"], "overflow");
    assert!(payload.get("snapshotVersion").is_none());
}

pub(crate) fn roots() -> Vec<(String, PathBuf)> {
    vec![
        ("ws-1".to_string(), PathBuf::from("H:/ws/primary")),
        (
            "root-b".to_string(),
            PathBuf::from("H:/ws/primary/vendor/lib"),
        ),
    ]
}

/// An event under the nested declared root is attributed to
/// that root, and the emitted path is relative to it — not to the primary root.
#[test]
pub(crate) fn deepest_declared_root_wins_for_a_nested_path() {
    let attributed = deepest_declared_root(&roots(), "H:/ws/primary/vendor/lib/src/a.rs").unwrap();
    assert_eq!(attributed.0, "root-b");
    assert_eq!(attributed.1, "src/a.rs");
}

/// A path only under the primary root keeps the primary attribution.
#[test]
pub(crate) fn primary_root_keeps_paths_outside_nested_roots() {
    let attributed = deepest_declared_root(&roots(), "H:/ws/primary/src/main.ts").unwrap();
    assert_eq!(attributed.0, "ws-1");
    assert_eq!(attributed.1, "src/main.ts");
}

/// Windows canonicalize prefixes `\\?\`; comparison must not depend on it.
#[test]
pub(crate) fn normalized_paths_strip_the_windows_extended_prefix() {
    assert_eq!(
        normalized_host_path(Path::new(r"\\?\H:\ws\primary\a.txt")),
        "H:/ws/primary/a.txt"
    );
}

/// Sibling-prefix must not be treated as containment (`/a/bc` is not inside `/a/b`).
#[test]
pub(crate) fn path_relative_to_requires_a_segment_boundary() {
    assert!(path_relative_to("H:/ws/primary", "H:/ws/primary-b/a.txt").is_none());
    assert_eq!(
        path_relative_to("H:/ws/primary", "H:/ws/primary/a.txt").as_deref(),
        Some("a.txt")
    );
}

/// Out-of-tree paths get no attribution, so the caller falls back (and otherwise
/// drops the event) instead of inventing a root.
#[test]
pub(crate) fn unrelated_paths_have_no_declared_root() {
    assert!(deepest_declared_root(&roots(), "H:/elsewhere/a.txt").is_none());
    assert!(deepest_declared_root(&[], "H:/ws/primary/a.txt").is_none());
}

#[tokio::test]
pub(crate) async fn spool_restart_restores_the_same_source_event_id() {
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
pub(crate) async fn server_500_retries_the_same_id_and_2xx_removes_the_spool_row() {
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
pub(crate) async fn spool_overflow_emits_only_snapshot_required() {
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
pub(crate) async fn client_error_is_an_explicit_dead_letter_and_is_discarded() {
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
pub(crate) struct StubState {
    statuses: Arc<Mutex<VecDeque<StatusCode>>>,
    bodies: Arc<Mutex<Vec<Value>>>,
}

pub(crate) struct CapturedCp {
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

pub(crate) async fn stub_publish(
    State(state): State<StubState>,
    Json(body): Json<Value>,
) -> StatusCode {
    state.bodies.lock().await.push(body);
    state
        .statuses
        .lock()
        .await
        .pop_front()
        .unwrap_or(StatusCode::ACCEPTED)
}
