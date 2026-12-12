// job_engine_route_tests, first segment: spliced with `include!` inside the
// `mod job_engine_route_tests` block, so the scope is unchanged and `use super::*`
// still resolves to the crate root.

use super::{
    AppState, GetFileInfoRequest, GlobRequest, GrepRequest, JobStartRequest, JobStatusRequest,
    ListDirectoryRequest, ReadFileRangeRequest, ReadFileRequest, XiheRuntime, job_engine_problem,
    job_output_projection, job_snapshot_projection, workspace_job_cancel_handler,
    workspace_job_capabilities_handler, workspace_job_cleanup_handler,
    workspace_job_output_handler, workspace_job_start_handler, workspace_job_status_handler,
};
use axum::extract::{Path, State};
use axum::http::StatusCode;
use axum::response::IntoResponse;
use rmcp::handler::server::wrapper::Parameters;
use std::path::PathBuf;
use std::sync::Arc;
use std::sync::atomic::AtomicBool;
use tokio::sync::Mutex;
use xihe_runtime::gateway::WorkspaceRegistry;
use xihe_runtime::hydrate::{ExecutionSpecClient, RootAccess, WorkspaceEnsurer};
use xihe_runtime::job_engine::{JobEngine, JobStatus};
use xihe_runtime::lifecycle::Lifecycle;
use xihe_runtime::run_scope::RootGrant;
use xihe_runtime::sandbox::SecurityProfile;
use xihe_runtime::workspace::WorkspaceManager;

struct DirectAttachApp {
    app: Arc<AppState>,
    ws_id: String,
    dir: tempfile::TempDir,
    _server: tokio::task::JoinHandle<()>,
}

/// Boots a direct-attach workspace (`windows-host`) against an in-test CP
/// stub, so job routes run through the engine (no Docker).
async fn direct_attach_app() -> DirectAttachApp {
    direct_attach_app_with_mode("windows-host").await
}

async fn direct_attach_app_with_mode(execution_mode: &str) -> DirectAttachApp {
    let dir = tempfile::tempdir().expect("workspace dir");
    let ws_id = uuid::Uuid::new_v4().to_string();
    let host_path = dir.path().to_string_lossy().to_string();
    let hash = "b".repeat(64);
    let route_path = format!("/internal/v1/runtime/workspaces/{ws_id}/execution-spec");
    let spec_body = serde_json::json!({
        "workspaceId": ws_id,
        "generation": 1,
        "sandboxSpecHash": hash,
        "sandboxSpec": {"profile": "coding"},
        "storageBackend": "host_directory",
        "storageRef": ws_id,
        "storageMode": "direct_attach",
        "hostPath": host_path,
        "executionMode": execution_mode,
        "roots": [{"rootId": ws_id, "hostPath": host_path, "access": "write"}],
    });
    let route_body = spec_body.clone();
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
        .await
        .expect("bind stub CP");
    let address = listener.local_addr().expect("stub CP address");
    let server = tokio::spawn(async move {
        let router = axum::Router::new().route(
            &route_path,
            axum::routing::get(move || {
                let body = route_body.clone();
                async move { axum::Json(body) }
            }),
        );
        let _ = axum::serve(listener, router).await;
    });

    let registry = Arc::new(WorkspaceRegistry::new());
    let manager = Arc::new(Mutex::new(WorkspaceManager::new()));
    let lifecycle = Arc::new(Lifecycle::new(
        registry.clone(),
        Arc::new(xihe_runtime::lifecycle::WorkspaceOperationLock::new()),
    ));
    let ensurer = Arc::new(WorkspaceEnsurer::new(
        lifecycle.clone(),
        manager.clone(),
        ExecutionSpecClient::new(&format!("http://{address}"), "test-token"),
        Some(dir.path().to_path_buf()),
    ));
    let router = Arc::new(xihe_runtime::executor::WorkspaceExecutionRouter::new(
        ensurer.clone(),
        manager.clone(),
        registry.clone(),
        Arc::new(xihe_runtime::job_engine::JobEngine::new(
            "test-boot",
            std::env::temp_dir().join("xihe-runtime-router-job-output"),
        )),
    ));
    let app = Arc::new(AppState {
        registry: registry.clone(),
        manager: manager.clone(),
        device_id: "test-device".to_string(),
        boot_id: "test-boot".to_string(),
        workspace_ensurer: ensurer.clone(),
        router: router.clone(),
        job_engine: Arc::new(JobEngine::new("test-boot", dir.path().join("job-output"))),
        mcp_sessions: Arc::new(
            xihe_runtime::mcp_session::McpSessionManager::new().expect("session manager for tests"),
        ),
        terminals: Arc::new(xihe_runtime::terminal::TerminalManager::new()),
        sandbox_backend: Arc::new(xihe_runtime::backend::DockerBackend::new(
            ensurer.clone(),
            manager.clone(),
            router.clone(),
        )),
        lifecycle,
        checkpoints: Arc::new(xihe_runtime::checkpoint_api::CheckpointService::new(
            dir.path(),
        )),
        ready: Arc::new(AtomicBool::new(true)),
        imports: Arc::new(crate::import_job::ImportManager::new()),
        workspace_event_watchers: crate::workspace_events::WorkspaceEventWatchers::default(),
        lease_revocations: Arc::new(xihe_runtime::run_lease::RevocationStore::in_memory()),
    });
    DirectAttachApp {
        app,
        ws_id,
        dir,
        _server: server,
    }
}

