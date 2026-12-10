// remote_handler_tests 的第 二 段（自 `main.rs` 原样搬移，task-1262 刀 7）。
//
// 由 `main.rs` 的 `mod remote_handler_tests` 内 `include!` 拼接 ⇒ 作用域不变
// （`use super::*` 仍指 crate 根），用例体零改动。

    #[tokio::test]
    async fn delete_treats_missing_execution_entity_as_idempotent_success() {
        let cp_url = cp_stub().await;
        let backend = Arc::new(FakeSandboxBackend::with_destroy_result(
            FakeDestroyResult::NotFound,
        ));
        let backend_trait: Arc<dyn SandboxBackend> = backend.clone();
        let app = test_state_with_backend(&cp_url, Some(backend_trait)).await;
        app.lifecycle
            .register_ready(TEST_WS, "/tmp/ws-test", SecurityProfile::Strict, 1, "hash")
            .await
            .unwrap();

        let AxumJson(response) = delete_workspace(app.clone(), TEST_WS)
            .await
            .expect("already absent Sandbox is an idempotent delete");

        assert_eq!(response.status, "ok");
        assert_eq!(response.ws_id, TEST_WS);
        assert!(response.jobs_enumeration_failed);
        assert!(response.job_ids.is_none());
        assert_eq!(backend.destroy_calls.load(Ordering::SeqCst), 1);
        assert!(app.registry.get(TEST_WS).await.is_none());
        assert_eq!(
            app.registry.status(TEST_WS).await.unwrap().state,
            xihe_runtime::gateway::MaterializationState::Released
        );
    }

    #[tokio::test]
    async fn delete_backend_failure_is_visible_and_retryable() {
        let cp_url = cp_stub().await;
        let backend = Arc::new(FakeSandboxBackend::with_destroy_result(
            FakeDestroyResult::Error("backend down".to_string()),
        ));
        let backend_trait: Arc<dyn SandboxBackend> = backend.clone();
        let app = test_state_with_backend(&cp_url, Some(backend_trait)).await;
        app.lifecycle
            .register_ready(TEST_WS, "/tmp/ws-test", SecurityProfile::Strict, 1, "hash")
            .await
            .unwrap();

        let (status, AxumJson(body)) = delete_workspace(app.clone(), TEST_WS).await.unwrap_err();
        assert_eq!(status, StatusCode::SERVICE_UNAVAILABLE);
        assert_eq!(body["detail"], "Docker error: backend down");
        assert_eq!(
            app.lifecycle.current(TEST_WS).await,
            Some(xihe_runtime::lifecycle::LifecycleState::Failed)
        );
        assert!(app.registry.get(TEST_WS).await.is_some());
        assert_eq!(
            app.registry.status(TEST_WS).await.unwrap().state,
            xihe_runtime::gateway::MaterializationState::Failed
        );

        let AxumJson(response) = delete_workspace(app.clone(), TEST_WS)
            .await
            .expect("retry from Failed completes deletion");
        assert_eq!(response.status, "ok");
        assert_eq!(backend.destroy_calls.load(Ordering::SeqCst), 2);
        assert!(app.registry.get(TEST_WS).await.is_none());
        assert_eq!(
            app.registry.status(TEST_WS).await.unwrap().state,
            xihe_runtime::gateway::MaterializationState::Released
        );
    }

    #[tokio::test]
    async fn cancelled_delete_releases_operation_lock_for_retry() {
        let cp_url = cp_stub().await;
        let (started_tx, started_rx) = oneshot::channel();
        let (release_tx, release_rx) = oneshot::channel();
        let backend = Arc::new(FakeSandboxBackend::blocked_once(started_tx, release_rx));
        let backend_trait: Arc<dyn SandboxBackend> = backend.clone();
        let app = test_state_with_backend(&cp_url, Some(backend_trait)).await;
        app.lifecycle
            .register_ready(TEST_WS, "/tmp/ws-test", SecurityProfile::Strict, 1, "hash")
            .await
            .unwrap();

        let request = tokio::spawn(delete_workspace(app.clone(), TEST_WS));
        started_rx.await.expect("destroy backend started");
        assert_eq!(
            app.lifecycle.current(TEST_WS).await,
            Some(xihe_runtime::lifecycle::LifecycleState::Destroying)
        );

        request.abort();
        assert!(request.await.unwrap_err().is_cancelled());
        let _ = release_tx.send(());

        let AxumJson(response) = delete_workspace(app.clone(), TEST_WS)
            .await
            .expect("a cancelled delete can be retried");
        assert_eq!(response.status, "ok");
        assert_eq!(backend.destroy_calls.load(Ordering::SeqCst), 2);
        assert_eq!(
            app.registry.status(TEST_WS).await.unwrap().state,
            xihe_runtime::gateway::MaterializationState::Released
        );
    }

    fn auth_headers() -> HeaderMap {
        let mut headers = HeaderMap::new();
        headers.insert(
            xihe_runtime::runtime_auth::INBOUND_HEADER,
            xihe_runtime::runtime_auth::TEST_INBOUND_TOKEN
                .parse()
                .expect("auth header"),
        );
        headers
    }

    fn call_request(endpoint: &str, list_tools: bool) -> RemoteMcpCallRequest {
        RemoteMcpCallRequest {
            endpoint: endpoint.to_string(),
            tool: if list_tools {
                String::new()
            } else {
                "fake_echo".to_string()
            },
            arguments: serde_json::json!({"value": "hello"}),
            user_id: "u-1".to_string(),
            scope: "mcp:tools".to_string(),
            request_state: None,
            auth_mode: "no-auth".to_string(),
            list_tools,
        }
    }

    /// PLAN-242 M2.5 (Fake 门): tools/call 经身份校验直达 Fake，
    /// 且不建容器、不写注册表。
    #[tokio::test]
    async fn remote_call_reaches_fake_without_container() {
        allow_local_http();
        let cp_url = cp_stub().await;
        let endpoint = fake_mcp().await;
        let app = test_state(&cp_url).await;

        let result = remote_mcp_call_handler(
            Path((TEST_WS.to_string(), "fake".to_string())),
            State(app.clone()),
            auth_headers(),
            AxumJson(call_request(&endpoint, false)),
        )
        .await
        .expect("remote call succeeds");

        assert_eq!(result.0["content"][0]["text"], "wire-ok");
        assert!(app.registry.status(TEST_WS).await.is_none());
        assert!(app.manager.lock().await.list_workspaces().is_empty());
    }

    /// PLAN-242 M2.5 (Fake 门): listTools 返回工具表，同样不建容器。
    #[tokio::test]
    async fn remote_list_returns_tools_without_container() {
        allow_local_http();
        let cp_url = cp_stub().await;
        let endpoint = fake_mcp().await;
        let app = test_state(&cp_url).await;

        let result = remote_mcp_call_handler(
            Path((TEST_WS.to_string(), "fake".to_string())),
            State(app.clone()),
            auth_headers(),
            AxumJson(call_request(&endpoint, true)),
        )
        .await
        .expect("remote list succeeds");

        assert_eq!(result.0["tools"][0]["name"], "fake_echo");
        assert!(app.registry.status(TEST_WS).await.is_none());
    }

    /// PLAN-242 M2.3: 未知 workspace fail-closed（404），不建容器。
    #[tokio::test]
    async fn remote_call_unknown_workspace_fails_closed() {
        allow_local_http();
        let cp_url = cp_stub().await;
        let endpoint = fake_mcp().await;
        let app = test_state(&cp_url).await;

        let error = remote_mcp_call_handler(
            Path(("ws-missing".to_string(), "fake".to_string())),
            State(app.clone()),
            auth_headers(),
            AxumJson(call_request(&endpoint, false)),
        )
        .await
        .expect_err("unknown workspace must fail");

        assert_eq!(error.0, StatusCode::NOT_FOUND);
        assert!(app.manager.lock().await.list_workspaces().is_empty());
    }

    /// PLAN-0349 T1.4/T2.1: Runtime classifies broker failures by HTTP status at
    /// each call site (no problem-code parsing). First fetch: 401/403 →
    /// authorization_required, other non-2xx → token_broker_unavailable. The
    /// refetch after a remote 401 goes through remote_mcp_error_response:
    /// non-2xx → remote_mcp_unavailable.
    #[tokio::test]
    async fn oauth_mode_broker_failures_map_per_call_site() {
        let _serial = PROCESS_LOCK.lock().await;
        use std::collections::HashMap;
        use std::sync::{Arc, Mutex};

        async fn spec(Path(ws_id): Path<String>) -> impl IntoResponse {
            AxumJson(spec_json(&ws_id)).into_response()
        }
        async fn token(
            State(counters): State<Arc<Mutex<HashMap<String, usize>>>>,
            body: String,
        ) -> axum::response::Response {
            let payload: serde_json::Value =
                serde_json::from_str(&body).unwrap_or(serde_json::Value::Null);
            let user = payload
                .get("userId")
                .and_then(|value| value.as_str())
                .unwrap_or_default()
                .to_string();
            let call = {
                let mut counts = counters.lock().expect("token counters");
                let entry = counts.entry(user.clone()).or_insert(0);
                *entry += 1;
                *entry
            };
            if user == "u-broker-503" || (user == "u-refetch-503" && call >= 2) {
                return (
                    StatusCode::SERVICE_UNAVAILABLE,
                    [(axum::http::header::CONTENT_TYPE, "application/problem+json")],
                    AxumJson(serde_json::json!({
                        "type": "https://xihe.dev/problems/oauth_token_unavailable",
                        "code": "OAUTH_TOKEN_UNAVAILABLE",
                    })),
                )
                    .into_response();
            }
            AxumJson(serde_json::json!({
                "access_token": "initial-token",
                "token_type": "Bearer",
                "expires_in": 300,
                "scope": "mcp:tools",
            }))
            .into_response()
        }

        let listener = TcpListener::bind("127.0.0.1:0")
            .await
            .expect("bind broker stub");
        let addr = listener.local_addr().expect("broker stub addr").to_string();
        let app = Router::new()
            .route(
                "/internal/v1/runtime/workspaces/{ws_id}/execution-spec",
                get(spec),
            )
            .route("/internal/v1/oauth/token", post(token))
            .with_state(Arc::new(Mutex::new(HashMap::<String, usize>::new())));
        tokio::spawn(async move {
            axum::serve(listener, app).await.expect("serve broker stub");
        });
        let cp_url = format!("http://{addr}");
        let _cp_url_pin = CpUrlPin::set(&cp_url);
        allow_local_http();

        async fn fake_mcp_unauthorized() -> String {
            async fn handler() -> impl IntoResponse {
                (StatusCode::UNAUTHORIZED, "{\"error\":\"unauthorized\"}")
            }
            let listener = TcpListener::bind("127.0.0.1:0")
                .await
                .expect("bind fake mcp 401");
            let addr = listener
                .local_addr()
                .expect("fake mcp 401 addr")
                .to_string();
            let app = Router::new().fallback(any(handler));
            tokio::spawn(async move {
                axum::serve(listener, app)
                    .await
                    .expect("serve fake mcp 401");
            });
            format!("http://{addr}/mcp")
        }

        let endpoint = fake_mcp_unauthorized().await;
        let state = test_state(&cp_url).await;

        let mut first_fetch = call_request(&endpoint, true);
        first_fetch.auth_mode = "oauth".to_string();
        first_fetch.user_id = "u-broker-503".to_string();
        let error = remote_mcp_call_handler(
            Path((TEST_WS.to_string(), "fake".to_string())),
            State(state.clone()),
            auth_headers(),
            AxumJson(first_fetch),
        )
        .await
        .expect_err("broker 503 on the first fetch must fail");
        assert_eq!(error.0, StatusCode::BAD_GATEWAY);
        assert_eq!(error.2.0["code"], "TOKEN_BROKER_UNAVAILABLE");

        let mut refetch = call_request(&endpoint, false);
        refetch.auth_mode = "oauth".to_string();
        refetch.user_id = "u-refetch-503".to_string();
        let error = remote_mcp_call_handler(
            Path((TEST_WS.to_string(), "fake".to_string())),
            State(state.clone()),
            auth_headers(),
            AxumJson(refetch),
        )
        .await
        .expect_err("broker 503 on the refetch must fail");
        assert_eq!(error.0, StatusCode::BAD_GATEWAY);
        // PLAN-0654: the refetch-path 503 is now a distinct upstream-status code (502 + category);
        // the generic REMOTE_MCP_UNAVAILABLE bucket only survives for unparsable/transport cases.
        assert_eq!(error.2.0["code"], "REMOTE_MCP_UPSTREAM_STATUS_ERROR");
    }

    /// The refetch path keeps its existing timeout mapping (the 30s wire
    /// timeout is not reproduced in unit time; the mapping table itself is).
    #[test]
    fn refetch_timeout_keeps_the_408_mapping() {
        let (status, _, body) = remote_mcp_error_response(RemoteMcpError::Timeout);
        assert_eq!(status, StatusCode::REQUEST_TIMEOUT);
        assert_eq!(body.0["code"], "TIMEOUT");
    }

    #[tokio::test]
    async fn boot_id_is_stable_uuid_shaped_across_reads() {
        let app = test_state("http://127.0.0.1:1").await;
        let first = app.boot_id.clone();
        let second = app.boot_id.clone();
        assert_eq!(first, second, "boot_id must be stable for one AppState");
        assert!(!first.trim().is_empty());
        assert_eq!(first.len(), 36);
        assert!(
            uuid::Uuid::parse_str(&first).is_ok(),
            "boot_id must be UUID-shaped: {first}"
        );
    }

    #[test]
    fn job_start_request_deserializes_camel_case_fields() {
        let req: JobStartRequest = serde_json::from_value(serde_json::json!({
            "jobId": "x",
            "command": "echo",
            "args": ["a"],
            "timeoutSecs": 5,
        }))
        .expect("camelCase job start request");
        assert_eq!(req.job_id, "x");
        assert_eq!(req.command, "echo");
        assert_eq!(req.args, vec!["a".to_string()]);
        assert_eq!(req.timeout_secs, 5);
        assert!(req.cwd.is_none());
        assert!(req.env.is_none());
        assert!(req.env_allowlist.is_empty());
    }

    #[test]
    fn job_start_request_defaults_args_and_timeout() {
        let req: JobStartRequest = serde_json::from_value(serde_json::json!({
            "jobId": "x",
            "command": "echo",
        }))
        .expect("minimal job start request");
        assert!(req.args.is_empty());
        assert_eq!(req.timeout_secs, 0);
    }

    #[test]
    fn job_start_request_rejects_ledger_alias() {
        let result = serde_json::from_value::<JobStartRequest>(serde_json::json!({
            "operationItemId": "x",
            "command": "echo",
        }));
        assert!(result.is_err());
    }

    #[test]
    fn normalize_job_id_reads_string_and_object_shapes() {
        assert_eq!(normalize_job_id(&serde_json::json!("job-str")), "job-str");
        assert_eq!(
            normalize_job_id(&serde_json::json!({"jobId": "job-camel"})),
            "job-camel"
        );
        assert_eq!(
            normalize_job_id(&serde_json::json!({"job_id": "job-snake"})),
            "job-snake"
        );
    }

    #[test]
    fn backend_launch_pending_problem_maps_to_501_contract() {
        let (status, body) = job_backend_launch_pending_problem("PROCESS_BACKEND_LAUNCH_PENDING");
        assert_eq!(status, StatusCode::NOT_IMPLEMENTED);
        assert_eq!(body.0["status"], 501);
        assert_eq!(body.0["code"], "JOB_BACKEND_LAUNCH_PENDING");
        assert_eq!(body.0["detail"], "PROCESS_BACKEND_LAUNCH_PENDING");
    }
