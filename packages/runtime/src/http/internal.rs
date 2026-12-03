//! internal / MCP / remote-mcp 路由族（自 `main.rs` 原样搬移，task-1262 刀 3）。
//!
//! 含：远程 MCP 调用 handler 与其错误映射、stdio MCP 会话、workspace MCP 端点、
//! CP 的 MCP 配置轮询循环，以及该族的请求类型 `RemoteMcpCallRequest`。
//! 函数体零改动；仅把顶层项改为 `pub(crate)` 并补齐 use。

use std::sync::Arc;
use std::time::Duration;

use axum::extract::State;
use axum::response::IntoResponse;
use axum::{Json as AxumJson, http::StatusCode};
use serde::Deserialize;

use tower::Service;
use xihe_runtime::error::RuntimeError;
use xihe_runtime::gateway::InstanceState;
use xihe_runtime::gateway::WorkspaceRegistry;
use xihe_runtime::hydrate::WorkspaceEnsurer;
use xihe_runtime::lifecycle::LifecycleState;
use xihe_runtime::mcp_session::StdioServerSpec;
use xihe_runtime::mcp_session::{self, McpSessionManager};
use xihe_runtime::remote_mcp::{
    RemoteMcpConnector, RemoteMcpError, RequestStateBinding, RequestStateStore,
    validate_endpoint_dns, validate_endpoint_with_allowlist,
};

use crate::AppState;
use crate::http_client;
use crate::runtime_problem;

use axum::extract::Path;
use axum::http::HeaderMap;

use crate::has_runtime_service_auth;
use crate::runtime_problem_with_header;
use crate::runtime_service_token;

use crate::CURRENT_SESSION_ID;
use crate::CURRENT_WS_ID;
use crate::MCP_SERVICE;
use crate::REMOTE_REQUEST_STATES;
use crate::SESSION_HEADER;

#[derive(Debug, Deserialize)]
pub(crate) struct RemoteMcpCallRequest {
    pub(crate) endpoint: String,
    pub(crate) tool: String,
    #[serde(default)]
    pub(crate) arguments: serde_json::Value,
    #[serde(rename = "userId")]
    pub(crate) user_id: String,
    pub(crate) scope: String,
    #[serde(rename = "requestState")]
    pub(crate) request_state: Option<serde_json::Value>,
    /// PLAN-242 M2: "no-auth" skips the CP token broker (public servers such
    /// as deepwiki ignore the placeholder Bearer, verified M1.3).
    #[serde(rename = "authMode", default)]
    pub(crate) auth_mode: String,
    /// PLAN-242 M2: when true, return tools/list instead of tools/call.
    #[serde(rename = "listTools", default)]
    pub(crate) list_tools: bool,
}

