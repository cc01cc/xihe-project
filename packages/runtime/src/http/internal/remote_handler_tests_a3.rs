pub(crate) async fn test_state(cp_url: &str) -> Arc<AppState> {
    test_state_with_backend(cp_url, None).await
}

async fn test_state_with_backend(
    cp_url: &str,
    sandbox_backend: Option<Arc<dyn SandboxBackend>>,
) -> Arc<AppState> {
    let registry = Arc::new(WorkspaceRegistry::new());
    let manager = Arc::new(Mutex::new(WorkspaceManager::new()));
    let lifecycle = Arc::new(xihe_runtime::lifecycle::Lifecycle::new(
        registry.clone(),
        Arc::new(xihe_runtime::lifecycle::WorkspaceOperationLock::new()),
    ));
    let client = xihe_runtime::hydrate::ExecutionSpecClient::new(cp_url, "test-token");
    let ensurer = Arc::new(WorkspaceEnsurer::from_env_with_client(
        lifecycle.clone(),
        manager.clone(),
        client,
    ));
    let router = Arc::new(WorkspaceExecutionRouter::new(
        ensurer.clone(),
        manager.clone(),
        registry.clone(),
        Arc::new(xihe_runtime::job_engine::JobEngine::new(
            "test-boot",
            std::env::temp_dir().join("xihe-runtime-router-job-output"),
        )),
    ));
    let sandbox_backend = sandbox_backend.unwrap_or_else(|| {
        Arc::new(DockerBackend::new(
            ensurer.clone(),
            manager.clone(),
            router.clone(),
        ))
    });
    Arc::new(AppState {
        registry: registry.clone(),
        manager: manager.clone(),
        device_id: "test-device".to_string(),
        boot_id: uuid::Uuid::new_v4().to_string(),
        workspace_ensurer: ensurer.clone(),
        router: router.clone(),
        job_engine: Arc::new(xihe_runtime::job_engine::JobEngine::new(
            "test-boot",
            std::env::temp_dir().join("xihe-runtime-test-job-output"),
        )),
        mcp_sessions: Arc::new(
            McpSessionManager::new().expect("mcp session manager (docker) for tests"),
        ),
        terminals: Arc::new(xihe_runtime::terminal::TerminalManager::new()),
        sandbox_backend,
        lifecycle: lifecycle.clone(),
        // Checkpoint tests replace this with a tempdir-scoped service; other
        // tests never touch the host root.
        checkpoints: Arc::new(CheckpointService::new(std::env::temp_dir())),
        ready: Arc::new(AtomicBool::new(true)),
        imports: Arc::new(ImportManager::new()),
        workspace_event_watchers: WorkspaceEventWatchers::default(),
        lease_revocations: Arc::new(xihe_runtime::run_lease::RevocationStore::in_memory()),
    })
}

fn delete_request(ws_id: &str) -> AxumJson<DeleteWorkspaceRequest> {
    AxumJson(DeleteWorkspaceRequest {
        ws_id: ws_id.to_string(),
    })
}

async fn delete_workspace(
    app: Arc<AppState>,
    ws_id: &str,
) -> Result<AxumJson<DeleteWorkspaceResponse>, (StatusCode, AxumJson<serde_json::Value>)> {
    delete_workspace_handler(State(app), delete_request(ws_id)).await
}

#[tokio::test]
async fn delete_busy_returns_conflict_without_lifecycle_or_backend_mutation() {
    let cp_url = cp_stub().await;
    let backend = Arc::new(FakeSandboxBackend::default());
    let backend_trait: Arc<dyn SandboxBackend> = backend.clone();
    let app = test_state_with_backend(&cp_url, Some(backend_trait)).await;
    app.lifecycle
        .register_ready(TEST_WS, "/tmp/ws-test", SecurityProfile::Strict, 1, "hash")
        .await
        .unwrap();
    let initial_state = app.lifecycle.current(TEST_WS).await;
    let guard = app.lifecycle.operation_lock().lock(TEST_WS).await;

    let request = Request::builder()
        .method(axum::http::Method::POST)
        .uri("/internal/v1/runtime/workspaces/delete")
        .header(
            xihe_runtime::runtime_auth::INBOUND_HEADER,
            xihe_runtime::runtime_auth::TEST_INBOUND_TOKEN,
        )
        .header(axum::http::header::CONTENT_TYPE, "application/json")
        .body(Body::from(
            serde_json::json!({"workspaceId": TEST_WS}).to_string(),
        ))
        .expect("delete request");
    let response = tower::ServiceExt::oneshot(build_app_router(&app), request)
        .await
        .expect("infallible router");
    let status = response.status();
    let body = to_bytes(response.into_body(), usize::MAX)
        .await
        .expect("response body");
    let body: serde_json::Value = serde_json::from_slice(&body).expect("JSON error body");

    assert_eq!(status, StatusCode::CONFLICT);
    assert_eq!(body["code"], "WORKSPACE_BUSY");
    assert_eq!(app.lifecycle.current(TEST_WS).await, initial_state);
    assert_eq!(backend.destroy_calls.load(Ordering::SeqCst), 0);
    drop(guard);
}

