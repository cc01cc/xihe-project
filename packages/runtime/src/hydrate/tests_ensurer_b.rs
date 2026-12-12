/// A hostPath without an explicit root declaration is not routable.
#[tokio::test]
async fn declared_roots_rejects_host_path_only_legacy_specs() {
    let mut server = Server::new_async().await;
    let hash = "a".repeat(64);
    let body = serde_json::json!({
        "workspaceId": "ws-1",
        "generation": 1,
        "sandboxSpecHash": hash,
        "sandboxSpec": {"profile": "strict"},
        "storageBackend": "host_directory",
        "storageRef": "ws-1",
        "storageMode": "direct_attach",
        "hostPath": "C:/ws/legacy",
        "executionMode": "windows-host",
    })
    .to_string();
    let mock = server
        .mock("GET", "/internal/v1/runtime/workspaces/ws-1/execution-spec")
        .with_status(200)
        .with_header("content-type", "application/json")
        .with_body(body)
        .create_async()
        .await;

    let host_root = tempfile::tempdir().unwrap();
    let registry = Arc::new(WorkspaceRegistry::new());
    let ensurer = WorkspaceEnsurer::new(
        test_lifecycle(&registry),
        Arc::new(Mutex::new(WorkspaceManager::new())),
        ExecutionSpecClient::new(&server.url(), "test-token"),
        Some(host_root.path().to_path_buf()),
    );

    let error = ensurer
        .declared_roots("ws-1")
        .await
        .expect_err("hostPath must not synthesize a root");
    assert!(matches!(error, RuntimeError::InvalidExecutionSpec { .. }));
    mock.assert_async().await;
}

/// An empty roots list is not a declaration, even when hostPath exists.
#[test]
fn declared_root_list_rejects_empty_roots_even_with_host_path() {
    let mut spec = valid_spec();
    spec.storage_mode = "direct_attach".to_string();
    spec.execution_mode = "windows-host".to_string();
    spec.roots = Some(Vec::new());
    spec.host_path = Some("C:/ws/legacy".to_string());
    let error = declared_root_list(&spec).expect_err("empty roots must fail closed");
    assert!(matches!(error, RuntimeError::InvalidExecutionSpec { .. }));
}

/// Empty roots plus no hostPath is a hard error, not a panic and not an
/// invented boundary.
#[test]
fn declared_root_list_fails_closed_for_empty_roots_without_host_path() {
    let mut spec = valid_spec();
    spec.storage_mode = "direct_attach".to_string();
    spec.execution_mode = "windows-host".to_string();
    spec.roots = Some(Vec::new());
    spec.host_path = None;
    let error =
        declared_root_list(&spec).expect_err("empty roots without hostPath must fail closed");
    assert!(
        matches!(error, RuntimeError::InvalidExecutionSpec { .. }),
        "got {error}"
    );
}

/// The CP's `[]` reaches declared_roots as a hard failure.
#[tokio::test]
async fn declared_roots_rejects_empty_roots_array() {
    let mut server = Server::new_async().await;
    let hash = "a".repeat(64);
    let body = serde_json::json!({
        "workspaceId": "ws-1",
        "generation": 1,
        "sandboxSpecHash": hash,
        "sandboxSpec": {"profile": "strict"},
        "storageBackend": "host_directory",
        "storageRef": "ws-1",
        "storageMode": "direct_attach",
        "hostPath": "C:/ws/legacy",
        "roots": [],
        "executionMode": "windows-host",
    })
    .to_string();
    let mock = server
        .mock("GET", "/internal/v1/runtime/workspaces/ws-1/execution-spec")
        .with_status(200)
        .with_header("content-type", "application/json")
        .with_body(body)
        .create_async()
        .await;

    let host_root = tempfile::tempdir().unwrap();
    let registry = Arc::new(WorkspaceRegistry::new());
    let ensurer = WorkspaceEnsurer::new(
        test_lifecycle(&registry),
        Arc::new(Mutex::new(WorkspaceManager::new())),
        ExecutionSpecClient::new(&server.url(), "test-token"),
        Some(host_root.path().to_path_buf()),
    );

    let error = ensurer
        .declared_roots("ws-1")
        .await
        .expect_err("empty roots must fail closed");
    assert!(matches!(error, RuntimeError::InvalidExecutionSpec { .. }));
    mock.assert_async().await;
}