pub(crate) fn remote_mcp_error_response(
    error: RemoteMcpError,
) -> (
    StatusCode,
    [(axum::http::HeaderName, &'static str); 1],
    AxumJson<serde_json::Value>,
) {
    // PLAN-0654 T1.1–T1.3: keep the upstream status and a closed error category on the
    // wire so callers can tell "protocol rejected" / "not found" / "invalid response" /
    // "dns" / "refused" / "tls" / "generic transport" apart. User ruling (unchangeable):
    // the outward HTTP status stays 502 for every upstream/transport class — only
    // `code`/`category`/`upstreamStatus` carry the diagnosis (CP classify + agent retry
    // semantics depend on 5xx here). The upstream response body is never copied: a 401
    // body may contain token hints or internal hosts, so `detail` stays constant.
    let (status, code, category, upstream_status): (
        StatusCode,
        &'static str,
        &'static str,
        Option<u16>,
    ) = match error {
        RemoteMcpError::AuthorizationRequired => (
            StatusCode::UNAUTHORIZED,
            "authorization_required",
            "auth",
            None,
        ),
        RemoteMcpError::Cancelled => (
            StatusCode::from_u16(499).unwrap(),
            "cancelled",
            "cancelled",
            None,
        ),
        RemoteMcpError::Timeout => (StatusCode::REQUEST_TIMEOUT, "timeout", "timeout", None),
        RemoteMcpError::EndpointNotAllowed(_) => (
            StatusCode::UNPROCESSABLE_ENTITY,
            "endpoint_not_allowed",
            "endpoint",
            None,
        ),
        RemoteMcpError::InvalidEndpoint(_) => (
            StatusCode::BAD_REQUEST,
            "invalid_endpoint",
            "endpoint",
            None,
        ),
        RemoteMcpError::HttpStatus(upstream) => (
            StatusCode::BAD_GATEWAY,
            match upstream {
                StatusCode::NOT_ACCEPTABLE => "remote_mcp_protocol_not_acceptable",
                StatusCode::NOT_FOUND => "remote_mcp_upstream_not_found",
                _ => "remote_mcp_upstream_status_error",
            },
            match upstream {
                StatusCode::NOT_ACCEPTABLE => "protocol",
                _ => "upstream_status",
            },
            Some(upstream.as_u16()),
        ),
        RemoteMcpError::InvalidJson(_) | RemoteMcpError::InvalidResponse => (
            StatusCode::BAD_GATEWAY,
            "remote_mcp_invalid_response",
            "invalid_response",
            None,
        ),
        RemoteMcpError::Request(_) => (
            StatusCode::BAD_GATEWAY,
            "remote_mcp_transport_failed",
            "transport",
            None,
        ),
        RemoteMcpError::DnsFailed => (
            StatusCode::BAD_GATEWAY,
            "remote_mcp_dns_failed",
            "dns",
            None,
        ),
        RemoteMcpError::ConnectRefused => (
            StatusCode::BAD_GATEWAY,
            "remote_mcp_connect_refused",
            "connect",
            None,
        ),
        RemoteMcpError::TlsFailed => (
            StatusCode::BAD_GATEWAY,
            "remote_mcp_tls_failed",
            "tls",
            None,
        ),
        RemoteMcpError::TransportFailed => (
            StatusCode::BAD_GATEWAY,
            "remote_mcp_transport_failed",
            "transport",
            None,
        ),
        RemoteMcpError::JsonRpc(_) => {
            (StatusCode::BAD_GATEWAY, "remote_mcp_error", "jsonrpc", None)
        }
        RemoteMcpError::RequestStateInvalid => (
            StatusCode::UNPROCESSABLE_ENTITY,
            "request_state_invalid",
            "state",
            None,
        ),
    };
    (
        status,
        [(axum::http::header::CONTENT_TYPE, "application/problem+json")],
        AxumJson(serde_json::json!({
            "type": format!("https://xihe.dev/problems/{code}"),
            "title": "Remote MCP request failed",
            "status": status.as_u16(),
            "code": code.to_ascii_uppercase(),
            "category": category,
            "upstreamStatus": upstream_status,
            "detail": "Remote MCP request failed",
            "requestId": uuid::Uuid::new_v4().to_string()
        })),
    )
}

pub(crate) async fn remote_mcp_call_handler(
    Path((workspace_id, server_id)): Path<(String, String)>,
    State(app): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumJson(request): AxumJson<RemoteMcpCallRequest>,
) -> Result<
    AxumJson<serde_json::Value>,
    (
        StatusCode,
        [(axum::http::HeaderName, &'static str); 1],
        AxumJson<serde_json::Value>,
    ),
> {
    if !has_runtime_service_auth(&headers) {
        return Err((
            StatusCode::UNAUTHORIZED,
            [(axum::http::header::CONTENT_TYPE, "application/problem+json")],
            AxumJson(
                serde_json::json!({"type":"https://xihe.dev/problems/authorization-required","title":"Authorization required","status":401,"code":"AUTHORIZATION_REQUIRED","detail":"A service Bearer token is required","requestId":uuid::Uuid::new_v4().to_string()}),
            ),
        ));
    }
    // PLAN-242 M2: identity check only — remote execution lives outside the
    // sandbox, so no container is materialized. Unknown ids fail closed.
    app.ensure_workspace_identity(&workspace_id)
        .await
        .map_err(runtime_problem_with_header)?;
    if request.user_id.trim().is_empty() || request.scope.trim().is_empty() {
        return Err((
            StatusCode::BAD_REQUEST,
            [(axum::http::header::CONTENT_TYPE, "application/problem+json")],
            AxumJson(
                serde_json::json!({"type":"https://xihe.dev/problems/invalid-request","title":"Invalid request","status":400,"code":"INVALID_REQUEST","detail":"userId and scope are required","requestId":uuid::Uuid::new_v4().to_string()}),
            ),
        ));
    }
    if !request.list_tools && request.tool.trim().is_empty() {
        return Err((
            StatusCode::BAD_REQUEST,
            [(axum::http::header::CONTENT_TYPE, "application/problem+json")],
            AxumJson(
                serde_json::json!({"type":"https://xihe.dev/problems/invalid-request","title":"Invalid request","status":400,"code":"INVALID_REQUEST","detail":"tool is required","requestId":uuid::Uuid::new_v4().to_string()}),
            ),
        ));
    }
    let allowed_hosts = std::env::var("XIHE_REMOTE_MCP_ALLOWED_HOSTS")
        .ok()
        .map(|value| {
            value
                .split(',')
                .map(str::trim)
                .filter(|host| !host.is_empty())
                .map(ToOwned::to_owned)
                .collect::<Vec<_>>()
        })
        .unwrap_or_default();
    let endpoint = validate_endpoint_with_allowlist(&request.endpoint, &allowed_hosts)
        .map_err(remote_mcp_error_response)?;
    validate_endpoint_dns(&endpoint)
        .await
        .map_err(remote_mcp_error_response)?;

    let cp_url =
        std::env::var("XIHE_CP_URL").unwrap_or_else(|_| "http://localhost:12631".to_string());
    let service_token = runtime_service_token();
    let binding = RequestStateBinding {
        user_id: request.user_id.clone(),
        workspace_id: workspace_id.clone(),
        server_id: server_id.clone(),
        scope: request.scope.clone(),
    };
    // PLAN-242 M2: no-auth servers skip the CP token broker entirely; the
    // placeholder Bearer is ignored by public servers (verified M1.3).
    let no_auth = request.auth_mode.eq_ignore_ascii_case("no-auth");
    let store = REMOTE_REQUEST_STATES
        .get_or_init(RequestStateStore::default)
        .clone();
    if request.list_tools {
        let token = if no_auth {
            "no-auth".to_string()
        } else {
            fetch_remote_mcp_token(
                &cp_url,
                &service_token,
                &request.user_id,
                &workspace_id,
                &server_id,
                &request.scope,
            )
            .await
            .map_err(|error| {
                let (status, code) = match error {
                    RemoteMcpError::AuthorizationRequired => {
                        (StatusCode::UNAUTHORIZED, "authorization_required")
                    }
                    _ => (StatusCode::BAD_GATEWAY, "token_broker_unavailable"),
                };
                (status, [(axum::http::header::CONTENT_TYPE, "application/problem+json")], AxumJson(serde_json::json!({"type":format!("https://xihe.dev/problems/{code}"),"title":"Token broker failed","status":status.as_u16(),"code":code.to_ascii_uppercase(),"detail":"Token broker request failed","requestId":uuid::Uuid::new_v4().to_string()})))
            })?
        };
        let connector = RemoteMcpConnector::new_with_context(
            &request.endpoint,
            token,
            Duration::from_secs(30),
            binding,
            store,
        )
        .map_err(remote_mcp_error_response)?;
        let cancellation = tokio_util::sync::CancellationToken::new();
        connector
            .initialize(&cancellation)
            .await
            .map_err(remote_mcp_error_response)?;
        return connector
            .tools_list(&cancellation)
            .await
            .map(AxumJson)
            .map_err(remote_mcp_error_response);
    }
    let token = if no_auth {
        "no-auth".to_string()
    } else {
        fetch_remote_mcp_token(
            &cp_url,
            &service_token,
            &request.user_id,
            &workspace_id,
            &server_id,
            &request.scope,
        )
        .await
        .map_err(|error| {
            let (status, code) = match error {
                RemoteMcpError::AuthorizationRequired => {
                    (StatusCode::UNAUTHORIZED, "authorization_required")
                }
                _ => (StatusCode::BAD_GATEWAY, "token_broker_unavailable"),
            };
            (status, [(axum::http::header::CONTENT_TYPE, "application/problem+json")], AxumJson(serde_json::json!({"type":format!("https://xihe.dev/problems/{code}"),"title":"Token broker failed","status":status.as_u16(),"code":code.to_ascii_uppercase(),"detail":"Token broker request failed","requestId":uuid::Uuid::new_v4().to_string()})))
        })?
    };
    let result = run_remote_mcp_call(
        &request.endpoint,
        token,
        binding.clone(),
        store.clone(),
        &request.tool,
        request.arguments.clone(),
        request.request_state.clone(),
    )
    .await;
    let result = match result {
        // No-auth servers never enter the broker refresh loop (single attempt).
        Err(RemoteMcpError::AuthorizationRequired) if !no_auth => {
            let refreshed = fetch_remote_mcp_token(
                &cp_url,
                &service_token,
                &request.user_id,
                &workspace_id,
                &server_id,
                &request.scope,
            )
            .await
            .map_err(remote_mcp_error_response)?;
            run_remote_mcp_call(
                &request.endpoint,
                refreshed,
                binding,
                store,
                &request.tool,
                request.arguments,
                request.request_state,
            )
            .await
        }
        other => other,
    };
    result.map(AxumJson).map_err(remote_mcp_error_response)
}

pub(crate) async fn run_remote_mcp_call(
    endpoint: &str,
    token: String,
    binding: RequestStateBinding,
    request_states: RequestStateStore,
    tool: &str,
    arguments: serde_json::Value,
    request_state: Option<serde_json::Value>,
) -> Result<serde_json::Value, RemoteMcpError> {
    let connector = RemoteMcpConnector::new_with_context(
        endpoint,
        token,
        Duration::from_secs(30),
        binding,
        request_states,
    )?;
    let cancellation = tokio_util::sync::CancellationToken::new();
    connector.initialize(&cancellation).await?;
    connector.tools_list(&cancellation).await?;
    connector
        .tools_call_with_state(tool, arguments, request_state, &cancellation)
        .await
}

pub(crate) async fn fetch_remote_mcp_token(
    cp_url: &str,
    service_token: &str,
    user_id: &str,
    workspace_id: &str,
    server_id: &str,
    scope: &str,
) -> Result<String, RemoteMcpError> {
    let response = http_client()
        .post(format!(
            "{}/internal/v1/oauth/token",
            cp_url.trim_end_matches('/')
        ))
        .bearer_auth(service_token)
        .json(&serde_json::json!({
            "userId": user_id,
            "workspaceId": workspace_id,
            "serverId": server_id,
            "scope": scope,
        }))
        .send()
        .await
        .map_err(|error| {
            if error.is_timeout() {
                RemoteMcpError::Timeout
            } else {
                RemoteMcpError::Request(error)
            }
        })?;
    if response.status() == StatusCode::UNAUTHORIZED || response.status() == StatusCode::FORBIDDEN {
        return Err(RemoteMcpError::AuthorizationRequired);
    }
    if !response.status().is_success() {
        return Err(RemoteMcpError::HttpStatus(response.status()));
    }
    let body = response
        .json::<serde_json::Value>()
        .await
        .map_err(RemoteMcpError::InvalidJson)?;
    body.get("access_token")
        .and_then(serde_json::Value::as_str)
        .filter(|token| !token.is_empty())
        .map(ToOwned::to_owned)
        .ok_or_else(|| RemoteMcpError::JsonRpc("token broker response has no access token".into()))
}

/// PLAN-0347 T1.3（spec §6）：会话状态查询（只读宿主注册表）。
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

/// PLAN-0347 T1.3：停止单个 stdio 会话（配置删除/排障入口）。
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

/// PLAN-0347 T1.3：`/mcp/spawn` 已退役（会话由配置轮询 + 调用惰性管理）。
pub(crate) fn mcp_spawn_retired(ws_id: &str) -> (StatusCode, AxumJson<serde_json::Value>) {
    (
        StatusCode::GONE,
        AxumJson(serde_json::json!({
            "type": "https://xihe.dev/problems/mcp-session-endpoint-retired",
            "title": "Endpoint retired",
            "status": 410,
            "code": "MCP_SESSION_ENDPOINT_RETIRED",
            "detail": format!(
                "stdio MCP sessions for {ws_id} are managed lazily; call /mcp/stdio/{{server_id}} or inspect /mcp/servers"
            ),
            "requestId": uuid::Uuid::new_v4().to_string(),
        })),
    )
}

pub(crate) async fn mcp_spawn_retired_handler(
    Path(ws_id): Path<String>,
) -> (StatusCode, AxumJson<serde_json::Value>) {
    mcp_spawn_retired(&ws_id)
}

/// 惰性补齐 spec：缓存未命中时单次拉取 CP 配置（≤30s 轮询窗口内首次调用不再失败）。
pub(crate) async fn stdio_spec_for(
    app: &Arc<AppState>,
    ws_id: &str,
    server_id: &str,
) -> Result<StdioServerSpec, RuntimeError> {
    if let Some(spec) = app.mcp_sessions.spec(ws_id, server_id).await {
        return Ok(spec);
    }
    let cp_url = std::env::var("XIHE_CP_URL").unwrap_or_else(|_| "http://localhost:12631".into());
    let cp_api_token =
        std::env::var("XIHE_CP_API_TOKEN").unwrap_or_else(|_| "dev-token-not-secure".into());
    let (_hash, specs) = mcp_session::fetch_stdio_specs(&cp_url, &cp_api_token, ws_id)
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

/// PLAN-0347 T1.3：stdio 调用直达会话（不再经容器内 HTTP bridge）。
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
    // task-1008: the browser page is keyed by the Xihe session, so the factory needs the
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
                                "requestId": uuid::Uuid::new_v4().to_string(),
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
                                    "requestId": uuid::Uuid::new_v4().to_string(),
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

/// PLAN-0347 T1.3/T1.4：配置轮询改为会话 reconcile（不再管理 bridge）。
/// - 仅处理 `Active`（ready）实例：暂停/停止态跳过，避免轮询解除暂停（Q5 缺口 D）；
/// - 拉取失败保持现状（CHN-2：Err ≠ 空配置），不动已有会话；
/// - spec 变化/删除 → 停对应会话（下次调用惰性重建）。
pub(crate) async fn mcp_config_poll_loop(
    sessions: Arc<McpSessionManager>,
    registry: Arc<WorkspaceRegistry>,
    lifecycle: Arc<xihe_runtime::lifecycle::Lifecycle>,
    ensurer: Arc<WorkspaceEnsurer>,
    ct: tokio_util::sync::CancellationToken,
) {
    let cp_url = std::env::var("XIHE_CP_URL").unwrap_or_else(|_| "http://localhost:12631".into());
    let cp_api_token =
        std::env::var("XIHE_CP_API_TOKEN").unwrap_or_else(|_| "dev-token-not-secure".into());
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
                    // CHN-2: a failed poll must never be mistaken for "no servers
                    // configured". On error, keep the currently running sessions.
                    let (_hash, specs) =
                        match mcp_session::fetch_stdio_specs(&cp_url, &cp_api_token, ws_id).await {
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
