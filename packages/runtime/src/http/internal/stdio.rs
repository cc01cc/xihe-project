use super::*;

/// stdio 调用直达会话，不经容器内 HTTP bridge。
pub(crate) async fn mcp_stdio_handler(
    Path((ws_id, server_id)): Path<(String, String)>,
    State(app): State<Arc<AppState>>,
    headers: HeaderMap,
    body: axum::body::Bytes,
) -> Result<AxumJson<serde_json::Value>, (StatusCode, AxumJson<serde_json::Value>)> {
    let instance = app
        .ensure_workspace(&ws_id)
        .await
        .map_err(runtime_problem)?;
    let spec = stdio_spec_for(&app, &ws_id, &server_id)
        .await
        .map_err(runtime_problem)?;
    let frame = if body.is_empty() {
        return Err(runtime_problem(RuntimeError::McpSessionUnavailable {
            workspace_id: ws_id,
            server_id,
            detail: "empty request body".to_string(),
        }));
    } else {
        body.to_vec()
    };
    let timeout = headers
        .get("X-Xihe-Tool-Timeout-S")
        .and_then(|value| value.to_str().ok())
        .and_then(|value| value.parse::<u64>().ok())
        .map(Duration::from_secs)
        .unwrap_or(mcp_session::DEFAULT_REQUEST_TIMEOUT)
        .clamp(Duration::from_secs(1), mcp_session::DEFAULT_REQUEST_TIMEOUT);
    let response = app
        .mcp_sessions
        .request(
            &ws_id,
            &spec,
            &instance.execution_mode,
            std::path::Path::new(&instance.workspace_path),
            frame,
            timeout,
        )
        .await
        .map_err(runtime_problem)?;
    Ok(AxumJson(response))
}

pub(crate) async fn workspace_mcp_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
    req: axum::extract::Request,
) -> axum::response::Response {
    if let Err(error) = app.ensure_workspace(&ws_id).await {
        return runtime_problem(error).into_response();
    }
    // The browser page is keyed by the Xihe session, so the factory needs the
    // `X-Session-Id` of *this* call. Read it before the request is consumed by the service.
    let session_id = req
        .headers()
        .get(SESSION_HEADER)
        .and_then(|value| value.to_str().ok())
        .unwrap_or_default()
        .to_string();
    CURRENT_WS_ID
        .scope(ws_id, async move {
            CURRENT_SESSION_ID
                .scope(session_id, async {
                    let Some(service) = MCP_SERVICE.get() else {
                        return (
                            StatusCode::INTERNAL_SERVER_ERROR,
                            AxumJson(serde_json::json!({
                                "code": "MCP_SERVICE_UNAVAILABLE",
                                "detail": "MCP service is not initialized",
                                "requestId": xihe_runtime::request_id::current(),
                            })),
                        )
                            .into_response();
                    };
                    let mut svc = service.clone();
                    match svc.call(req).await {
                        Ok(response) => response.map(axum::body::Body::new),
                        Err(error) => {
                            tracing::error!("workspace MCP request failed: {error}");
                            (
                                StatusCode::BAD_GATEWAY,
                                AxumJson(serde_json::json!({
                                    "code": "MCP_REQUEST_FAILED",
                                    "detail": "Workspace MCP request failed",
                                    "requestId": xihe_runtime::request_id::current(),
                                })),
                            )
                                .into_response()
                        }
                    }
                })
                .await
        })
        .await
}

/// 配置轮询：按会话 reconcile，不管理容器内 bridge。
/// - 仅处理 `Active`（ready）实例：暂停/停止态跳过，避免轮询解除暂停；
/// - 拉取失败保持现状（Err ≠ 空配置），不动已有会话；
/// - spec 变化/删除 → 停对应会话（下次调用惰性重建）。
pub(crate) async fn mcp_config_poll_loop(
    sessions: Arc<McpSessionManager>,
    registry: Arc<WorkspaceRegistry>,
    lifecycle: Arc<xihe_runtime::lifecycle::Lifecycle>,
    ensurer: Arc<WorkspaceEnsurer>,
    ct: tokio_util::sync::CancellationToken,
) {
    let cp_url = std::env::var("XIHE_CP_URL").unwrap_or_else(|_| "http://localhost:12631".into());
    let service_token = xihe_runtime::runtime_auth::service_token().unwrap_or_default();
    let mut interval = tokio::time::interval(mcp_session::CONFIG_POLL_INTERVAL);
    loop {
        tokio::select! {
            _ = ct.cancelled() => break,
            _ = interval.tick() => {
                let instances = registry.all_instances().await;
                for instance in &instances {
                    let ws_id = &instance.ws_id;
                    if instance.state != InstanceState::Active {
                        continue;
                    }
                    // ensure_workspace_materialized performs one targeted CP lookup even
                    // for a Registry hit, so a local hash is never compared only with
                    // itself.
                    if let Err(error) = ensurer.ensure_workspace_materialized(ws_id).await {
                        tracing::warn!(
                            "config poll: ensure_workspace failed for {ws_id}: {error}"
                        );
                        if let Err(transition_error) = lifecycle
                            .transition(
                                ws_id,
                                LifecycleState::Failed,
                                Some(&format!("config poll: {error}")),
                            )
                            .await
                        {
                            tracing::warn!(
                                workspace_id = %ws_id,
                                error = %transition_error,
                                "config poll: failed to record workspace failure"
                            );
                        }
                        continue;
                    }
                    // A failed poll must never be mistaken for "no servers
                    // configured". On error, keep the currently running sessions.
                    let (_hash, specs) =
                        match mcp_session::fetch_stdio_specs(&cp_url, &service_token, ws_id).await {
                            Ok(polled) => polled,
                            Err(error) => {
                                tracing::warn!(
                                    "config poll: stdio-servers fetch failed for {ws_id}: {error}; keeping current sessions"
                                );
                                continue;
                            }
                        };
                    for server_id in sessions.reconcile_specs(ws_id, specs).await {
                        tracing::info!(
                            "config poll: stopping changed/removed server {ws_id}/{server_id}"
                        );
                        sessions.stop_server(ws_id, &server_id).await;
                    }
                }
            }
        }
    }
    tracing::info!("MCP config polling stopped");
}