/// A spec that declares neither roots nor hostPath fails
/// closed instead of inventing a boundary.
#[tokio::test]
async fn declared_roots_fails_closed_when_spec_declares_no_roots() {
    let mut server = Server::new_async().await;
    let hash = "a".repeat(64);
    let mock = server
        .mock("GET", "/internal/v1/runtime/workspaces/ws-1/execution-spec")
        .with_status(200)
        .with_header("content-type", "application/json")
        .with_body(spec_body("ws-1", 1, &hash))
        .create_async()
        .await;

    let host_root = tempfile::tempdir().unwrap();
    let registry = Arc::new(WorkspaceRegistry::new());
    let ensurer = WorkspaceEnsurer::new(
        test_lifecycle(&registry),
        Arc::new(Mutex::new(WorkspaceManager::new())),
        ExecutionSpecClient::new(&server.url(), "test-token"),
        Some(host_root.path().to_path_buf()),
    );

    let error = ensurer
        .declared_roots("ws-1")
        .await
        .expect_err("spec without roots/hostPath must fail closed");
    assert!(
        matches!(error, RuntimeError::InvalidExecutionSpec { .. }),
        "got {error}"
    );
    mock.assert_async().await;
}

/// Unknown workspace ids fail closed (no silent fallback).
#[tokio::test]
async fn identity_check_fails_closed_on_unknown_workspace() {
    let mut server = Server::new_async().await;
    let mock = server
        .mock(
            "GET",
            "/internal/v1/runtime/workspaces/ws-missing/execution-spec",
        )
        .with_status(404)
        .create_async()
        .await;

    let registry = Arc::new(WorkspaceRegistry::new());
    let ensurer = WorkspaceEnsurer::new(
        test_lifecycle(&registry),
        Arc::new(Mutex::new(WorkspaceManager::new())),
        ExecutionSpecClient::new(&server.url(), "test-token"),
        None,
    );

    let error = ensurer
        .ensure_workspace_identity("ws-missing")
        .await
        .unwrap_err();
    assert!(
        matches!(error, RuntimeError::ExecutionSpecNotFound(_)),
        "unexpected error: {error}"
    );
    mock.assert_async().await;
}

#[tokio::test]
async fn materialize_after_destroy_404_keeps_released_status() {
    let mut server = Server::new_async().await;
    let mock = server
        .mock("GET", "/internal/v1/runtime/workspaces/ws-1/execution-spec")
        .with_status(404)
        .create_async()
        .await;

    let registry = Arc::new(WorkspaceRegistry::new());
    let lifecycle = test_lifecycle(&registry);
    lifecycle.complete_destroy("ws-1").await;
    let ensurer = WorkspaceEnsurer::new(
        lifecycle,
        Arc::new(Mutex::new(WorkspaceManager::new())),
        ExecutionSpecClient::new(&server.url(), "test-token"),
        None,
    );

    let error = ensurer
        .ensure_workspace_materialized("ws-1")
        .await
        .unwrap_err();
    assert!(matches!(error, RuntimeError::ExecutionSpecNotFound(_)));
    assert!(registry.get("ws-1").await.is_none());
    assert_eq!(
        registry.status("ws-1").await.unwrap().state,
        MaterializationState::Released
    );
    mock.assert_async().await;
}