struct RootedApp {
    app: Arc<AppState>,
    ws_id: String,
    _dir: tempfile::TempDir,
}

/// Boots a direct-attach (`windows-host`) workspace whose spec
/// declares MULTIPLE roots, so MCP file tools have a non-primary root to
/// resolve. `windows-host` is deliberate: it is the only execution mode with
/// a per-root read surface, so a routed non-primary read actually executes
/// instead of failing the mode gate.
async fn rooted_app(primary: &str, second: Option<&str>) -> RootedApp {
    let dir = tempfile::tempdir().expect("workspace dir");
    let ws_id = uuid::Uuid::new_v4().to_string();
    let hash = "c".repeat(64);
    let route_path = format!("/internal/v1/runtime/workspaces/{ws_id}/execution-spec");
    let mut roots = vec![serde_json::json!({"rootId": ws_id, "hostPath": primary})];
    if let Some(second) = second {
        roots.push(serde_json::json!({"rootId": "root-b", "hostPath": second}));
    }
    let spec_body = serde_json::json!({
        "workspaceId": ws_id,
        "generation": 1,
        "sandboxSpecHash": hash,
        "sandboxSpec": {"profile": "strict"},
        "storageBackend": "host_directory",
        "storageRef": ws_id,
        "storageMode": "direct_attach",
        "hostPath": primary,
        "executionMode": "windows-host",
        "roots": roots,
    });
    let route_body = spec_body.clone();
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
        .await
        .expect("bind stub CP");
    let address = listener.local_addr().expect("stub CP address");
    let _server = tokio::spawn(async move {
        let router = axum::Router::new().route(
            &route_path,
            axum::routing::get(move || {
                let body = route_body.clone();
                async move { axum::Json(body) }
            }),
        );
        let _ = axum::serve(listener, router).await;
    });
    let registry = Arc::new(WorkspaceRegistry::new());
    let manager = Arc::new(Mutex::new(WorkspaceManager::new()));
    let lifecycle = Arc::new(Lifecycle::new(
        registry.clone(),
        Arc::new(xihe_runtime::lifecycle::WorkspaceOperationLock::new()),
    ));
    let ensurer = Arc::new(WorkspaceEnsurer::new(
        lifecycle.clone(),
        manager.clone(),
        ExecutionSpecClient::new(&format!("http://{address}"), "test-token"),
        None,
    ));
    let router = Arc::new(xihe_runtime::executor::WorkspaceExecutionRouter::new(
        ensurer.clone(),
        manager.clone(),
        registry.clone(),
        Arc::new(JobEngine::new(
            "test-boot",
            std::env::temp_dir().join("xihe-runtime-rooted-job-output"),
        )),
    ));
    let app = Arc::new(AppState {
        registry: registry.clone(),
        manager: manager.clone(),
        device_id: "test-device".to_string(),
        boot_id: "test-boot".to_string(),
        workspace_ensurer: ensurer.clone(),
        router: router.clone(),
        job_engine: Arc::new(JobEngine::new("test-boot", dir.path().join("job-output"))),
        mcp_sessions: Arc::new(
            xihe_runtime::mcp_session::McpSessionManager::new().expect("session manager for tests"),
        ),
        terminals: Arc::new(xihe_runtime::terminal::TerminalManager::new()),
        sandbox_backend: Arc::new(xihe_runtime::backend::DockerBackend::new(
            ensurer.clone(),
            manager.clone(),
            router.clone(),
        )),
        lifecycle,
        checkpoints: Arc::new(xihe_runtime::checkpoint_api::CheckpointService::new(
            dir.path(),
        )),
        ready: Arc::new(AtomicBool::new(true)),
        imports: Arc::new(crate::import_job::ImportManager::new()),
        workspace_event_watchers: crate::workspace_events::WorkspaceEventWatchers::default(),
        lease_revocations: Arc::new(xihe_runtime::run_lease::RevocationStore::in_memory()),
    });
    RootedApp {
        app,
        ws_id,
        _dir: dir,
    }
}

