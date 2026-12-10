    struct TestCp {
        task: JoinHandle<()>,
    }

    impl Drop for TestCp {
        fn drop(&mut self) {
            self.task.abort();
        }
    }

    /// Create a targeted-spec test server and a cached workspace instance.
    async fn setup_ws() -> (Arc<AppState>, String, TempDir, TestCp) {
        setup_ws_with(serde_json::Value::Null, Some("windows-host"), false).await
    }

    /// PLAN-0639 D39-5: light variant — the spec carries `roots` and no Sandbox
    /// container is created. Root-aware guards (400 on unknown rootId, 501 on
    /// non-primary roots) exit before the executor dispatch, so these tests
    /// need no Docker.
    async fn setup_ws_light(roots: serde_json::Value) -> (Arc<AppState>, String, TempDir, TestCp) {
        setup_ws_with(roots, None, false).await
    }

    /// task-958: light variant with an explicit execution mode, so the support
    /// matrix can be exercised without a Sandbox container.
    async fn setup_ws_light_mode(
        roots: serde_json::Value,
        execution_mode: &str,
    ) -> (Arc<AppState>, String, TempDir, TestCp) {
        setup_ws_with(roots, Some(execution_mode), false).await
    }

    async fn setup_ws_with(
        roots: serde_json::Value,
        execution_mode: Option<&str>,
        with_container: bool,
    ) -> (Arc<AppState>, String, TempDir, TestCp) {
        let dir = TempDir::new().unwrap();
        let ws_id = uuid::Uuid::new_v4().to_string();
        let workspace_path =
            xihe_runtime::storage::resolve_host_path(dir.path().to_str().unwrap(), &ws_id, &ws_id)
                .await
                .unwrap();
        tokio::fs::create_dir_all(&workspace_path).await.unwrap();
        let resolved_roots = if roots.is_null() {
            serde_json::json!([{
                "rootId": ws_id,
                "hostPath": workspace_path.to_string_lossy(),
                "access": "write",
            }])
        } else {
            roots.clone()
        };
        let hash = "a".repeat(64);
        let route_path = format!("/internal/v1/runtime/workspaces/{ws_id}/execution-spec");
        let mut spec_body = serde_json::json!({
            "workspaceId": ws_id,
            "generation": 1,
            "sandboxSpecHash": hash,
            "sandboxSpec": {"profile": "strict"},
            "storageBackend": "host_directory",
            "storageRef": ws_id,
            "roots": resolved_roots,
        });
        if let Some(mode) = execution_mode {
            spec_body["executionMode"] = serde_json::Value::String(mode.to_string());
            // A windows-host/windows-mxc spec is direct_attach and must carry hostPath.
            spec_body["storageMode"] = serde_json::Value::String("direct_attach".to_string());
            let host_path = spec_body["roots"]
                .get(0)
                .and_then(|root| root.get("hostPath"))
                .and_then(serde_json::Value::as_str)
                .map(str::to_string)
                .unwrap_or_else(|| dir.path().to_string_lossy().into_owned());
            spec_body["hostPath"] = serde_json::Value::String(host_path);
        }
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let address = listener.local_addr().unwrap();
        let route_body = spec_body.clone();
        let router = axum::Router::new()
            .route(
                &route_path,
                axum::routing::get(move || {
                    let body = route_body.clone();
                    async move { axum::Json(body) }
                }),
            )
            .fallback(|| async { StatusCode::NOT_FOUND });
        let task = tokio::spawn(async move {
            axum::serve(listener, router)
                .await
                .expect("targeted-spec test server should stay running");
        });

        let registry = Arc::new(WorkspaceRegistry::new());
        let lifecycle = Arc::new(xihe_runtime::lifecycle::Lifecycle::new(
            registry.clone(),
            Arc::new(xihe_runtime::lifecycle::WorkspaceOperationLock::new()),
        ));
        lifecycle
            .register_ready(
                &ws_id,
                workspace_path.to_str().unwrap(),
                xihe_runtime::sandbox::SecurityProfile::Strict,
                1,
                &hash,
            )
            .await
            .expect("seed workspace as ready");
        let manager = Arc::new(Mutex::new(WorkspaceManager::new()));
        let workspace_ensurer = Arc::new(WorkspaceEnsurer::new(
            lifecycle,
            manager.clone(),
            ExecutionSpecClient::new(&format!("http://{address}"), "test-token"),
            Some(dir.path().to_path_buf()),
        ));
        // PLAN-0345 T2.3: read/list/stat now go through the executor router,
        // which runs inside a real Sandbox container. Create the container bound
        // to the workspace tempdir so the exec-based handlers can serve ops
        // (V6/V7 want real-container evidence, not host-direct shortcuts).
        if with_container {
            manager
                .lock()
                .await
                .create_workspace(
                    &ws_id,
                    workspace_path.to_str().unwrap(),
                    xihe_runtime::sandbox::SecurityProfile::Strict,
                    "xihe/workspace:latest",
                )
                .await
                .expect("test sandbox container must start");
        }
        let router = Arc::new(WorkspaceExecutionRouter::new(
            workspace_ensurer.clone(),
            manager.clone(),
            registry.clone(),
            Arc::new(xihe_runtime::job_engine::JobEngine::new(
                "test-boot",
                dir.path().join("router-job-output"),
            )),
        ));
        let lifecycle = Arc::new(xihe_runtime::lifecycle::Lifecycle::new(
            registry.clone(),
            Arc::new(xihe_runtime::lifecycle::WorkspaceOperationLock::new()),
        ));
        let app = Arc::new(AppState {
            registry: registry.clone(),
            manager: manager.clone(),
            device_id: "test-device".to_string(),
            boot_id: uuid::Uuid::new_v4().to_string(),
            ready: Arc::new(AtomicBool::new(true)),
            workspace_ensurer: workspace_ensurer.clone(),
            router: router.clone(),
            mcp_sessions: Arc::new(
                xihe_runtime::mcp_session::McpSessionManager::new()
                    .expect("session manager for tests"),
            ),
            terminals: Arc::new(xihe_runtime::terminal::TerminalManager::new()),
            sandbox_backend: Arc::new(xihe_runtime::backend::DockerBackend::new(
                workspace_ensurer.clone(),
                manager.clone(),
                router.clone(),
            )),
            lifecycle,
            job_engine: Arc::new(xihe_runtime::job_engine::JobEngine::new(
                "test-boot",
                dir.path().join("job-output"),
            )),
            checkpoints: Arc::new(xihe_runtime::checkpoint_api::CheckpointService::new(
                dir.path(),
            )),
            imports: Arc::new(crate::import_job::ImportManager::new()),
            workspace_event_watchers: crate::workspace_events::WorkspaceEventWatchers::default(),
            lease_revocations: Arc::new(xihe_runtime::run_lease::RevocationStore::in_memory()),
        });
        (app, ws_id, dir, TestCp { task })
    }

    // ---- task-77: filename search over REST ----

    async fn search_http(
        app: Arc<AppState>,
        ws_id: String,
        mut body: serde_json::Value,
    ) -> (StatusCode, serde_json::Value) {
        body["rootId"] = serde_json::Value::String(ws_id.clone());
        let request = axum::http::Request::builder()
            .method(axum::http::Method::POST)
            .uri(format!(
                "/internal/v1/runtime/workspaces/{ws_id}/files/search"
            ))
            .header(axum::http::header::CONTENT_TYPE, "application/json")
            .header(
                xihe_runtime::runtime_auth::INBOUND_HEADER,
                xihe_runtime::runtime_auth::TEST_INBOUND_TOKEN,
            )
            .body(Body::from(body.to_string()))
            .expect("search request");
        let response = tower::ServiceExt::oneshot(crate::build_app_router(&app), request)
            .await
            .expect("infallible router");
        let status = response.status();
        let bytes = to_bytes(response.into_body(), usize::MAX)
            .await
            .expect("response body");
        let json: serde_json::Value = serde_json::from_slice(&bytes).unwrap_or(Value::Null);
        (status, json)
    }

    /// The endpoint must exist on the REAL router (not just as a handler fn):
    /// a registered route answers 200 with the documented shape.
    #[tokio::test]
    async fn test_files_search_endpoint_is_routed_and_answers_shape() {
        let (app, ws_id, _dir, _cp) = setup_ws().await;
        let ws = app.registry.get(&ws_id).await.unwrap();
        let root = std::path::PathBuf::from(&ws.workspace_path);
        fs::write_file_binary("alpha-report.md", b"a", &ws.workspace_path)
            .await
            .unwrap();
        std::fs::write(root.join("Beta-Report.TXT"), "b").unwrap();
        std::fs::write(root.join("unrelated.log"), "c").unwrap();

        let (status, body) = search_http(
            app.clone(),
            ws_id.clone(),
            serde_json::json!({"query": "report"}),
        )
        .await;
        assert_eq!(status, StatusCode::OK, "body = {body}");
        assert!(body["items"].is_array(), "items must be an array");
        assert_eq!(body["truncated"], false);
        assert!(body["ignoredSkipped"].is_number());
        assert!(body["ignoredRules"].is_array());
        assert!(body["scannedFiles"].is_number());
        assert!(
            body["elapsedMs"].is_number(),
            "elapsedMs must be measured, not omitted"
        );
        let names: Vec<&str> = body["items"]
            .as_array()
            .unwrap()
            .iter()
            .map(|i| i["name"].as_str().unwrap())
            .collect();
        assert!(names.contains(&"alpha-report.md"), "names = {names:?}");
        assert!(
            names.contains(&"Beta-Report.TXT"),
            "case-insensitive: {names:?}"
        );
        assert!(!names.contains(&"unrelated.log"));
        for item in body["items"].as_array().unwrap() {
            assert!(item["path"].is_string(), "each item needs a path");
            assert!(item["isDir"].is_boolean(), "each item needs isDir");
        }
    }

    /// Card criterion ③, over real HTTP: a file that EXISTS on disk but sits
    /// inside a `.gitignore`d area is not returned, and the response names the
    /// rule responsible — so "not found" is explainable rather than data loss.
    #[tokio::test]
    async fn test_files_search_reports_ignored_file_over_http() {
        let (app, ws_id, _dir, _cp) = setup_ws().await;
        let ws = app.registry.get(&ws_id).await.unwrap();
        let root = std::path::PathBuf::from(&ws.workspace_path);
        std::fs::write(root.join(".gitignore"), "ignored-area/\n").unwrap();
        std::fs::create_dir(root.join("ignored-area")).unwrap();
        std::fs::write(root.join("ignored-area").join("report-hidden.md"), "h").unwrap();
        std::fs::write(root.join("report-visible.md"), "v").unwrap();
        // The hidden file really exists:
        assert!(root.join("ignored-area").join("report-hidden.md").exists());

        let (status, body) = search_http(app, ws_id, serde_json::json!({"query": "report"})).await;
        assert_eq!(status, StatusCode::OK, "body = {body}");
        let names: Vec<&str> = body["items"]
            .as_array()
            .unwrap()
            .iter()
            .map(|i| i["name"].as_str().unwrap())
            .collect();
        assert!(names.contains(&"report-visible.md"), "names = {names:?}");
        assert!(
            !names.contains(&"report-hidden.md"),
            "a gitignored file must not be returned: {names:?}"
        );
        assert!(
            body["ignoredSkipped"].as_u64().unwrap() > 0,
            "the ignore surface must be visible over HTTP: {body}"
        );
        assert!(
            body["ignoredRules"]
                .as_array()
                .unwrap()
                .iter()
                .any(|r| r["pattern"] == "ignored-area/"),
            "the rule that hid the file must be named: {body}"
        );
    }

    /// Card criterion ④, over real HTTP: the limit must surface `truncated`.
    #[tokio::test]
    async fn test_files_search_truncation_over_http() {
        let (app, ws_id, _dir, _cp) = setup_ws().await;
        let ws = app.registry.get(&ws_id).await.unwrap();
        let root = std::path::PathBuf::from(&ws.workspace_path);
        for n in 0..5 {
            std::fs::write(root.join(format!("report-{n}.md")), "x").unwrap();
        }

        let (status, body) = search_http(
            app,
            ws_id,
            serde_json::json!({"query": "report", "limit": 2}),
        )
        .await;
        assert_eq!(status, StatusCode::OK, "body = {body}");
        assert_eq!(body["items"].as_array().unwrap().len(), 2);
        assert_eq!(body["truncated"], true, "limit hit must be visible: {body}");
        assert!(
            body["elapsedMs"].is_number(),
            "elapsedMs must be reported even when truncated: {body}"
        );
    }

    /// Card criterion ⑥: the endpoint must reject an empty query instead of
    /// returning the entire tree (which would look like a working search).
    #[tokio::test]
    async fn test_files_search_rejects_non_directory_start() {
        let (app, ws_id, _dir, _cp) = setup_ws().await;
        let ws = app.registry.get(&ws_id).await.unwrap();
        fs::write_file_binary("plain.txt", b"p", &ws.workspace_path)
            .await
            .unwrap();
        let (status, body) = search_http(
            app,
            ws_id,
            serde_json::json!({"query": "plain", "path": "plain.txt"}),
        )
        .await;
        assert_eq!(status, StatusCode::BAD_REQUEST, "body = {body}");
    }

    #[tokio::test]
    async fn test_read_write_roundtrip() {
        let (app, ws_id, _dir, _cp) = setup_ws().await;

        // Write a file directly via the fs module to validate the workspace works
        let ws = app.registry.get(&ws_id).await.unwrap();
        fs::write_file_binary("hello.txt", b"Hello, REST!", &ws.workspace_path)
            .await
            .unwrap();

        // Now call the handler
        let state = State(app);
        let path = Path(ws_id.clone());
        let json = Json(ReadFileRestRequest {
            path: "hello.txt".into(),
            max_bytes: None,
            root_id: Some(ws_id),
        });
        let result = handle_read_file(state, path, json).await.unwrap();
        assert!(result.found);
        assert_eq!(result.content, "Hello, REST!");
        assert!(!result.truncated);
    }

    // PLAN-0427 T2.1: absence answers 200 {found:false}; an existing but
    // empty file answers 200 {found:true, content:""} — the two must differ.
    #[tokio::test]
    async fn test_read_missing_file_returns_found_false() {
        let (app, ws_id, _dir, _cp) = setup_ws().await;

        let state = State(app);
        let path = Path(ws_id.clone());
        let json = Json(ReadFileRestRequest {
            path: "does-not-exist.txt".into(),
            max_bytes: None,
            root_id: Some(ws_id),
        });
        let result = handle_read_file(state, path, json).await.unwrap();
        assert!(!result.found, "missing file must answer found:false");
        assert_eq!(result.content, "");
        assert!(!result.truncated);
    }

    #[tokio::test]
    async fn test_read_empty_file_returns_found_true() {
        let (app, ws_id, _dir, _cp) = setup_ws().await;

        let ws = app.registry.get(&ws_id).await.unwrap();
        fs::write_file_binary("empty.txt", b"", &ws.workspace_path)
            .await
            .unwrap();

        let state = State(app);
        let path = Path(ws_id.clone());
        let json = Json(ReadFileRestRequest {
            path: "empty.txt".into(),
            max_bytes: None,
            root_id: Some(ws_id),
        });
        let result = handle_read_file(state, path, json).await.unwrap();
        assert!(result.found, "empty file must answer found:true");
        assert_eq!(result.content, "");
    }

    #[tokio::test]
    async fn test_workspace_not_found() {
        let (app, _own_ws_id, _dir, _cp) = setup_ws().await;

        let state = State(app);
        let path = Path("ws-nonexistent".to_string());
        let json = Json(ReadFileRestRequest {
            path: "x.txt".into(),
            max_bytes: None,
            root_id: Some("root-test".into()),
        });
        let result = handle_read_file(state, path, json).await;
        match result {
            Err((status, _)) => assert_eq!(status, StatusCode::NOT_FOUND),
            Ok(_) => panic!("expected 404 but got OK"),
        }
    }

    #[tokio::test]
    async fn test_write_binary_handler() {
        let (app, ws_id, _dir, _cp) = setup_ws().await;

        // URL-encoded path "test/hello.txt"
        let state = State(app);
        let query = Query(WriteBinaryQuery { root_id: Some(ws_id.clone()) });
        let path = Path((ws_id, "test%2Fhello.txt".to_string()));
        let body = Body::from("Hello, Binary!");
        let result = handle_write_binary(state, path, query, body).await.unwrap();
        assert!(
            result
                .get("message")
                .and_then(|v| v.as_str())
                .unwrap()
                .contains("Written")
        );
    }

    #[tokio::test]
    async fn test_write_binary_without_root_id_fails_closed() {
        let (app, ws_id, _dir, _cp) = setup_ws().await;
        let state = State(app);
        let path = Path((ws_id, "rootless.txt".to_string()));
        let query = Query(WriteBinaryQuery { root_id: None });

        let error = handle_write_binary(state, path, query, Body::from("nope"))
            .await
            .expect_err("a rootless binary write must fail closed");

        assert_eq!(error.0, StatusCode::BAD_REQUEST);
        assert_eq!(error.1.0["code"], "ROOT_ID_REQUIRED");
    }

    #[tokio::test]
    async fn test_write_binary_rejects_parent_traversal_inside_explicit_root() {
        let (app, ws_id, _dir, _cp) = setup_ws().await;
        let state = State(app);
        let path = Path((ws_id.clone(), "..%2Fescape.txt".to_string()));
        let query = Query(WriteBinaryQuery { root_id: Some(ws_id) });

        let error = handle_write_binary(state, path, query, Body::from("nope"))
            .await
            .expect_err("parent traversal must stay outside the declared root");

        assert_eq!(error.0, StatusCode::FORBIDDEN);
        assert_eq!(error.1.0["code"], "FORBIDDEN");
    }

    #[tokio::test]
    async fn test_max_bytes_truncation() {
        let (app, ws_id, _dir, _cp) = setup_ws().await;

        // Write a 100-byte file via fs
        let ws = app.registry.get(&ws_id).await.unwrap();
        let content = "A".repeat(100);
        fs::write_file_binary("large.txt", content.as_bytes(), &ws.workspace_path)
            .await
            .unwrap();

        // Read with max_bytes=10
        let state = State(app);
        let path = Path(ws_id.clone());
        let json = Json(ReadFileRestRequest {
            path: "large.txt".into(),
            max_bytes: Some(10),
            root_id: Some(ws_id),
        });
        let result = handle_read_file(state, path, json).await.unwrap();
        assert_eq!(result.content.len(), 10);
        assert!(result.truncated);
    }

    #[tokio::test]
    async fn test_list_directory_handler() {
        let (app, ws_id, _dir, _cp) = setup_ws().await;

        // Write two files via fs
        let ws = app.registry.get(&ws_id).await.unwrap();
        fs::write_file_binary("a.txt", b"data", &ws.workspace_path)
            .await
            .unwrap();
        fs::write_file_binary("b.txt", b"data", &ws.workspace_path)
            .await
            .unwrap();

        // List via handler
        let state = State(app);
        let path = Path(ws_id.clone());
        let json = Json(RootFileRequest {
            path: ".".into(),
            root_id: Some(ws_id),
        });
        let result = handle_list_directory(state, path, json).await.unwrap();
        let names: Vec<&str> = result.entries.iter().map(|e| e.name.as_str()).collect();
        assert!(names.contains(&"a.txt"));
        assert!(names.contains(&"b.txt"));
    }

    // PLAN-274 §3.2: mutations share the Sandbox executor. Without a Docker
    // container these handlers fail closed (503); success is covered by
    // Docker-backed Host E2E, not by host-direct unit tests.
    #[tokio::test]
    async fn test_delete_file_handler() {
        let (app, ws_id, _dir, _cp) = setup_ws().await;

        // Write via fs so the file exists on the host.
        let ws = app.registry.get(&ws_id).await.unwrap();
        fs::write_file_binary("del.txt", b"to delete", &ws.workspace_path)
            .await
            .unwrap();

        // Delete via handler goes through the Sandbox executor (PLAN-274); the
        // test sandbox container is running, so the delete must succeed and the
        // file be gone afterwards (no host-direct fallback exists).
        let state = State(app);
        let path = Path(ws_id.clone());
        let json = Json(RootFileRequest {
            path: "del.txt".into(),
            root_id: Some(ws_id),
        });
        let _ = handle_delete_file(state, path, json)
            .await
            .expect("executor delete must succeed with the test container running");
        assert!(
            fs::read_file("del.txt", &ws.workspace_path).await.is_err(),
            "deleted file must be gone from WorkspaceStorage"
        );
    }

    #[tokio::test]
    async fn test_mkdir_handler() {
        let (app, ws_id, _dir, _cp) = setup_ws().await;
        let ws = app.registry.get(&ws_id).await.unwrap();

        let state = State(app);
        let path = Path(ws_id.clone());
        let json = Json(RootFileRequest {
            path: "sub/dir".into(),
            root_id: Some(ws_id),
        });
        let _ = handle_mkdir(state, path, json)
            .await
            .expect("executor mkdir must succeed with the test container running");
        let info = fs::get_file_info("sub/dir", &ws.workspace_path).unwrap();
        assert!(
            info.is_dir,
            "created directory must exist in WorkspaceStorage"
        );
    }

    #[tokio::test]
    async fn test_stat_handler() {
        let (app, ws_id, _dir, _cp) = setup_ws().await;

        // Write via fs
        let ws = app.registry.get(&ws_id).await.unwrap();
        fs::write_file_binary("metrics.txt", b"metrics data", &ws.workspace_path)
            .await
            .unwrap();

        // Stat via handler
        let state = State(app);
        let path = Path(ws_id.clone());
        let json = Json(RootFileRequest {
            path: "metrics.txt".into(),
            root_id: Some(ws_id),
        });
        let result = handle_stat(state, path, json).await.unwrap();
        assert_eq!(result.name, "metrics.txt");
        assert!(!result.is_dir);
    }

    #[tokio::test]
    async fn test_binary_write_and_stat() {
        let (app, ws_id, _dir, _cp) = setup_ws().await;

        // Write via handler
        let state = State(app.clone());
        let path = Path((ws_id.clone(), "binary.bin".to_string()));
        let query = Query(WriteBinaryQuery { root_id: Some(ws_id.clone()) });
        let bin_data: Vec<u8> = vec![0x00, 0x01, 0x02, 0xFF, 0xFE];
        let body = Body::from(bin_data.clone());
        let _ = handle_write_binary(state, path, query, body).await.unwrap();

        // Stat via handler
        let state = State(app);
        let path = Path(ws_id.clone());
        let json = Json(RootFileRequest {
            path: "binary.bin".into(),
            root_id: Some(ws_id),
        });
        let result = handle_stat(state, path, json).await.unwrap();
        assert_eq!(result.size as usize, bin_data.len());
    }

    // ---- PLAN-0639 D39-5: rootId on REST file endpoints ----

    /// Unknown rootId fails closed with 400 before any filesystem access —
    /// 先定根 never guesses a boundary.
    #[tokio::test]
    async fn test_read_unknown_root_id_fails_closed_400() {
        let primary = TempDir::new().unwrap();
        let (app, ws_id, _dir, _cp) = setup_ws_light(serde_json::json!([
            {"rootId": "ws-primary", "hostPath": primary.path().to_string_lossy()},
        ]))
        .await;

        let state = State(app);
        let path = Path(ws_id);
        let json = Json(ReadFileRestRequest {
            path: "x.txt".into(),
            max_bytes: None,
            root_id: Some("root-unknown".into()),
        });
        let result = handle_read_file(state, path, json).await;
        match result {
            Err((status, Json(body))) => {
                assert_eq!(status, StatusCode::BAD_REQUEST);
                assert_eq!(body["code"], "INVALID_REQUEST");
            }
            Ok(_) => panic!("unknown rootId must fail closed, not resolve"),
        }
    }

    /// PLAN-0639 M7 (VM12): a well-known non-primary root resolves its boundary and
    /// is now **served** for reads (it used to answer the write gate's 501, which
    /// made declared-root files unopenable in the UI). The remaining 501 is the
    /// execution-mode gate (`PER_ROOT_READ_UNSUPPORTED`, e.g. docker), which is
    /// a different code on purpose so the two failures stay distinguishable.
    #[tokio::test]
    async fn test_read_non_primary_root_is_routed_not_write_gated() {
        let primary = TempDir::new().unwrap();
        let root_b = TempDir::new().unwrap();
        let (app, ws_id, _dir, _cp) = setup_ws_light(serde_json::json!([
            {"rootId": "ws-primary", "hostPath": primary.path().to_string_lossy()},
            {"rootId": "root-b", "hostPath": root_b.path().to_string_lossy()},
        ]))
        .await;

        let state = State(app);
        let path = Path(ws_id);
        let json = Json(ReadFileRestRequest {
            path: "x.txt".into(),
            max_bytes: None,
            root_id: Some("root-b".into()),
        });
        match handle_read_file(state, path, json).await {
            Err((status, Json(body))) => {
                assert_eq!(status, StatusCode::NOT_IMPLEMENTED);
                assert_eq!(
                    body["code"], "PER_ROOT_READ_UNSUPPORTED",
                    "reads must not fall back to the write gate: {body}"
                );
            }
            Ok(Json(result)) => assert!(
                !result.found,
                "a served non-primary read must answer found:false for a missing file"
            ),
        }
    }

    /// task-958 (R50/R54/R55): `windows-host` has no primary/secondary split.
    /// Each declared root resolves against its own host path, and the read AND
    /// write round-trip must land in the selected root.
    #[tokio::test]
    async fn test_windows_host_multi_root_read_write_matrix() {
        let primary = TempDir::new().unwrap();
        let root_b = TempDir::new().unwrap();
        let (app, ws_id, _dir, _cp) = setup_ws_light_mode(
            serde_json::json!([
                {"rootId": "ws-primary", "hostPath": primary.path().to_string_lossy()},
                {"rootId": "root-b", "hostPath": root_b.path().to_string_lossy()},
            ]),
            "windows-host",
        )
        .await;

        // ---- declared root write (bytes) ----
        let state = State(app.clone());
        let path = Path((ws_id.clone(), "from-root-b.txt".to_string()));
        let query = Query(WriteBinaryQuery {
            root_id: Some("root-b".into()),
        });
        let body = Body::from("root-b-bytes");
        let _ = handle_write_binary(state, path, query, body).await.unwrap();
        assert_eq!(
            std::fs::read_to_string(root_b.path().join("from-root-b.txt")).unwrap(),
            "root-b-bytes",
            "declared-root write must land in root B, not the primary root"
        );
        assert!(!primary.path().join("from-root-b.txt").exists());

        // ---- declared root read ----
        let state = State(app.clone());
        let path = Path(ws_id.clone());
        let json = Json(ReadFileRestRequest {
            path: "from-root-b.txt".into(),
            max_bytes: None,
            root_id: Some("root-b".into()),
        });
        let result = handle_read_file(state, path, json).await.unwrap();
        assert!(result.found);
        assert_eq!(result.content, "root-b-bytes");

        // ---- declared root mkdir + delete ----
        let state = State(app.clone());
        let path = Path(ws_id.clone());
        let json = Json(RootFileRequest {
            path: "new-dir".into(),
            root_id: Some("root-b".into()),
        });
        let _ = handle_mkdir(state, path, json).await.unwrap();
        assert!(root_b.path().join("new-dir").is_dir());
        assert!(!primary.path().join("new-dir").exists());

        let state = State(app.clone());
        let path = Path(ws_id.clone());
        let json = Json(RootFileRequest {
            path: "from-root-b.txt".into(),
            root_id: Some("root-b".into()),
        });
        let _ = handle_delete_file(state, path, json).await.unwrap();
        assert!(!root_b.path().join("from-root-b.txt").exists());
    }

    /// task-958/task-979: a mode that still cannot address a declared root
    /// (`docker`) must answer the explicit 501 code instead of silently writing
    /// to the primary root. MXC is no longer in that set: it grants every
    /// declared root and routes the file worker by `rootId`.
    /// (Docker roots are not reachable here: CP refuses to declare them at all,
    /// see WorkspaceBackendPolicy.requireRootCountSupported; its runtime code is
    /// pinned by the unit matrix in `executor.rs`.)
    #[tokio::test]
    async fn test_declared_root_write_docker_fails_closed_501() {
        // No explicit executionMode = the historical docker default; the
        // declared-root gate must still answer 501 before any dispatch.
        for mode in ["docker-default"] {
            let primary = TempDir::new().unwrap();
            let root_b = TempDir::new().unwrap();
            let (app, ws_id, _dir, _cp) = setup_ws_light(serde_json::json!([
                {"rootId": "ws-primary", "hostPath": primary.path().to_string_lossy()},
                {"rootId": "root-b", "hostPath": root_b.path().to_string_lossy()},
            ]))
            .await;

            let state = State(app);
            let path = Path(ws_id);
            let json = Json(RootFileRequest {
                path: "new-dir".into(),
                root_id: Some("root-b".into()),
            });
            match handle_mkdir(state, path, json).await {
                Err((status, Json(body))) => {
                    assert_eq!(status, StatusCode::NOT_IMPLEMENTED, "mode={mode}");
                    assert_eq!(
                        body["code"], "PER_ROOT_EXECUTION_UNSUPPORTED",
                        "mode={mode}"
                    );
                    assert!(
                        body["detail"]
                            .as_str()
                            .unwrap_or("")
                            .contains("PER_ROOT_WRITE_UNSUPPORTED"),
                        "mode={mode} body={body}"
                    );
                }
                Ok(_) => panic!("declared-root writes must fail closed on mode={mode}"),
            }
            assert!(!root_b.path().join("new-dir").exists(), "mode={mode}");
        }
    }