#[tokio::test]
async fn materialization_holds_shared_operation_lock_through_cp_fetch() {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap();
    let started = Arc::new(Notify::new());
    let (release_tx, release_rx) = oneshot::channel();
    let gate = GatedNotFound {
        started: started.clone(),
        release: Arc::new(Mutex::new(Some(release_rx))),
    };
    let app = Router::new()
        .route(
            "/internal/v1/runtime/workspaces/{workspace_id}/execution-spec",
            get(gated_not_found),
        )
        .with_state(gate);
    let server = tokio::spawn(async move {
        axum::serve(listener, app).await.unwrap();
    });

    let registry = Arc::new(WorkspaceRegistry::new());
    let lifecycle = test_lifecycle(&registry);
    let manager = Arc::new(Mutex::new(WorkspaceManager::new()));
    let ensurer = Arc::new(WorkspaceEnsurer::new(
        lifecycle.clone(),
        manager.clone(),
        ExecutionSpecClient::new(&format!("http://{address}"), "test-token"),
        None,
    ));
    let materializing =
        tokio::spawn(async move { ensurer.ensure_workspace_materialized("ws-1").await });

    started.notified().await;
    assert!(matches!(
        lifecycle.operation_lock().try_lock("ws-1"),
        Err(RuntimeError::WorkspaceBusy { .. })
    ));
    release_tx.send(()).unwrap();

    assert!(matches!(
        materializing.await.unwrap(),
        Err(RuntimeError::ExecutionSpecNotFound(_))
    ));
    assert!(lifecycle.operation_lock().try_lock("ws-1").is_ok());
    assert!(manager.lock().await.list_workspaces().is_empty());

    server.abort();
    assert!(server.await.unwrap_err().is_cancelled());
}

/// Unsafe workspace ids are rejected before any CP lookup.
#[tokio::test]
async fn identity_check_rejects_unsafe_workspace_id() {
    let registry = Arc::new(WorkspaceRegistry::new());
    let ensurer = WorkspaceEnsurer::new(
        test_lifecycle(&registry),
        Arc::new(Mutex::new(WorkspaceManager::new())),
        ExecutionSpecClient::new("http://127.0.0.1:9", "test-token"),
        None,
    );

    let error = ensurer
        .ensure_workspace_identity("../evil")
        .await
        .unwrap_err();
    assert!(
        matches!(error, RuntimeError::InvalidExecutionSpec { .. }),
        "unexpected error: {error}"
    );
}

/// A total materialization timeout marks the workspace
/// failed with the effective value and its source, without needing Docker.
#[tokio::test]
async fn materialization_timeout_marks_failed_with_signature() {
    let mut server = Server::new_async().await;
    let body = spec_body("ws-timeout", 1, &"a".repeat(64));
    let mock = server
        .mock(
            "GET",
            "/internal/v1/runtime/workspaces/ws-timeout/execution-spec",
        )
        .with_status(200)
        .with_header("content-type", "application/json")
        .with_chunked_body(move |writer| {
            std::thread::sleep(Duration::from_millis(2000));
            writer.write_all(body.as_bytes())?;
            Ok(())
        })
        .create_async()
        .await;

    let host_root = tempfile::tempdir().unwrap();
    let registry = Arc::new(WorkspaceRegistry::new());
    let ensurer = WorkspaceEnsurer::new(
        test_lifecycle(&registry),
        Arc::new(Mutex::new(WorkspaceManager::new())),
        ExecutionSpecClient::new(&server.url(), "test-token"),
        Some(host_root.path().to_path_buf()),
    )
    .with_materialize_timeout(Duration::from_millis(300));

    let error = ensurer
        .ensure_workspace_materialized("ws-timeout")
        .await
        .unwrap_err();
    let detail = error.to_string();
    assert!(
        detail.contains("timed out after"),
        "unexpected error: {detail}"
    );
    assert!(
        detail.contains("source=injected"),
        "unexpected error: {detail}"
    );

    let status = registry.status("ws-timeout").await.expect("status entry");
    assert_eq!(status.state, MaterializationState::Failed);
    mock.assert_async().await;
}
