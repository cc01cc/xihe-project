use super::*;

/// 会话状态查询（只读宿主注册表）。
pub(crate) async fn mcp_servers_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
) -> Result<AxumJson<serde_json::Value>, (StatusCode, AxumJson<serde_json::Value>)> {
    let instance = app
        .ensure_workspace(&ws_id)
        .await
        .map_err(runtime_problem)?;
    let servers = app.mcp_sessions.servers(&ws_id).await;
    let lane = mcp_session::McpExecutionLane::from_execution_mode(&instance.execution_mode);
    Ok(AxumJson(serde_json::json!({
        "servers": servers,
        "count": servers.len(),
        "executionMode": instance.execution_mode,
        "hostLane": lane.capability(),
    })))
}

/// 停止单个 stdio 会话（配置删除/排障入口）。
pub(crate) async fn mcp_session_stop_handler(
    Path((ws_id, server_id)): Path<(String, String)>,
    State(app): State<Arc<AppState>>,
) -> Result<AxumJson<serde_json::Value>, (StatusCode, AxumJson<serde_json::Value>)> {
    app.ensure_workspace(&ws_id)
        .await
        .map_err(runtime_problem)?;
    let known = app.mcp_sessions.spec(&ws_id, &server_id).await.is_some()
        || app
            .mcp_sessions
            .servers(&ws_id)
            .await
            .iter()
            .any(|snapshot| snapshot.server_id == server_id);
    if !known {
        return Err(runtime_problem(RuntimeError::McpSessionUnavailable {
            workspace_id: ws_id,
            server_id,
            detail: "server not configured".to_string(),
        }));
    }
    app.mcp_sessions.stop_server(&ws_id, &server_id).await;
    Ok(AxumJson(serde_json::json!({"status": "ok"})))
}

/// 惰性补齐 spec：缓存未命中时单次拉取 CP 配置（≤30s 轮询窗口内的首次调用也成功）。
pub(crate) async fn stdio_spec_for(
    app: &Arc<AppState>,
    ws_id: &str,
    server_id: &str,
) -> Result<StdioServerSpec, RuntimeError> {
    if let Some(spec) = app.mcp_sessions.spec(ws_id, server_id).await {
        return Ok(spec);
    }
    let cp_url = std::env::var("XIHE_CP_URL").unwrap_or_else(|_| "http://localhost:12631".into());
    let service_token = xihe_runtime::runtime_auth::service_token().unwrap_or_default();
    let (_hash, specs) = mcp_session::fetch_stdio_specs(&cp_url, &service_token, ws_id)
        .await
        .map_err(|detail| RuntimeError::McpSessionUnavailable {
            workspace_id: ws_id.to_string(),
            server_id: server_id.to_string(),
            detail,
        })?;
    for removed in app.mcp_sessions.reconcile_specs(ws_id, specs).await {
        app.mcp_sessions.stop_server(ws_id, &removed).await;
    }
    app.mcp_sessions
        .spec(ws_id, server_id)
        .await
        .ok_or_else(|| RuntimeError::McpSessionUnavailable {
            workspace_id: ws_id.to_string(),
            server_id: server_id.to_string(),
            detail: "server is not configured for this workspace".to_string(),
        })
}
