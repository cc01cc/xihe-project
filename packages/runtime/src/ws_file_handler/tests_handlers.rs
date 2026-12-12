pub(crate) struct TestCp {
    task: JoinHandle<()>,
}

impl Drop for TestCp {
    fn drop(&mut self) {
        self.task.abort();
    }
}

/// Create a targeted-spec test server and a cached workspace instance.
pub(crate) async fn setup_ws() -> (Arc<AppState>, String, TempDir, TestCp) {
    setup_ws_with(serde_json::Value::Null, Some("windows-host"), false).await
}

/// Light variant: the spec carries `roots` and no Sandbox
/// container is created. Root-aware guards (400 on unknown rootId, 501 on
/// non-primary roots) exit before the executor dispatch, so these tests
/// need no Docker.
pub(crate) async fn setup_ws_light(
    roots: serde_json::Value,
) -> (Arc<AppState>, String, TempDir, TestCp) {
    setup_ws_with(roots, None, false).await
}

/// Light variant with an explicit execution mode, so the support
/// matrix can be exercised without a Sandbox container.
pub(crate) async fn setup_ws_light_mode(
    roots: serde_json::Value,
    execution_mode: &str,
) -> (Arc<AppState>, String, TempDir, TestCp) {
    setup_ws_with(roots, Some(execution_mode), false).await
}

pub(crate) async fn setup_ws_with(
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
    // Read/list/stat go through the executor router,
    // which runs inside a real Sandbox container. Create the container bound
    // to the workspace tempdir so the exec-based handlers can serve ops
    // (these tests want real-container evidence, not host-direct shortcuts).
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
            xihe_runtime::mcp_session::McpSessionManager::new().expect("session manager for tests"),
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

// ---- filename search over REST ----

pub(crate) async fn search_http(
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
pub(crate) async fn test_files_search_endpoint_is_routed_and_answers_shape() {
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

/// Over real HTTP: a file that EXISTS on disk but sits
/// inside a `.gitignore`d area is not returned, and the response names the
/// rule responsible — so "not found" is explainable rather than data loss.
#[tokio::test]
pub(crate) async fn test_files_search_reports_ignored_file_over_http() {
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

/// Over real HTTP: the limit must surface `truncated`.
#[tokio::test]
pub(crate) async fn test_files_search_truncation_over_http() {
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

/// The endpoint must reject an empty query instead of
/// returning the entire tree (which would look like a working search).
#[tokio::test]
pub(crate) async fn test_files_search_rejects_non_directory_start() {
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
pub(crate) async fn test_read_write_roundtrip() {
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

// Absence answers 200 {found:false}; an existing but
// empty file answers 200 {found:true, content:""} — the two must differ.
#[tokio::test]
pub(crate) async fn test_read_missing_file_returns_found_false() {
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
pub(crate) async fn test_read_empty_file_returns_found_true() {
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
