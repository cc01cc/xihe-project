
    fn test_lifecycle(registry: &Arc<WorkspaceRegistry>) -> Arc<Lifecycle> {
        Arc::new(Lifecycle::new(
            registry.clone(),
            Arc::new(WorkspaceOperationLock::new()),
        ))
    }

    fn valid_spec() -> WorkspaceExecutionSpec {
        WorkspaceExecutionSpec {
            workspace_id: "ws-1".to_string(),
            generation: 1,
            sandbox_spec_hash: "a".repeat(64),
            sandbox_spec: serde_json::json!({"profile": "strict"}),
            storage_backend: "host_directory".to_string(),
            storage_ref: "ws-1".to_string(),
            storage_mode: "managed_import".to_string(),
            host_path: None,
            roots: None,
            execution_mode: "docker".to_string(),
            isolation: None,
        }
    }

    fn spec_body(workspace_id: &str, generation: u64, hash: &str) -> String {
        serde_json::json!({
            "workspaceId": workspace_id,
            "generation": generation,
            "sandboxSpecHash": hash,
            "sandboxSpec": {"profile": "strict"},
            "storageBackend": "host_directory",
            "storageRef": workspace_id,
        })
        .to_string()
    }

    #[derive(Clone)]
    struct GatedNotFound {
        started: Arc<Notify>,
        release: Arc<Mutex<Option<oneshot::Receiver<()>>>>,
    }

    async fn gated_not_found(
        State(state): State<GatedNotFound>,
        Path(_workspace_id): Path<String>,
    ) -> axum::response::Response {
        state.started.notify_one();
        let release = state.release.lock().await.take();
        if let Some(release) = release {
            let _ = release.await;
        }
        (axum::http::StatusCode::NOT_FOUND, "not found").into_response()
    }

    #[test]
    fn execution_spec_validation_accepts_v1_host_directory() {
        let spec = valid_spec();
        assert!(spec.validate_for_workspace("ws-1").is_ok());
        assert_eq!(
            spec.security_profile("ws-1").unwrap(),
            SecurityProfile::Strict
        );
    }

    #[test]
    fn execution_spec_deserializes_direct_attach_camel_case_fields() {
        let spec: WorkspaceExecutionSpec = serde_json::from_value(serde_json::json!({
            "workspaceId": "ws-direct",
            "generation": 2,
            "sandboxSpecHash": "a".repeat(64),
            "sandboxSpec": {},
            "storageBackend": "host_directory",
            "storageRef": "ws-direct",
            "storageMode": "direct_attach",
            "hostPath": "C:/workspace",
            "executionMode": "windows-host"
        }))
        .expect("direct attach execution spec");
        assert_eq!(spec.storage_mode, "direct_attach");
        assert_eq!(spec.host_path.as_deref(), Some("C:/workspace"));
        assert_eq!(spec.execution_mode, "windows-host");
    }

    #[test]
    fn spec_root_access_defaults_to_read_and_accepts_explicit_write() {
        let spec: WorkspaceExecutionSpec = serde_json::from_value(serde_json::json!({
            "workspaceId": "ws-access",
            "generation": 2,
            "sandboxSpecHash": "a".repeat(64),
            "sandboxSpec": {},
            "storageBackend": "host_directory",
            "storageRef": "ws-access",
            "storageMode": "direct_attach",
            "hostPath": "C:/workspace",
            "executionMode": "windows-mxc",
            "roots": [
                {"rootId": "ws-access", "hostPath": "C:/workspace"},
                {"rootId": "root-write", "hostPath": "D:/workspace", "access": "write"}
            ]
        }))
        .expect("access execution spec");
        let roots = declared_root_list(&spec).expect("resolved roots");
        assert_eq!(roots.roots[0].access, RootAccess::Read);
        assert_eq!(roots.roots[1].access, RootAccess::Write);
        assert_eq!(roots.isolation, IsolationMode::Workspace);
    }

    #[test]
    fn spec_isolation_accepts_scoped_and_defaults_to_workspace() {
        let scoped: WorkspaceExecutionSpec = serde_json::from_value(serde_json::json!({
            "workspaceId": "ws-scoped",
            "generation": 2,
            "sandboxSpecHash": "a".repeat(64),
            "sandboxSpec": {},
            "storageBackend": "host_directory",
            "storageRef": "ws-scoped",
            "storageMode": "direct_attach",
            "hostPath": "C:/workspace",
            "executionMode": "windows-mxc",
            "isolation": "scoped"
        }))
        .expect("scoped execution spec");
        assert_eq!(scoped.isolation(), IsolationMode::Scoped);
        let legacy = valid_spec();
        assert_eq!(legacy.isolation(), IsolationMode::Workspace);
    }

    #[test]
    fn execution_spec_validation_rejects_drift_and_unknown_profile() {
        let mut spec = valid_spec();
        spec.sandbox_spec_hash = "bad".to_string();
        assert!(matches!(
            spec.validate_for_workspace("ws-1"),
            Err(RuntimeError::InvalidExecutionSpec { .. })
        ));

        let mut spec = valid_spec();
        spec.sandbox_spec_hash = "a".repeat(64);
        spec.sandbox_spec = serde_json::json!({"profile": "unknown"});
        assert!(matches!(
            spec.validate_for_workspace("ws-1"),
            Err(RuntimeError::InvalidExecutionSpec { .. })
        ));
    }

    #[tokio::test]
    async fn cache_hit_revalidates_against_targeted_execution_spec() {
        let mut server = Server::new_async().await;
        let hash = "a".repeat(64);
        let mock = server
            .mock("GET", "/internal/v1/runtime/workspaces/ws-1/execution-spec")
            .match_header("Authorization", "Bearer test-token")
            .with_status(200)
            .with_header("content-type", "application/json")
            .with_body(spec_body("ws-1", 1, &hash))
            .create_async()
            .await;

        let host_root = tempfile::tempdir().unwrap();
        let workspace_path =
            storage::resolve_host_path(host_root.path().to_str().unwrap(), "ws-1", "ws-1")
                .await
                .unwrap();
        let registry = Arc::new(WorkspaceRegistry::new());
        registry
            .register_with_spec(
                "ws-1",
                workspace_path.to_str().unwrap(),
                SecurityProfile::Strict,
                1,
                &hash,
            )
            .await;
        let manager = Arc::new(Mutex::new(WorkspaceManager::new()));
        let ensurer = WorkspaceEnsurer::new(
            test_lifecycle(&registry),
            manager,
            ExecutionSpecClient::new(&server.url(), "test-token"),
            Some(host_root.path().to_path_buf()),
        );

        let instance = ensurer.ensure_workspace_materialized("ws-1").await.unwrap();
        assert_eq!(instance.generation, 1);
        assert_eq!(instance.spec_hash, hash);
        assert_eq!(
            registry.status("ws-1").await.unwrap().state,
            MaterializationState::Ready
        );
        mock.assert_async().await;
    }

    #[tokio::test]
    async fn targeted_execution_spec_drift_reconciles_cached_workspace() {
        let mut server = Server::new_async().await;
        let old_hash = "a".repeat(64);
        let new_hash = "b".repeat(64);
        let mock = server
            .mock("GET", "/internal/v1/runtime/workspaces/ws-1/execution-spec")
            .with_status(200)
            .with_header("content-type", "application/json")
            .with_body(spec_body("ws-1", 2, &new_hash))
            .create_async()
            .await;

        let host_root = tempfile::tempdir().unwrap();
        let workspace_path =
            storage::resolve_host_path(host_root.path().to_str().unwrap(), "ws-1", "ws-1")
                .await
                .unwrap();
        let registry = Arc::new(WorkspaceRegistry::new());
        registry
            .register_with_spec(
                "ws-1",
                workspace_path.to_str().unwrap(),
                SecurityProfile::Strict,
                1,
                &old_hash,
            )
            .await;
        let ensurer = WorkspaceEnsurer::new(
            test_lifecycle(&registry),
            Arc::new(Mutex::new(WorkspaceManager::new())),
            ExecutionSpecClient::new(&server.url(), "test-token"),
            Some(host_root.path().to_path_buf()),
        );

        let instance = ensurer.ensure_workspace_materialized("ws-1").await.unwrap();
        assert_eq!(instance.generation, 2);
        assert_eq!(instance.spec_hash, new_hash);
        assert!(workspace_path.join(".xihe-sentinel").is_file());
        assert_eq!(
            registry.status("ws-1").await.unwrap().state,
            MaterializationState::Ready
        );
        mock.assert_async().await;
    }

    /// PLAN-242 M2: identity check passes on a valid spec without creating
    /// any container, registry entry, or sentinel file.
    #[tokio::test]
    async fn identity_check_passes_without_materializing_container() {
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

        ensurer.ensure_workspace_identity("ws-1").await.unwrap();
        assert!(registry.status("ws-1").await.is_none());
        mock.assert_async().await;
    }

    /// PLAN-0639 D39-5: declared_roots returns spec.roots verbatim (ordered).
    #[tokio::test]
    async fn declared_roots_reads_spec_roots_ordered() {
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
            "hostPath": "C:/ws/primary",
            "roots": [
                {"rootId": "ws-1", "hostPath": "C:/ws/primary"},
                {"rootId": "root-b", "hostPath": "D:/ws/root-b"},
            ],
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

        let roots = ensurer.declared_roots("ws-1").await.unwrap();
        assert_eq!(roots.isolation, IsolationMode::Workspace);
        assert_eq!(
            roots.paths(),
            vec![
                ("ws-1".to_string(), "C:/ws/primary".to_string()),
                ("root-b".to_string(), "D:/ws/root-b".to_string()),
            ]
        );
        assert!(roots.roots.iter().all(|root| root.access == RootAccess::Read));
        mock.assert_async().await;
    }

    /// task-1723: a scoped run's frozen grants replace the workspace root union.
    #[tokio::test]
    async fn declared_roots_applies_the_per_run_scoped_grants() {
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
            "hostPath": "C:/ws/primary",
            "roots": [
                {"rootId": "ws-1", "hostPath": "C:/ws/primary", "access": "write"},
                {"rootId": "root-b", "hostPath": "D:/ws/root-b", "access": "read"},
            ],
            "executionMode": "windows-mxc",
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

        let roots = crate::run_scope::scope_root_grants(
            vec![crate::run_scope::RootGrant {
                root_id: "root-b".to_string(),
                access: RootAccess::Write,
            }],
            ensurer.declared_roots("ws-1"),
        )
        .await
        .unwrap();

        assert_eq!(roots.isolation, IsolationMode::Scoped);
        assert_eq!(
            roots.paths(),
            vec![("root-b".to_string(), "D:/ws/root-b".to_string())]
        );
        assert_eq!(roots.roots[0].access, RootAccess::Write);
        mock.assert_async().await;
    }

    /// PLAN-0639 D39-5: legacy specs without roots synthesize the primary root
    /// from hostPath (id = workspaceId), preserving the root[0] invariant.
    #[tokio::test]
    async fn declared_roots_synthesizes_primary_root_for_legacy_specs() {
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

        let roots = ensurer.declared_roots("ws-1").await.unwrap();
        assert_eq!(
            roots.paths(),
            vec![("ws-1".to_string(), "C:/ws/legacy".to_string())]
        );
        assert_eq!(roots.roots[0].access, RootAccess::Read);
        mock.assert_async().await;
    }

    /// BL-415: `roots: []` is how the CP encodes a NULL roots column (V104 never
    /// backfilled legacy rows). It must reach the same fallback as an absent list
    /// instead of being indexed at [0] (that panicked in materialization).
    #[test]
    fn declared_root_list_falls_back_to_host_path_for_empty_roots() {
        let mut spec = valid_spec();
        spec.storage_mode = "direct_attach".to_string();
        spec.execution_mode = "windows-host".to_string();
        spec.roots = Some(Vec::new());
        spec.host_path = Some("C:/ws/legacy".to_string());
        let roots = declared_root_list(&spec).unwrap();
        assert_eq!(
            roots.paths(),
            vec![("ws-1".to_string(), "C:/ws/legacy".to_string())]
        );
        assert_eq!(roots.roots[0].access, RootAccess::Read);
    }

    /// BL-415: empty roots plus no hostPath is a hard error, not a panic and not an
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

    /// BL-415: the CP's `[]` reaches declared_roots as the synthesized primary root.
    #[tokio::test]
    async fn declared_roots_synthesizes_primary_root_for_empty_roots_array() {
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

        let roots = ensurer.declared_roots("ws-1").await.unwrap();
        assert_eq!(
            roots.paths(),
            vec![("ws-1".to_string(), "C:/ws/legacy".to_string())]
        );
        assert_eq!(roots.roots[0].access, RootAccess::Read);
        mock.assert_async().await;
    }

    /// PLAN-0639 D39-5: a spec that declares neither roots nor hostPath fails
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

    /// PLAN-242 M2: unknown workspace ids fail closed (no silent fallback).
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

    /// PLAN-242 M2: unsafe workspace ids are rejected before any CP lookup.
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

    /// PLAN-0323 M-1: a total materialization timeout marks the workspace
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
