// job_engine_route_tests 的第 一 段（自 `main.rs` 原样搬移，task-1262 刀 7）。
//
// 由 `main.rs` 的 `mod job_engine_route_tests` 内 `include!` 拼接 ⇒ 作用域不变
// （`use super::*` 仍指 crate 根），用例体零改动。

    use super::{
        AppState, GetFileInfoRequest, GlobRequest, GrepRequest, JobStartRequest, JobStatusRequest,
        ListDirectoryRequest, ReadFileRangeRequest, ReadFileRequest, XiheRuntime,
        job_engine_problem, job_output_projection, job_snapshot_projection,
        workspace_job_cancel_handler, workspace_job_capabilities_handler,
        workspace_job_cleanup_handler, workspace_job_output_handler, workspace_job_start_handler,
        workspace_job_status_handler,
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
                xihe_runtime::mcp_session::McpSessionManager::new()
                    .expect("session manager for tests"),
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

    /// task-85: boots a direct-attach (`windows-host`) workspace whose spec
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
                xihe_runtime::mcp_session::McpSessionManager::new()
                    .expect("session manager for tests"),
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

    // ---- task-85: MCP file tools must honour rootId (D39-5 boundary) ----

    /// State ①: no rootId → primary root, byte-identical to the pre-0639 wire.
    #[tokio::test]
    async fn test_mcp_list_directory_without_root_id_reads_primary_root() {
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
                root_id: None,
            }))
            .await
            .expect("primary listing must succeed");
        let names: Vec<&str> = listing.0.entries.iter().map(|e| e.name.as_str()).collect();
        assert!(names.contains(&"primary-only.txt"), "names = {names:?}");
        assert!(
            !names.contains(&"second-only.txt"),
            "no rootId means primary: {names:?}"
        );
    }

    /// State ②: an UNKNOWN rootId must FAIL, never degrade to the primary root.
    /// This is the regression that made the ui-10 e2e red: silently serving the
    /// primary root under a second-root tab is a boundary lie (D39-5).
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
            "root-b must not be served from the primary root (D39-5): {names:?}"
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
    /// A tool added later without it would silently drop the caller root hint,
    /// which is exactly the defect task-85 fixed.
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

    /// Backward compatibility: the field is optional on the wire.
    #[test]
    fn test_file_tool_requests_still_parse_without_root_id() {
        let parsed: ListDirectoryRequest = serde_json::from_value(serde_json::json!({"path": "p"}))
            .expect("a legacy caller sends no rootId and must keep working");
        assert!(parsed.root_id.is_none());
        let parsed: ReadFileRangeRequest =
            serde_json::from_value(serde_json::json!({"path": "p", "offset": null, "limit": null}))
                .expect("legacy ranged read");
        assert!(parsed.root_id.is_none());
    }

    /// Behavioral coverage for the remaining rootId-aware tools. Each asserts the
    /// ROOT-SELECTION effect (root B content, never the primary root), so a future
    /// edit that drops the rootId branch in that specific tool turns that tool's
    /// own test red.
    #[tokio::test]
    async fn test_mcp_get_file_info_known_second_root_reads_that_root() {
        let primary = tempfile::tempdir().expect("primary root");
        let second = tempfile::tempdir().expect("second root");
        std::fs::write(primary.path().join("only-primary.txt"), "p").unwrap();
        std::fs::write(second.path().join("only-second.txt"), "s").unwrap();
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
        let info = tool
            .get_file_info(Parameters(GetFileInfoRequest {
                path: "only-second.txt".into(),
                root_id: Some("root-b".into()),
            }))
            .await
            .expect("root-b stat must succeed");
        assert_eq!(info.0.name, "only-second.txt");
        assert!(!info.0.is_dir);
    }

    #[tokio::test]
    async fn test_mcp_glob_known_second_root_matches_that_root() {
        let primary = tempfile::tempdir().expect("primary root");
        let second = tempfile::tempdir().expect("second root");
        std::fs::write(primary.path().join("alpha-primary.md"), "p").unwrap();
        std::fs::write(second.path().join("beta-second.md"), "s").unwrap();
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
        let results = tool
            .glob(Parameters(GlobRequest {
                pattern: "**/*.md".into(),
                path: ".".into(),
                root_id: Some("root-b".into()),
            }))
            .await
            .expect("root-b glob must succeed");
        let joined = results.0.matches.join(",");
        assert!(
            joined.contains("beta-second.md"),
            "root-b glob must see root B: {joined}"
        );
        assert!(
            !joined.contains("alpha-primary.md"),
            "root-b glob must not be served from the primary root: {joined}"
        );
    }

    #[tokio::test]
    async fn test_mcp_grep_known_second_root_searches_that_root() {
        let primary = tempfile::tempdir().expect("primary root");
        let second = tempfile::tempdir().expect("second root");
        std::fs::write(primary.path().join("p.txt"), "needle-in-primary").unwrap();
        std::fs::write(second.path().join("s.txt"), "needle-in-second").unwrap();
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
        let results = tool
            .grep(Parameters(GrepRequest {
                pattern: "needle-in-second".into(),
                path: ".".into(),
                root_id: Some("root-b".into()),
            }))
            .await
            .expect("root-b grep must succeed");
        assert!(
            results
                .0
                .matches
                .iter()
                .any(|m| m.content.contains("needle-in-second")),
            "root-b grep must search root B: {:?}",
            results.0.matches
        );
    }

    #[tokio::test]
    async fn test_mcp_read_file_range_known_second_root_reads_that_root() {
        let primary = tempfile::tempdir().expect("primary root");
        let second = tempfile::tempdir().expect("second root");
        std::fs::write(primary.path().join("ranged.txt"), "primary-line\n").unwrap();
        std::fs::write(second.path().join("ranged.txt"), "second-line\n").unwrap();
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
        let read = tool
            .read_file_range(Parameters(ReadFileRangeRequest {
                path: "ranged.txt".into(),
                offset: None,
                limit: None,
                root_id: Some("root-b".into()),
            }))
            .await
            .expect("root-b ranged read must succeed");
        // read_file_range renders line numbers ("1 | second-line"), so assert on
        // the selected root's CONTENT rather than on the exact wire rendering.
        assert!(
            read.0.content.contains("second-line"),
            "rootId=root-b must read root B for ranged reads too: {:?}",
            read.0.content
        );
        assert!(
            !read.0.content.contains("primary-line"),
            "ranged read must not be served from the primary root: {:?}",
            read.0.content
        );
    }

    async fn body_json(response: axum::response::Response) -> serde_json::Value {
        let bytes = axum::body::to_bytes(response.into_body(), usize::MAX)
            .await
            .expect("read body");
        serde_json::from_slice(&bytes).expect("json body")
    }

    #[test]
    fn snapshot_projection_keeps_cp_keys_and_hides_transport_details() {
        let snapshot = xihe_runtime::job_engine::JobSnapshot {
            status: JobStatus::TimedOut,
            exit_code: Some(1),
            started_at: Some("2026-09-21T10:00:00.000Z".to_string()),
            finished_at: Some("2026-09-21T10:01:00.000Z".to_string()),
            stdout_bytes: 12,
            stderr_bytes: 3,
            truncated: true,
            cleanup_status: "not_started".to_string(),
        };
        let projected = job_snapshot_projection("job-1", &snapshot);
        assert_eq!(projected["jobId"], "job-1");
        assert_eq!(projected["status"], "timeout", "timed_out folds to timeout");
        assert_eq!(projected["exitCode"], 1);
        assert_eq!(projected["createdAt"], projected["startedAt"]);
        assert_eq!(projected["truncated"], true);
        assert_eq!(projected["cleanupStatus"], "not_started");
        for forbidden in [
            "pid",
            "wrapperPid",
            "policyPath",
            "mxcTier",
            "policyArtifact",
        ] {
            assert!(
                projected.get(forbidden).is_none(),
                "projection leaked {forbidden}"
            );
        }
    }

    #[test]
    fn output_and_problem_projection_shapes() {
        let chunk = xihe_runtime::job_engine::OutputChunk {
            stream: "stdout".to_string(),
            offset: 0,
            next_offset: 4,
            size_bytes: 4,
            truncated: false,
            data: "data".to_string(),
        };
        let projected = job_output_projection(&chunk);
        assert_eq!(projected["available"], true);
        assert_eq!(projected["nextOffset"], 4);
        assert_eq!(projected["data"], "data");

        let (status, _) = job_engine_problem(xihe_runtime::job_engine::JobEngineError::NotFound);
        assert_eq!(status, StatusCode::NOT_FOUND);
        let (status, _) = job_engine_problem(
            xihe_runtime::job_engine::JobEngineError::InvalidPath("outside grants".to_string()),
        );
        assert_eq!(status, StatusCode::BAD_GATEWAY);
    }

    #[tokio::test]
    async fn direct_attach_job_routes_use_the_engine_end_to_end() {
        let DirectAttachApp {
            app,
            ws_id,
            dir,
            _server,
        } = direct_attach_app().await;
        let job_id = uuid::Uuid::new_v4().to_string();

        let started = workspace_job_start_handler(
            Path(ws_id.clone()),
            State(app.clone()),
            axum::Json(JobStartRequest {
                job_id: job_id.clone(),
                command: "cmd".to_string(),
                args: vec!["/C".to_string(), "echo engine-route & exit 0".to_string()],
                timeout_secs: 30,
                cwd: None,
                env: None,
                env_allowlist: Vec::new(),
                root_grants: None,
                working_root_id: Some(ws_id.clone()),
            }),
        )
        .await
        .expect("start job");
        assert_eq!(started.0, StatusCode::ACCEPTED);
        let start_body = body_json(started.1.into_response()).await;
        assert_eq!(start_body["jobId"], job_id);
        assert_eq!(start_body["runtimeJobId"], job_id);
        assert_eq!(start_body["bootId"], "test-boot");

        // Idempotent re-start must not spawn a second process.
        let again = workspace_job_start_handler(
            Path(ws_id.clone()),
            State(app.clone()),
            axum::Json(JobStartRequest {
                job_id: job_id.clone(),
                command: "cmd".to_string(),
                args: vec!["/C".to_string(), "exit 0".to_string()],
                timeout_secs: 30,
                cwd: None,
                env: None,
                env_allowlist: Vec::new(),
                root_grants: None,
                working_root_id: Some(ws_id.clone()),
            }),
        )
        .await
        .expect("re-start job");
        assert_eq!(again.0, StatusCode::ACCEPTED);

        // Poll status until terminal; the wire status must be a CP-recognised
        // literal (succeeded/cancelled/timeout/orphaned).
        let mut status = String::new();
        for _ in 0..200 {
            let response = workspace_job_status_handler(
                Path(ws_id.clone()),
                State(app.clone()),
                axum::Json(JobStatusRequest {
                    job_id: job_id.clone(),
                }),
            )
            .await
            .expect("status");
            let body = body_json(response.into_response()).await;
            status = body["status"].as_str().unwrap_or_default().to_string();
            if matches!(
                status.as_str(),
                "succeeded" | "failed" | "cancelled" | "timeout"
            ) {
                break;
            }
            tokio::time::sleep(std::time::Duration::from_millis(25)).await;
        }
        assert_eq!(status, "succeeded");

        let output = workspace_job_output_handler(
            Path(ws_id.clone()),
            State(app.clone()),
            axum::Json(super::JobOutputRequest {
                job_id: job_id.clone(),
                stream: Some("stdout".to_string()),
                offset: Some(0),
                limit: None,
            }),
        )
        .await
        .expect("output");
        let output_body = body_json(output.into_response()).await;
        assert_eq!(output_body["available"], true);
        assert!(
            output_body["data"]
                .as_str()
                .unwrap_or_default()
                .contains("engine-route"),
            "captured stdout: {output_body}"
        );

        let cancelled = workspace_job_cancel_handler(
            Path(ws_id.clone()),
            State(app.clone()),
            axum::Json(JobStatusRequest {
                job_id: job_id.clone(),
            }),
        )
        .await
        .expect("cancel");
        let cancel_body = body_json(cancelled.into_response()).await;
        assert_eq!(cancel_body["outcome"], "already_terminal");
        assert_eq!(cancel_body["changed"], false);

        let cleanup = workspace_job_cleanup_handler(
            Path(ws_id.clone()),
            State(app.clone()),
            axum::Json(JobStatusRequest {
                job_id: job_id.clone(),
            }),
        )
        .await
        .expect("cleanup");
        let cleanup_body = body_json(cleanup.into_response()).await;
        assert_eq!(cleanup_body["outcome"], "completed");
        assert!(
            !app.job_engine
                .output_root()
                .join(job_id.replace(['/', '\\', ':'], "_"))
                .exists()
        );

        let missing = workspace_job_status_handler(
            Path(ws_id),
            State(app),
            axum::Json(JobStatusRequest {
                job_id: "missing".to_string(),
            }),
        )
        .await
        .expect_err("missing job must 404");
        assert_eq!(missing.0, StatusCode::NOT_FOUND);
        drop(dir);
    }

    #[tokio::test]
    async fn run_scoped_job_requires_a_frozen_working_root() {
        let DirectAttachApp {
            app,
            ws_id,
            dir: _dir,
            _server,
        } = direct_attach_app().await;

        let error = workspace_job_start_handler(
            Path(ws_id.clone()),
            State(app),
            axum::Json(JobStartRequest {
                job_id: uuid::Uuid::new_v4().to_string(),
                command: "cmd".to_string(),
                args: vec!["/C".to_string(), "exit 0".to_string()],
                timeout_secs: 30,
                cwd: None,
                env: None,
                env_allowlist: Vec::new(),
                root_grants: Some(vec![RootGrant {
                    root_id: ws_id.clone(),
                    access: RootAccess::Write,
                }]),
                working_root_id: None,
            }),
        )
        .await
        .expect_err("a run-scoped job without a working root must fail closed");

        assert_eq!(error.0, StatusCode::BAD_REQUEST);
        let body = &error.1.0;
        let code = body["code"].as_str().unwrap_or_default();
        let detail = body["detail"].as_str().unwrap_or_default();
        assert!(
            code == "ROOT_ID_REQUIRED" || detail.contains("ROOT_ID_REQUIRED"),
            "missing working root must be explicit: {body}"
        );
    }

    #[tokio::test]
    async fn run_scoped_job_executes_with_a_frozen_working_root() {
        let DirectAttachApp {
            app,
            ws_id,
            dir: _dir,
            _server,
        } = direct_attach_app().await;
        let job_id = uuid::Uuid::new_v4().to_string();

        let started = workspace_job_start_handler(
            Path(ws_id.clone()),
            State(app.clone()),
            axum::Json(JobStartRequest {
                job_id: job_id.clone(),
                command: "cmd".to_string(),
                args: vec!["/C".to_string(), "echo run-scoped-root & exit 0".to_string()],
                timeout_secs: 30,
                cwd: None,
                env: None,
                env_allowlist: Vec::new(),
                root_grants: Some(vec![RootGrant {
                    root_id: ws_id.clone(),
                    access: RootAccess::Write,
                }]),
                working_root_id: Some(ws_id.clone()),
            }),
        )
        .await
        .expect("run-scoped job with a frozen working root must start");
        assert_eq!(started.0, StatusCode::ACCEPTED);

        let mut status = String::new();
        for _ in 0..200 {
            let response = workspace_job_status_handler(
                Path(ws_id.clone()),
                State(app.clone()),
                axum::Json(JobStatusRequest {
                    job_id: job_id.clone(),
                }),
            )
            .await
            .expect("status");
            let body = body_json(response.into_response()).await;
            status = body["status"].as_str().unwrap_or_default().to_string();
            if matches!(
                status.as_str(),
                "succeeded" | "failed" | "cancelled" | "timeout"
            ) {
                break;
            }
            tokio::time::sleep(std::time::Duration::from_millis(25)).await;
        }
        assert_eq!(status, "succeeded");
    }

    /// BL-568: `XIHE_MXC_EXECUTABLE` is process-global, so tests that pin it must
    /// serialise — the BL-262 rule enforced by `packages/xhkit/src/gates/check-test-global-state.mts`.
    static PROCESS_LOCK: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

    /// The executable `process_guard::probe_mxc` falls back to when the override is
    /// unset (`process_guard.rs:686-687`).
    const MXC_FALLBACK_EXECUTABLE: &str = "wxc-exec.exe";

    /// Pins `XIHE_MXC_EXECUTABLE` to one branch's value and restores the previous
    /// value on drop (also while unwinding), so branches cannot leak into each other
    /// or into a sibling test.
    struct MxcExecutablePin {
        previous: Option<std::ffi::OsString>,
    }

    #[allow(unsafe_code)]
    impl MxcExecutablePin {
        // test-global-state: allow — only constructed by callers that hold PROCESS_LOCK.
        fn set(value: &std::path::Path) -> Self {
            let previous = std::env::var_os("XIHE_MXC_EXECUTABLE");
            // Edition 2024: env mutation is unsafe; the process-wide value is written
            // only while PROCESS_LOCK is held, and restored on drop.
            unsafe {
                std::env::set_var("XIHE_MXC_EXECUTABLE", value);
            }
            Self { previous }
        }
    }

    #[allow(unsafe_code)]
    impl Drop for MxcExecutablePin {
        // test-global-state: allow — restoration half of `set`, same lock contract.
        fn drop(&mut self) {
            // Edition 2024: env mutation is unsafe (see `set`).
            unsafe {
                match self.previous.take() {
                    Some(previous) => std::env::set_var("XIHE_MXC_EXECUTABLE", previous),
                    None => std::env::remove_var("XIHE_MXC_EXECUTABLE"),
                }
            }
        }
    }

    // BL-568: on a host **without** a usable MXC the `--bin xihe-runtime` route tests
    // below go red by design — the branch really is unverified there, and a skip would
    // disguise that as a pass. CI without MXC must not run this target
    // (`test:runtime` / `--bin xihe-runtime`); the default gates are `--lib`.
    /// The executable the implementation would probe, **if this host can actually
    /// answer `--probe`** — the same criterion the product uses
    /// (`process_guard.rs:686-687` plus a successful probe run), not "is the env var
    /// set". `None` means the available branch is unverifiable here, which the caller
    /// must treat as a failure rather than a skip (BL-568).
    fn mxc_executable_answering_probe() -> Option<std::path::PathBuf> {
        // task-1050: probe and launch share `mxc_install`'s resolver. The old version
        // enumerated its own candidates and let the OS/PATH resolve a bare
        // `wxc-exec.exe`, which `resolve_from` (literal `is_file`) then rejected after
        // the pin wrote it into the env.
        debug_assert_eq!(
            MXC_FALLBACK_EXECUTABLE,
            xihe_runtime::mxc_install::WXC_EXEC_NAME
        );
        xihe_runtime::mxc_install::resolve_answering_probe()
    }