#[tokio::test]
async fn materialize_during_destroying_keeps_existing_conflict_contract() {
    let cp_url = cp_stub().await;
    let backend = Arc::new(FakeSandboxBackend::default());
    let backend_trait: Arc<dyn SandboxBackend> = backend.clone();
    let app = test_state_with_backend(&cp_url, Some(backend_trait)).await;
    app.lifecycle
        .transition(
            TEST_WS,
            xihe_runtime::lifecycle::LifecycleState::Destroying,
            None,
        )
        .await
        .unwrap();

    let (status, AxumJson(body)) =
        workspace_materialize_handler(Path(TEST_WS.to_string()), State(app.clone()))
            .await
            .unwrap_err();

    assert_eq!(status, StatusCode::CONFLICT);
    assert_eq!(body["code"], "WORKSPACE_DESTROYING");
    assert_eq!(
        app.registry.status(TEST_WS).await.unwrap().state,
        xihe_runtime::gateway::MaterializationState::Destroying
    );
    assert_eq!(backend.destroy_calls.load(Ordering::SeqCst), 0);
    assert!(app.manager.lock().await.list_workspaces().is_empty());
}

#[tokio::test]
async fn materialize_busy_does_not_write_materializing_status() {
    let cp_url = cp_stub().await;
    let backend = Arc::new(FakeSandboxBackend::default());
    let backend_trait: Arc<dyn SandboxBackend> = backend.clone();
    let app = test_state_with_backend(&cp_url, Some(backend_trait)).await;
    app.lifecycle
        .register_ready(TEST_WS, "/tmp/ws-test", SecurityProfile::Strict, 1, "hash")
        .await
        .unwrap();
    let initial_state = app.lifecycle.current(TEST_WS).await;
    let _guard = app.lifecycle.operation_lock().lock(TEST_WS).await;

    let (status, AxumJson(body)) =
        workspace_materialize_handler(Path(TEST_WS.to_string()), State(app.clone()))
            .await
            .unwrap_err();

    assert_eq!(status, StatusCode::CONFLICT);
    assert_eq!(body["code"], "WORKSPACE_BUSY");
    assert_eq!(app.lifecycle.current(TEST_WS).await, initial_state);
    assert_eq!(backend.destroy_calls.load(Ordering::SeqCst), 0);
}

#[tokio::test]
async fn materialize_busy_does_not_trust_stale_materializing_marker() {
    let cp_url = cp_stub().await;
    let backend = Arc::new(FakeSandboxBackend::default());
    let backend_trait: Arc<dyn SandboxBackend> = backend.clone();
    let app = test_state_with_backend(&cp_url, Some(backend_trait)).await;
    app.lifecycle.begin_materialize(TEST_WS).await;
    let _guard = app.lifecycle.operation_lock().lock(TEST_WS).await;

    let (status, AxumJson(body)) =
        workspace_materialize_handler(Path(TEST_WS.to_string()), State(app.clone()))
            .await
            .unwrap_err();

    assert_eq!(status, StatusCode::CONFLICT);
    assert_eq!(body["code"], "WORKSPACE_BUSY");
    assert_eq!(
        app.registry.status(TEST_WS).await.unwrap().state,
        xihe_runtime::gateway::MaterializationState::Materializing
    );
    assert_eq!(backend.destroy_calls.load(Ordering::SeqCst), 0);
}

#[tokio::test]
async fn materialize_handler_404_after_delete_preserves_released_status() {
    let cp_url = cp_stub().await;
    let backend = Arc::new(FakeSandboxBackend::default());
    let backend_trait: Arc<dyn SandboxBackend> = backend.clone();
    let app = test_state_with_backend(&cp_url, Some(backend_trait)).await;
    app.lifecycle.complete_destroy("ws-missing").await;

    let (status, AxumJson(body)) =
        workspace_materialize_handler(Path("ws-missing".to_string()), State(app.clone()))
            .await
            .expect("async materialization trigger is accepted");
    assert_eq!(status, StatusCode::ACCEPTED);
    assert_eq!(body["state"], "released");

    let _operation_guard = app.lifecycle.operation_lock().lock("ws-missing").await;
    assert!(app.registry.get("ws-missing").await.is_none());
    assert_eq!(
        app.registry.status("ws-missing").await.unwrap().state,
        xihe_runtime::gateway::MaterializationState::Released
    );
    assert_eq!(backend.destroy_calls.load(Ordering::SeqCst), 0);
}