// MCP file tools must honour rootId; there is no primary-root fallback.

/// No rootId and no frozen working root fails closed: there is no "fall back
/// to the primary root" wire, and root[0] is never read implicitly.
#[tokio::test]
async fn test_mcp_list_directory_without_root_id_fails_closed() {
    let primary = tempfile::tempdir().expect("primary root");
    let second = tempfile::tempdir().expect("second root");
    std::fs::write(primary.path().join("primary-only.txt"), "p").unwrap();
    std::fs::write(second.path().join("second-only.txt"), "s").unwrap();
    let rooted = rooted_app(
        &primary.path().to_string_lossy(),
        Some(&second.path().to_string_lossy()),
    )
    .await;
    let tool = XiheRuntime::new(
        &rooted.ws_id,
        "",
        SecurityProfile::Strict,
        rooted.app.router.clone(),
    );
    // match, not expect_err: the Ok side (Json<DirectoryListing>) has no Debug.
    let error = match tool
        .list_directory(Parameters(ListDirectoryRequest {
            path: ".".into(),
            root_id: None,
        }))
        .await
    {
        Ok(_) => panic!("no rootId must not fall back to a primary root"),
        Err(error) => error,
    };
    assert!(
        error.contains("ROOT_ID_REQUIRED"),
        "the missing working root must be explicit: {error}"
    );
}

/// An UNKNOWN rootId must fail, never degrade to the primary root: silently
/// serving the primary root under a second-root tab is a boundary lie.
#[tokio::test]
async fn test_mcp_list_directory_unknown_root_id_fails_closed() {
    let primary = tempfile::tempdir().expect("primary root");
    let rooted = rooted_app(&primary.path().to_string_lossy(), None).await;
    let tool = XiheRuntime::new(
        &rooted.ws_id,
        "",
        SecurityProfile::Strict,
        rooted.app.router.clone(),
    );
    // match, not expect_err: the Ok side (Json<DirectoryListing>) has no Debug,
    // and adding a production derive purely for a test assertion would make the
    // production type fit the test instead of the other way around.
    match tool
        .list_directory(Parameters(ListDirectoryRequest {
            path: ".".into(),
            root_id: Some("root-does-not-exist".into()),
        }))
        .await
    {
        Err(error) => assert!(
            !error.is_empty(),
            "the failure must carry a message, got an empty one"
        ),
        Ok(_) => panic!("unknown rootId must fail closed, not fall back to the primary root"),
    }
}

