// remote_handler_tests 的第 一 段（自 `main.rs` 原样搬移，task-1262 刀 7）。
//
// 由 `main.rs` 的 `mod remote_handler_tests` 内 `include!` 拼接 ⇒ 作用域不变
// （`use super::*` 仍指 crate 根），用例体零改动。

    use super::*;
    use axum::body::{Body, to_bytes};
    use axum::http::Request;
    use std::collections::VecDeque;
    use std::sync::atomic::AtomicUsize;
    use tokio::net::TcpListener;
    use tokio::sync::oneshot;

    const TEST_WS: &str = "ws-test";

    // test-global-state: allow — 豁免理由（不变量）：写入值恒定（恒为 "true"），读者
    // `remote_mcp.rs:527/597` 只按值比较 ⇒ 任意并发顺序下该变量都不会出现第三种状态，也不存在
    // 「本测试结束后残留影响后续测试」的情形（无测试依赖它未设置）。复核点 = 若改写入值或新增
    // 读者，须重新论证该不变量，否则本豁免失效。
    #[allow(unsafe_code)]
    fn allow_local_http() {
        // Edition 2024: env mutation is unsafe; confined to this test binary,
        // which has no other readers of this flag.
        unsafe {
            std::env::set_var("XIHE_REMOTE_MCP_ALLOW_INSECURE_LOCAL", "true");
        }
    }

    /// BL-262/task-45: `XIHE_CP_URL` is read by the OAuth-mode handler under test, so one test
    /// pins it to its own fake control plane. Serialise the mutators, and restore on drop — the
    /// old version left a dead stub URL behind for every *later* test in the process.
    static PROCESS_LOCK: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

    struct CpUrlPin {
        previous: Option<std::ffi::OsString>,
    }

    #[allow(unsafe_code)]
    impl CpUrlPin {
        // test-global-state: allow — every caller holds PROCESS_LOCK; drop restores the old value.
        fn set(url: &str) -> Self {
            let previous = std::env::var_os("XIHE_CP_URL");
            // Edition 2024: env mutation is unsafe; see the PROCESS_LOCK contract above.
            unsafe {
                std::env::set_var("XIHE_CP_URL", url);
            }
            Self { previous }
        }
    }

    #[allow(unsafe_code)]
    impl Drop for CpUrlPin {
        // test-global-state: allow — restoration half of `set`, same lock contract.
        fn drop(&mut self) {
            // Edition 2024: env mutation is unsafe (see `set`).
            unsafe {
                match self.previous.take() {
                    Some(previous) => std::env::set_var("XIHE_CP_URL", previous),
                    None => std::env::remove_var("XIHE_CP_URL"),
                }
            }
        }
    }

    /// task-791: the storageRef create branch reads `XIHE_WORKSPACE_HOST_ROOT`.
    /// Pin it for the regression that storageRef-only registration still returns 200.
    struct HostRootPin {
        previous: Option<std::ffi::OsString>,
    }

    #[allow(unsafe_code)]
    impl HostRootPin {
        // test-global-state: allow — every caller holds PROCESS_LOCK; drop restores the old value.
        fn set(path: &std::path::Path) -> Self {
            let previous = std::env::var_os("XIHE_WORKSPACE_HOST_ROOT");
            unsafe {
                std::env::set_var("XIHE_WORKSPACE_HOST_ROOT", path);
            }
            Self { previous }
        }
    }

    #[allow(unsafe_code)]
    impl Drop for HostRootPin {
        // test-global-state: allow — restoration half of `set`, same PROCESS_LOCK contract.
        fn drop(&mut self) {
            unsafe {
                match self.previous.take() {
                    Some(previous) => std::env::set_var("XIHE_WORKSPACE_HOST_ROOT", previous),
                    None => std::env::remove_var("XIHE_WORKSPACE_HOST_ROOT"),
                }
            }
        }
    }

    fn spec_json(ws_id: &str) -> serde_json::Value {
        serde_json::json!({
            "workspaceId": ws_id,
            "generation": 1,
            "sandboxSpecHash": "a".repeat(64),
            "sandboxSpec": {"profile": "strict"},
            "storageBackend": "host_directory",
            "storageRef": ws_id,
            "storageMode": "direct_attach",
            "hostPath": std::env::temp_dir().to_string_lossy(),
            "executionMode": "windows-host",
            "roots": [{
                "rootId": ws_id,
                "hostPath": std::env::temp_dir().to_string_lossy(),
                "access": "write",
            }],
        })
    }

    enum FakeDestroyResult {
        Error(String),
        NotFound,
    }

    #[derive(Default)]
    struct FakeSandboxBackend {
        destroy_calls: AtomicUsize,
        destroy_results: Mutex<VecDeque<FakeDestroyResult>>,
        destroy_started: Mutex<Option<oneshot::Sender<()>>>,
        destroy_gate: Mutex<Option<oneshot::Receiver<()>>>,
    }

    impl FakeSandboxBackend {
        fn with_destroy_result(result: FakeDestroyResult) -> Self {
            Self {
                destroy_results: Mutex::new(VecDeque::from([result])),
                ..Self::default()
            }
        }

        fn blocked_once(started: oneshot::Sender<()>, gate: oneshot::Receiver<()>) -> Self {
            Self {
                destroy_started: Mutex::new(Some(started)),
                destroy_gate: Mutex::new(Some(gate)),
                ..Self::default()
            }
        }
    }

    impl SandboxBackend for FakeSandboxBackend {
        fn capabilities(&self) -> xihe_runtime::backend::Capabilities {
            xihe_runtime::backend::docker_backend_capabilities()
        }

        fn ensure<'a>(
            &'a self,
            spec: &'a xihe_runtime::backend::SandboxSpec,
        ) -> xihe_runtime::backend::BoxFuture<'a, std::result::Result<SandboxHandle, RuntimeError>>
        {
            Box::pin(async move {
                Ok(SandboxHandle {
                    workspace_id: spec.workspace_id.clone(),
                })
            })
        }

        fn destroy<'a>(
            &'a self,
            handle: &'a SandboxHandle,
        ) -> xihe_runtime::backend::BoxFuture<'a, std::result::Result<(), RuntimeError>> {
            Box::pin(async move {
                self.destroy_calls.fetch_add(1, Ordering::SeqCst);
                let started = self.destroy_started.lock().await.take();
                if let Some(started) = started {
                    let _ = started.send(());
                }
                let gate = self.destroy_gate.lock().await.take();
                if let Some(gate) = gate {
                    let _ = gate.await;
                }
                match self.destroy_results.lock().await.pop_front() {
                    Some(FakeDestroyResult::Error(detail)) => Err(RuntimeError::Docker(detail)),
                    Some(FakeDestroyResult::NotFound) => {
                        Err(RuntimeError::SandboxNotFound(handle.workspace_id.clone()))
                    }
                    None => Ok(()),
                }
            })
        }

        fn execute<'a>(
            &'a self,
            _handle: &'a SandboxHandle,
            _operation: &'a str,
            _payload: serde_json::Value,
        ) -> xihe_runtime::backend::BoxFuture<
            'a,
            std::result::Result<serde_json::Value, RuntimeError>,
        > {
            Box::pin(async { Ok(serde_json::Value::Null) })
        }
    }

    async fn cp_stub() -> String {
        async fn handler(Path(ws_id): Path<String>) -> impl IntoResponse {
            if ws_id == "ws-missing" {
                return (StatusCode::NOT_FOUND, "not found").into_response();
            }
            AxumJson(spec_json(&ws_id)).into_response()
        }
        let listener = TcpListener::bind("127.0.0.1:0")
            .await
            .expect("bind cp stub");
        let addr = listener.local_addr().expect("cp stub addr").to_string();
        let app = Router::new().route(
            "/internal/v1/runtime/workspaces/{ws_id}/execution-spec",
            get(handler),
        );
        tokio::spawn(async move {
            axum::serve(listener, app).await.expect("serve cp stub");
        });
        format!("http://{addr}")
    }

    async fn fake_mcp() -> String {
        async fn handler(request: Request<Body>) -> impl IntoResponse {
            let (_parts, body) = request.into_parts();
            let bytes = to_bytes(body, usize::MAX).await.expect("read fake body");
            let payload: serde_json::Value =
                serde_json::from_slice(&bytes).expect("fake received JSON");
            let id = payload
                .get("id")
                .cloned()
                .unwrap_or(serde_json::Value::Null);
            let response = match payload.get("method").and_then(|m| m.as_str()) {
                Some("initialize") => serde_json::json!({
                    "jsonrpc": "2.0", "id": id,
                    "result": {"protocolVersion": "2026-07-28", "capabilities": {}}
                }),
                Some("tools/list") => serde_json::json!({
                    "jsonrpc": "2.0", "id": id,
                    "result": {"tools": [
                        {"name": "fake_echo", "description": "Echo",
                         "inputSchema": {"type": "object"}}
                    ]}
                }),
                Some("tools/call") => serde_json::json!({
                    "jsonrpc": "2.0", "id": id,
                    "result": {"content": [{"type": "text", "text": "wire-ok"}]}
                }),
                _ => serde_json::json!({"jsonrpc": "2.0", "id": id, "result": {}}),
            };
            (
                [(axum::http::header::CONTENT_TYPE, "application/json")],
                response.to_string(),
            )
        }
        let listener = TcpListener::bind("127.0.0.1:0")
            .await
            .expect("bind fake mcp");
        let addr = listener.local_addr().expect("fake mcp addr").to_string();
        let app = Router::new().fallback(any(handler));
        tokio::spawn(async move {
            axum::serve(listener, app).await.expect("serve fake mcp");
        });
        format!("http://{addr}/mcp")
    }

    // PLAN-0641 T7.5 (BL-260)：CP 推送的 direct_attach 注册（方向 (a)）。
    fn registration_request(
        ws_id: &str,
        workspace_path: Option<String>,
        storage_ref: Option<&str>,
        execution_mode: Option<&str>,
        roots: Option<Vec<RegisterRoot>>,
    ) -> CreateWorkspaceRequest {
        CreateWorkspaceRequest {
            ws_id: ws_id.to_string(),
            workspace_path,
            storage_ref: storage_ref.map(str::to_string),
            profile: None,
            execution_mode: execution_mode.map(str::to_string),
            roots,
        }
    }

    #[tokio::test]
    async fn direct_attach_registration_sets_work_tree_and_detects_nested_repo() {
        let state = test_state("http://127.0.0.1:9").await;
        let dir = tempfile::tempdir().expect("workspace dir");
        let primary = dir.path().to_string_lossy().to_string();
        let nested = dir.path().join("vendor").join("lib");
        std::fs::create_dir_all(&nested).expect("nested dir");
        std::fs::write(nested.join("README.md"), "nested\n").expect("nested file");
        for args in [
            vec!["init", "-q"],
            vec!["config", "user.email", "test@test.local"],
            vec!["config", "user.name", "test"],
            vec!["add", "-A"],
            vec!["commit", "-q", "-m", "nested base"],
        ] {
            std::process::Command::new("git")
                .args(&args)
                .current_dir(&nested)
                .status()
                .expect("git command");
        }
        let request = registration_request(
            "ws-direct-reg",
            Some(primary.clone()),
            None,
            Some("windows-host"),
            Some(vec![RegisterRoot {
                root_id: "ws-direct-reg".to_string(),
                host_path: primary.clone(),
            }]),
        );
        let response = create_workspace_handler(State(state.clone()), AxumJson(request))
            .await
            .expect("registration accepted");
        assert_eq!(response.0.status, "ok");
        let instance = state
            .registry
            .get("ws-direct-reg")
            .await
            .expect("registered instance");
        assert_eq!(instance.workspace_path, primary);
        state.refresh_checkpoint_work_tree("ws-direct-reg").await;
        let detected = state
            .checkpoints
            .detect_nested_repos("ws-direct-reg")
            .await
            .expect("nested discovery");
        assert!(
            detected.iter().any(|item| item.path == "vendor/lib"),
            "nested repo must be discoverable after registration, got {detected:?}"
        );
    }

    #[tokio::test]
    async fn direct_attach_registration_rejects_inconsistent_requests() {
        let state = test_state("http://127.0.0.1:9").await;
        let dir = tempfile::tempdir().expect("workspace dir");
        let primary = dir.path().to_string_lossy().to_string();
        let relative = "relative/workspace".to_string();
        let missing = dir.path().join("missing").to_string_lossy().to_string();
        let cases = vec![
            registration_request(
                "ws-reject",
                Some(primary.clone()),
                Some("ws-reject"),
                None,
                None,
            ),
            registration_request("ws-reject", Some(relative), None, None, None),
            registration_request("ws-reject", Some(missing), None, None, None),
            registration_request("ws-reject", Some(primary), None, Some("docker"), None),
        ];
        for request in cases {
            match create_workspace_handler(State(state.clone()), AxumJson(request)).await {
                Ok(_) => panic!("inconsistent registration must be rejected"),
                Err(error) => assert_eq!(error.0, StatusCode::BAD_REQUEST, "unexpected {error:?}"),
            }
        }
    }

    #[tokio::test]
    async fn direct_attach_registration_is_overwrite_idempotent() {
        let state = test_state("http://127.0.0.1:9").await;
        let first = tempfile::tempdir().expect("first dir");
        let second = tempfile::tempdir().expect("second dir");
        let child = second.path().join("vendor").join("lib");
        std::fs::create_dir_all(&child).expect("child dir");
        let first_path = first.path().to_string_lossy().to_string();
        let second_path = second.path().to_string_lossy().to_string();
        let child_path = child.to_string_lossy().to_string();

        let first_request = registration_request(
            "ws-idem",
            Some(first_path.clone()),
            None,
            Some("windows-host"),
            Some(vec![RegisterRoot {
                root_id: "ws-idem".to_string(),
                host_path: first_path.clone(),
            }]),
        );
        let _ = create_workspace_handler(State(state.clone()), AxumJson(first_request))
            .await
            .expect("first registration");

        let roots = vec![
            RegisterRoot {
                root_id: "ws-idem".to_string(),
                host_path: second_path.clone(),
            },
            RegisterRoot {
                root_id: "root-child".to_string(),
                host_path: child_path.clone(),
            },
        ];
        let second_request = registration_request(
            "ws-idem",
            Some(second_path.clone()),
            None,
            Some("windows-host"),
            Some(roots),
        );
        let _ = create_workspace_handler(State(state.clone()), AxumJson(second_request))
            .await
            .expect("second registration");

        let instance = state
            .registry
            .get("ws-idem")
            .await
            .expect("single overwritten instance");
        assert_eq!(instance.workspace_path, second_path);
        // PK: a real declaring root is listed and stale work-tree overrides leak;
        // c8add79cc requires every declared root (including the primary) to be a
        // routable root, so the re-registration must keep both entries.
        assert_eq!(
            state.checkpoints.declared_roots("ws-idem"),
            vec![
                ("ws-idem".to_string(), second_path.clone()),
                ("root-child".to_string(), child_path)
            ]
        );
    }

    #[tokio::test]
    async fn registration_requires_one_of_storage_ref_or_workspace_path() {
        let state = test_state("http://127.0.0.1:9").await;
        let request = registration_request("ws-empty", None, None, None, None);
        match create_workspace_handler(State(state), AxumJson(request)).await {
            Ok(_) => panic!("registration without a target must be rejected"),
            Err(error) => {
                assert_eq!(
                    error.0,
                    StatusCode::UNPROCESSABLE_ENTITY,
                    "unexpected {error:?}"
                );
                assert_eq!(error.1.0["code"], "EXECUTION_SPEC_INVALID");
            }
        }
    }

    /// CP's direct_attach wire is `workspaceId + workspacePath + executionMode + roots`.
    /// The response must keep the serialized field names (`status` / `workspaceId`),
    /// not only the Rust struct fields.
    #[tokio::test]
    async fn direct_attach_registration_serializes_the_cp_wire_response() {
        let state = test_state("http://127.0.0.1:9").await;
        let dir = tempfile::tempdir().expect("workspace dir");
        let primary = dir.path().to_string_lossy().to_string();
        let request = registration_request(
            "ws-wire",
            Some(primary.clone()),
            None,
            Some("windows-host"),
            Some(vec![RegisterRoot {
                root_id: "ws-wire".to_string(),
                host_path: primary,
            }]),
        );
        let response = create_workspace_handler(State(state), AxumJson(request))
            .await
            .expect("CP direct_attach wire must be accepted");
        let body = serde_json::to_value(response.0).expect("serialize create response");
        assert_eq!(body["status"], serde_json::json!("ok"));
        assert_eq!(body["workspaceId"], serde_json::json!("ws-wire"));
    }

    /// `storageRef` and `workspacePath` are two different registration modes and
    /// stay mutually exclusive: CP never sends both. A client that does gets a
    /// typed 400, not a silent pick-one.
    #[tokio::test]
    async fn registration_rejects_storage_ref_alongside_workspace_path() {
        let state = test_state("http://127.0.0.1:9").await;
        let dir = tempfile::tempdir().expect("workspace dir");
        let primary = dir.path().to_string_lossy().to_string();
        let request = registration_request("ws-mixed", Some(primary), Some("ws-mixed"), None, None);
        let error = create_workspace_handler(State(state), AxumJson(request))
            .await
            .expect_err("mixed registration must be rejected");
        assert_eq!(error.0, StatusCode::BAD_REQUEST, "unexpected {error:?}");
        assert_eq!(error.1.0["code"], "INVALID_REQUEST");
        let detail = error.1.0["detail"].as_str().unwrap_or_default();
        assert!(
            detail.contains("mutually exclusive"),
            "detail must name the conflicting fields, got {detail:?}"
        );
    }

    /// task-791: storageRef + roots is a typed 400, not a 200 that silently
    /// drops the roots. The managed storageRef branch has no host roots to apply.
    #[tokio::test]
    async fn registration_rejects_roots_without_workspace_path() {
        let state = test_state("http://127.0.0.1:9").await;
        let request = registration_request(
            "ws-roots-no-path",
            None,
            Some("ws-roots-no-path"),
            None,
            Some(vec![RegisterRoot {
                root_id: "ws-roots-no-path".to_string(),
                host_path: "/ignored/secondary".to_string(),
            }]),
        );
        let error = create_workspace_handler(State(state), AxumJson(request))
            .await
            .expect_err("storageRef + roots must be rejected");
        assert_eq!(error.0, StatusCode::BAD_REQUEST, "unexpected {error:?}");
        assert_eq!(error.1.0["code"], "INVALID_REQUEST");
        let detail = error.1.0["detail"].as_str().unwrap_or_default();
        assert!(
            detail.contains("roots requires workspacePath"),
            "detail must name the missing field, got {detail:?}"
        );
    }

    /// task-791 regression: storageRef alone still registers with 200 and never
    /// touches roots (no materialization, no declared roots).
    #[tokio::test]
    async fn registration_accepts_storage_ref_without_roots() {
        let _serial = PROCESS_LOCK.lock().await;
        let dir = tempfile::tempdir().expect("host root");
        let _pin = HostRootPin::set(dir.path());
        let state = test_state("http://127.0.0.1:9").await;
        let request = registration_request("ws-managed", None, Some("ws-managed"), None, None);
        let response = create_workspace_handler(State(state), AxumJson(request))
            .await
            .expect("storageRef-only registration must be accepted");
        assert_eq!(response.0.status, "ok");
        assert_eq!(response.0.ws_id, "ws-managed");
    }
    pub(super) async fn test_state(cp_url: &str) -> Arc<AppState> {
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