/// State ③: a declared non-primary root is actually READ from its own
/// host path — the file that only exists under root B must be listed.
#[tokio::test]
async fn test_mcp_list_directory_known_second_root_reads_that_root() {
    let primary = tempfile::tempdir().expect("primary root");
    let second = tempfile::tempdir().expect("second root");
    std::fs::write(primary.path().join("primary-only.txt"), "p").unwrap();
    std::fs::write(second.path().join("second-only.txt"), "s").unwrap();
    let rooted = rooted_app(
        &primary.path().to_string_lossy(),
        Some(&second.path().to_string_lossy()),
    )
    .await;
    let tool = XiheRuntime::new(
        &rooted.ws_id,
        "",
        SecurityProfile::Strict,
        rooted.app.router.clone(),
    );
    let listing = tool
        .list_directory(Parameters(ListDirectoryRequest {
            path: ".".into(),
            root_id: Some("root-b".into()),
        }))
        .await
        .expect("root-b must be served, not ignored");
    let names: Vec<&str> = listing.0.entries.iter().map(|e| e.name.as_str()).collect();
    assert!(
        names.contains(&"second-only.txt"),
        "root-b contents must be listed for rootId=root-b: {names:?}"
    );
    assert!(
        !names.contains(&"primary-only.txt"),
        "root-b must not be served from the primary root: {names:?}"
    );
}

/// The read twin of state ③, over a file tool rather than a listing tool.
#[tokio::test]
async fn test_mcp_read_file_known_second_root_reads_that_root() {
    let primary = tempfile::tempdir().expect("primary root");
    let second = tempfile::tempdir().expect("second root");
    std::fs::write(primary.path().join("shared.txt"), "from-primary").unwrap();
    std::fs::write(second.path().join("shared.txt"), "from-second").unwrap();
    let rooted = rooted_app(
        &primary.path().to_string_lossy(),
        Some(&second.path().to_string_lossy()),
    )
    .await;
    let tool = XiheRuntime::new(
        &rooted.ws_id,
        "",
        SecurityProfile::Strict,
        rooted.app.router.clone(),
    );
    let content = tool
        .read_file(Parameters(ReadFileRequest {
            path: "shared.txt".into(),
            root_id: Some("root-b".into()),
        }))
        .await
        .expect("root-b read must succeed");
    assert_eq!(
        content, "from-second",
        "rootId=root-b must read root B, not the primary root"
    );
}

/// Guard: every rootId-aware wire struct must actually expose the field.
/// A tool added without it would silently drop the caller's root hint.
#[test]
fn test_every_file_tool_request_accepts_root_id() {
    let samples = [serde_json::json!({"path": "p", "rootId": "r"})];
    let parsed: ReadFileRequest = serde_json::from_value(samples[0].clone()).unwrap();
    assert_eq!(
        parsed.root_id.as_deref(),
        Some("r"),
        "read_file must accept rootId"
    );
    let parsed: ListDirectoryRequest = serde_json::from_value(samples[0].clone()).unwrap();
    assert_eq!(
        parsed.root_id.as_deref(),
        Some("r"),
        "list_directory must accept rootId"
    );
    let parsed: GetFileInfoRequest = serde_json::from_value(samples[0].clone()).unwrap();
    assert_eq!(
        parsed.root_id.as_deref(),
        Some("r"),
        "get_file_info must accept rootId"
    );
    let with_pattern = serde_json::json!({"pattern": "x", "path": "p", "rootId": "r"});
    let parsed: GlobRequest = serde_json::from_value(with_pattern.clone()).unwrap();
    assert_eq!(
        parsed.root_id.as_deref(),
        Some("r"),
        "glob must accept rootId"
    );
    let parsed: GrepRequest = serde_json::from_value(with_pattern.clone()).unwrap();
    assert_eq!(
        parsed.root_id.as_deref(),
        Some("r"),
        "grep must accept rootId"
    );
    let ranged = serde_json::json!({"path": "p", "offset": 0, "limit": 1, "rootId": "r"});
    let parsed: ReadFileRangeRequest = serde_json::from_value(ranged).unwrap();
    assert_eq!(
        parsed.root_id.as_deref(),
        Some("r"),
        "read_file_range must accept rootId"
    );
}
