use std::sync::Arc;
use std::sync::OnceLock;
use std::sync::atomic::{AtomicBool, Ordering};

use axum::Json as AxumJson;
use axum::extract::Path;
use axum::extract::State;
use axum::middleware::{self, Next};
use axum::response::{IntoResponse, Response};
use axum::routing::{any, delete, get, post};
use axum::{
    Router,
    http::{HeaderMap, Request, StatusCode},
};
use rmcp::transport::streamable_http_server::session::local::LocalSessionManager;
use rmcp::transport::streamable_http_server::{StreamableHttpServerConfig, StreamableHttpService};
use std::path::PathBuf;
use std::time::Duration;
use tower_http::cors::{Any, CorsLayer};
use tracing_subscriber::EnvFilter;
use tracing_subscriber::prelude::*;

mod browser_tools;
mod http;
mod import_job;
mod workspace_events;
mod ws_file_handler;
use crate::import_job::ImportManager;
pub(crate) use http::checkpoint::*;
pub(crate) use http::internal::*;
pub(crate) use http::mcp_tools::*;
pub(crate) use http::process::*;
use http::reaper::{ReaperContext, idle_reaper_loop};
pub(crate) use http::workspace::*;
use tokio::sync::Mutex;
use workspace_events::WorkspaceEventWatchers;
use xihe_runtime::backend::{DockerBackend, SandboxBackend};
use xihe_runtime::build_info;
use xihe_runtime::checkpoint::CheckpointStorageMode;
use xihe_runtime::checkpoint::NestedRepoPolicy;
use xihe_runtime::checkpoint_api::CheckpointService;
use xihe_runtime::device;
use xihe_runtime::dotenv_loader;
use xihe_runtime::error::RuntimeError;
use xihe_runtime::executor::ExecutionEnd;
use xihe_runtime::executor::WorkspaceExecutionRouter;
use xihe_runtime::gateway::WorkspaceRegistry;
use xihe_runtime::heartbeat;
use xihe_runtime::hydrate::WorkspaceEnsurer;

#[cfg(test)]
#[cfg(test)]
use xihe_runtime::backend::SandboxHandle;
use xihe_runtime::mcp_session::McpSessionManager;
use xihe_runtime::observability as obs;
use xihe_runtime::process_guard::{self, DirectAttachProbeRequest};
#[cfg(test)]
use xihe_runtime::remote_mcp::RemoteMcpError;
use xihe_runtime::remote_mcp::RequestStateStore;
#[cfg(test)]
use xihe_runtime::sandbox::SecurityProfile;
use xihe_runtime::storage;
use xihe_runtime::workspace::WorkspaceManager;

/// Shared runtime state for Axum handlers — holds the routing registry
/// and the Docker-backed WorkspaceManager. This converges the former dual
/// path (registry vs manager) into a single handler-owned state: every
/// create/delete updates both, fail-closed on Docker errors.
#[derive(Clone)]
pub struct AppState {
    pub registry: Arc<WorkspaceRegistry>,
    pub manager: Arc<Mutex<WorkspaceManager>>,
    pub device_id: String,
    /// PLAN-0390: process-boot identity, regenerated on every Runtime start
    /// (unlike the persisted `device_id`). Exposed on the probes so CP can tell
    /// a restarted Runtime from a long-lived one.
    pub boot_id: String,
    /// PLAN-0393: Windows process job engine (Job Object ownership, bounded
    /// output, timeout/cancel/cleanup) for non-Docker execution modes.
    pub job_engine: Arc<xihe_runtime::job_engine::JobEngine>,
    pub workspace_ensurer: Arc<WorkspaceEnsurer>,
    pub router: Arc<WorkspaceExecutionRouter>,
    /// PLAN-0347 T1.3: stdio MCP sessions (`exec attach`), replacing the
    /// in-container HTTP bridge (Q2-A).
    pub mcp_sessions: Arc<McpSessionManager>,
    /// PLAN-0347 T1.1/T1.2: execution seam (`SandboxBackend`) used by the
    /// destroy path; the ensure path still resolves the CP spec first.
    pub sandbox_backend: Arc<dyn SandboxBackend>,
    /// Single authoritative lifecycle write path + shared workspace operation lock.
    pub lifecycle: Arc<xihe_runtime::lifecycle::Lifecycle>,
    /// PLAN-0338: Run checkpoint slices (shadow git engine, capture/restore locks).
    pub checkpoints: Arc<CheckpointService>,
    /// Readiness describes the Runtime process, not any particular Workspace.
    pub ready: Arc<AtomicBool>,
    pub imports: Arc<ImportManager>,
    pub(crate) workspace_event_watchers: WorkspaceEventWatchers,
}

impl AppState {
    pub async fn ensure_workspace(
        &self,
        workspace_id: &str,
    ) -> xihe_runtime::error::Result<xihe_runtime::gateway::XiheRuntimeInstance> {
        let operation_guard = self.lifecycle.operation_lock().lock(workspace_id).await;
        self.ensure_workspace_with_guard(operation_guard).await
    }

    async fn ensure_workspace_with_guard(
        &self,
        operation_guard: xihe_runtime::lifecycle::WorkspaceOperationGuard,
    ) -> xihe_runtime::error::Result<xihe_runtime::gateway::XiheRuntimeInstance> {
        let workspace_id = operation_guard.workspace_id();
        let instance = self
            .workspace_ensurer
            .ensure_workspace_materialized_with_guard(&operation_guard)
            .await?;
        // PLAN-0639 M1: watcher key = workspace_id:root_id; root_id defaults to workspace_id
        // for the legacy single-root shape (primary root invariant root[0].id = workspace.id).
        // PLAN-0639 M7 (VM14): hand the watcher the declared-root set so events under a
        // nested declared root are attributed to that root (D39-5b③).
        let declared_roots = self
            .workspace_ensurer
            .declared_roots(workspace_id)
            .await
            .unwrap_or_default();
        if let Err(error) = self
            .workspace_event_watchers
            .ensure(
                workspace_id,
                workspace_id,
                &instance.workspace_path,
                declared_roots,
            )
            .await
        {
            tracing::warn!(
                "workspace filesystem watcher unavailable workspaceId={} error={}",
                workspace_id,
                error
            );
        }
        Ok(instance)
    }

    /// PLAN-242 M2: identity-only check for remote MCP calls (no container).
    pub async fn ensure_workspace_identity(
        &self,
        workspace_id: &str,
    ) -> xihe_runtime::error::Result<()> {
        self.workspace_ensurer
            .ensure_workspace_identity(workspace_id)
            .await
    }

    /// PLAN-0470 (decision #17): point the checkpoint engine at the validated
    /// ExecutionSpec/materialized path for this workspace before any checkpoint
    /// operation; falls back to the legacy `<hostRoot>/<workspaceId>` layout
    /// when the workspace is not materialized in this Runtime process.
    ///
    /// PLAN-0639 M7 (VM11/VM13): also refreshes the workspace's declared roots into
    /// the same engine, which is what makes `capture_for_root` route to a real
    /// per-root shadow repo and work tree instead of the workspace path. A spec
    /// fetch failure is non-fatal here (the engine keeps the primary root and the
    /// capture degrades exactly as before), but it is logged because it silently
    /// downgrades multi-root checkpointing to primary-only.
    pub async fn refresh_checkpoint_work_tree(&self, workspace_id: &str) {
        match self.registry.get(workspace_id).await {
            Some(instance) => {
                self.checkpoints
                    .set_work_tree(workspace_id, PathBuf::from(&instance.workspace_path));
                match self.workspace_ensurer.declared_roots(workspace_id).await {
                    Ok(roots) => self.checkpoints.set_declared_roots(workspace_id, roots),
                    Err(error) => {
                        tracing::warn!(
                            workspace_id,
                            error = %error,
                            "declared roots unavailable; checkpoint routing stays primary-root only"
                        );
                        self.checkpoints.clear_declared_roots(workspace_id);
                    }
                }
            }
            None => {
                self.checkpoints.clear_work_tree(workspace_id);
                self.checkpoints.clear_declared_roots(workspace_id);
            }
        }
    }
}

static HTTP_CLIENT: OnceLock<reqwest::Client> = OnceLock::new();
static REMOTE_REQUEST_STATES: OnceLock<RequestStateStore> = OnceLock::new();

fn http_client() -> &'static reqwest::Client {
    HTTP_CLIENT.get_or_init(|| {
        reqwest::Client::builder()
            .timeout(std::time::Duration::from_secs(30))
            .build()
            .expect("failed to create HTTP client")
    })
}

tokio::task_local! {
    static CURRENT_WS_ID: String;
    /// task-1008: the Xihe session id (`X-Session-Id`), threaded to the MCP service
    /// factory so the browser page can be keyed by session instead of by MCP protocol
    /// session (CP→Runtime stays stateless, decision #34).
    static CURRENT_SESSION_ID: String;
}

/// Header the Agent sends on every tool call (`mcp_client.py`: `X-Session-Id`).
pub const SESSION_HEADER: &str = "x-session-id";

static MCP_SERVICE: OnceLock<StreamableHttpService<XiheRuntime, LocalSessionManager>> =
    OnceLock::new();

fn normalize_runtime_log_level(level_name: &str) -> String {
    let normalized = level_name.trim().to_ascii_lowercase();
    match normalized.as_str() {
        "trace" | "debug" | "info" | "warn" | "error" => normalized,
        "warning" => "warn".to_string(),
        "critical" => "error".to_string(),
        _ => "info".to_string(),
    }
}

fn resolve_runtime_log_filter_with(
    runtime_log_filter: Option<&str>,
    runtime_level: Option<&str>,
    global_level: Option<&str>,
) -> EnvFilter {
    if let Some(runtime_log_filter) = runtime_log_filter.filter(|value| !value.is_empty()) {
        return EnvFilter::try_new(with_timeout_target(runtime_log_filter)).unwrap_or_else(|_| {
            EnvFilter::new(with_timeout_target("xihe_runtime=info,rmcp=info"))
        });
    }

    let level = runtime_level
        .filter(|value| !value.is_empty())
        .or(global_level.filter(|value| !value.is_empty()))
        .map(normalize_runtime_log_level)
        .unwrap_or_else(|| "info".to_string());

    EnvFilter::new(with_timeout_target(&format!(
        "xihe_runtime={level},rmcp={level}"
    )))
}

/// PLAN-0308 M1（spec S5.1/V10）：工具超时署名日志用独立 target `timeout`，
/// 不在 `xihe_runtime` 前缀下——必须显式放行，否则三跳时间线缺 Runtime 一层。
fn with_timeout_target(filter: &str) -> String {
    if filter
        .split(',')
        .any(|directive| directive.trim_start().starts_with("timeout"))
    {
        return filter.to_string();
    }
    format!("{filter},timeout=info")
}

/// M2-3.5: readiness probe — grill B double endpoint.
/// `/health` is always 200 (liveness), `/ready` is 200 only after `ready` flag true.
async fn ready(State(app): State<Arc<AppState>>) -> impl IntoResponse {
    let version = env!("CARGO_PKG_VERSION");
    // task-238/BL-324：值来自构建期埋点（`build.rs`），见 `xihe_runtime::build_info`。
    // 读不到时是 `unknown` 而不是空串/null，见该模块文档「为什么不是空串」。
    let commit = build_info::build_commit();
    if app.ready.load(Ordering::Relaxed) {
        (
            StatusCode::OK,
            AxumJson(serde_json::json!({
                "status": "ready",
                "deviceId": app.device_id,
                "version": version,
                "commit": commit,
            })),
        )
            .into_response()
    } else {
        (
            StatusCode::SERVICE_UNAVAILABLE,
            AxumJson(serde_json::json!({
                "status": "not_ready",
                "deviceId": app.device_id,
                "version": version,
                "commit": commit,
            })),
        )
            .into_response()
    }
}

// PLAN-0534 的 commit 读面已迁到 `xihe_runtime::build_info`（task-238/BL-324）：
// 先读**构建期埋入**的值，`XIHE_BUILD_COMMIT` 降级为「埋点缺失时的部署期覆盖位」，
// 两者都没有 ⇒ `unknown`（不再回落到 `None`/null，因为「读不到」必须与「值是空」可区分）。
// 旧函数体（只读 env、非法值默默变 None）已删——有钱难买早知道：quiet fallback 就是
// 「字段恒为 null 但没人知道为什么」的那个形态。

fn runtime_error_status(error: &RuntimeError) -> StatusCode {
    match error {
        RuntimeError::ExecutionSpecNotFound(_)
        | RuntimeError::WorkspaceNotFound(_)
        | RuntimeError::SandboxNotFound(_) => StatusCode::NOT_FOUND,
        RuntimeError::ExecutionSpecUnavailable { .. }
        | RuntimeError::WorkspaceMaterializationFailed { .. }
        | RuntimeError::McpSessionUnavailable { .. }
        | RuntimeError::Unsupported { .. }
        | RuntimeError::Docker(_) => StatusCode::SERVICE_UNAVAILABLE,
        RuntimeError::McpSessionFailed { .. } => StatusCode::BAD_GATEWAY,
        RuntimeError::McpSessionBusy { .. } => StatusCode::TOO_MANY_REQUESTS,
        RuntimeError::ProcessTimeout { .. } => StatusCode::GATEWAY_TIMEOUT,
        RuntimeError::ProcessCancelled { .. } => StatusCode::CONFLICT,
        RuntimeError::ProcessTreeCleanupFailed { .. } => StatusCode::INTERNAL_SERVER_ERROR,
        RuntimeError::InvalidExecutionSpec { .. } => StatusCode::UNPROCESSABLE_ENTITY,
        RuntimeError::PathTraversal { .. } | RuntimeError::SymlinkEscape { .. } => {
            StatusCode::FORBIDDEN
        }
        RuntimeError::InvalidPath(_) => StatusCode::BAD_REQUEST,
        // PLAN-0345 (decision #7/#11): explicit destroy conflict surfaces as 409,
        // never as 502 collapse.
        RuntimeError::WorkspaceDestroying { .. } => StatusCode::CONFLICT,
        RuntimeError::WorkspaceBusy { .. } => StatusCode::CONFLICT,
        _ => StatusCode::INTERNAL_SERVER_ERROR,
    }
}

fn runtime_error_code(error: &RuntimeError) -> &'static str {
    match error {
        RuntimeError::ExecutionSpecNotFound(_)
        | RuntimeError::WorkspaceNotFound(_)
        | RuntimeError::SandboxNotFound(_) => "WORKSPACE_NOT_FOUND",
        RuntimeError::ExecutionSpecUnavailable { .. } => "EXECUTION_SPEC_UNAVAILABLE",
        RuntimeError::McpSessionUnavailable { .. } => "MCP_SESSION_UNAVAILABLE",
        RuntimeError::McpSessionFailed { .. } => "MCP_SESSION_FAILED",
        RuntimeError::McpSessionBusy { .. } => "MCP_SESSION_BUSY",
        RuntimeError::ProcessTimeout { .. } => "PROCESS_TIMEOUT",
        RuntimeError::ProcessCancelled { .. } => "PROCESS_CANCELLED",
        RuntimeError::ProcessTreeCleanupFailed { .. } => "PROCESS_TREE_CLEANUP_FAILED",
        RuntimeError::ProcessExited { .. } => "PROCESS_EXITED",
        RuntimeError::InvalidExecutionSpec { .. } => "EXECUTION_SPEC_INVALID",
        RuntimeError::WorkspaceMaterializationFailed { .. } => "WORKSPACE_MATERIALIZATION_FAILED",
        RuntimeError::WorkspaceDestroying { .. } => "WORKSPACE_DESTROYING",
        RuntimeError::WorkspaceBusy { .. } => "WORKSPACE_BUSY",
        RuntimeError::Unsupported { .. } => "CAPABILITY_UNAVAILABLE",
        RuntimeError::PathTraversal { .. } | RuntimeError::SymlinkEscape { .. } => "FORBIDDEN",
        RuntimeError::InvalidPath(_) => "INVALID_REQUEST",
        _ => "RUNTIME_ERROR",
    }
}

fn runtime_problem(error: RuntimeError) -> (StatusCode, AxumJson<serde_json::Value>) {
    let status = runtime_error_status(&error);
    let code = runtime_error_code(&error);
    (
        status,
        AxumJson(serde_json::json!({
            "type": format!("https://xihe.dev/problems/{}", code.to_ascii_lowercase()),
            "title": status.canonical_reason().unwrap_or("Runtime request failed"),
            "status": status.as_u16(),
            "code": code,
            "detail": error.to_string(),
            "requestId": uuid::Uuid::new_v4().to_string(),
        })),
    )
}

fn runtime_problem_with_header(
    error: RuntimeError,
) -> (
    StatusCode,
    [(axum::http::HeaderName, &'static str); 1],
    AxumJson<serde_json::Value>,
) {
    let (status, body) = runtime_problem(error);
    (
        status,
        [(axum::http::header::CONTENT_TYPE, "application/problem+json")],
        body,
    )
}

fn runtime_service_token() -> String {
    std::env::var("XIHE_CP_API_TOKEN").unwrap_or_else(|_| "dev-token-not-secure".to_string())
}

fn has_runtime_service_auth(headers: &HeaderMap) -> bool {
    let expected = runtime_service_token();
    headers
        .get(axum::http::header::AUTHORIZATION)
        .and_then(|value| value.to_str().ok())
        .and_then(|value| value.strip_prefix("Bearer "))
        .is_some_and(|token| !token.is_empty() && token == expected)
}

async fn internal_auth_middleware(request: Request<axum::body::Body>, next: Next) -> Response {
    if obs::is_public_probe(&request) || has_runtime_service_auth(request.headers()) {
        return next.run(request).await;
    }
    let request_id = uuid::Uuid::new_v4().to_string();
    (
        StatusCode::UNAUTHORIZED,
        [(axum::http::header::CONTENT_TYPE, "application/problem+json")],
        AxumJson(serde_json::json!({
            "type": "https://xihe.dev/problems/authorization-required",
            "title": "Authorization required",
            "status": 401,
            "code": "AUTHORIZATION_REQUIRED",
            "detail": "A service Bearer token is required",
            "requestId": request_id
        })),
    )
        .into_response()
}

/// PLAN-0317 T2.3（决策 #13）：取消的有界等待——容器回帧后 CP 才能落
/// `cancelled`；未确认则由 CP 落 `aborted` 并交给追偿（决策 #14）。
const CANCEL_CONFIRM_WAIT: Duration = Duration::from_secs(6);

/// 取消端点状态映射（纯函数，便于单测）。
fn cancel_status(end: Option<ExecutionEnd>) -> (&'static str, bool) {
    match end {
        Some(ExecutionEnd::Cancelled { confirmed: true }) => ("cancelled", true),
        Some(ExecutionEnd::Cancelled { confirmed: false }) => ("unconfirmed", false),
        // 执行在我们到达前已自然结束：取消未命中，不得覆盖既有事实。
        Some(ExecutionEnd::Completed) => ("already_finished", false),
        None => ("unconfirmed", false),
    }
}

/// 内部取消端点：按 (workspaceId, toolCallId) 定位在途执行并触发中止，
/// 有界等待容器确认。找不到 → 404（幂等，不算错误）。
async fn cancel_execution_handler(
    State(state): State<Arc<AppState>>,
    Path((ws_id, tool_call_id)): Path<(String, String)>,
) -> Response {
    let in_flight = state.router.in_flight();
    let Some(mut outcome) = in_flight.request_termination(&ws_id, &tool_call_id) else {
        let request_id = uuid::Uuid::new_v4().to_string();
        return (
            StatusCode::NOT_FOUND,
            [(axum::http::header::CONTENT_TYPE, "application/problem+json")],
            AxumJson(serde_json::json!({
                "type": "https://xihe.dev/problems/execution-not-found",
                "title": "Execution not found",
                "status": 404,
                "code": "EXECUTION_NOT_FOUND",
                "detail": "No in-flight execution for this workspace and tool call",
                "requestId": request_id
            })),
        )
            .into_response();
    };
    let waited = tokio::time::timeout(
        CANCEL_CONFIRM_WAIT,
        outcome.wait_for(|value| value.is_some()),
    )
    .await;
    let end = match waited {
        Ok(Ok(value)) => *value,
        _ => None,
    };
    let (status, confirmed) = cancel_status(end);
    (
        StatusCode::OK,
        AxumJson(serde_json::json!({"status": status, "confirmed": confirmed})),
    )
        .into_response()
}

async fn request_id_middleware(request: Request<axum::body::Body>, next: Next) -> Response {
    let request_id = request
        .headers()
        .get("x-request-id")
        .and_then(|value| value.to_str().ok())
        .filter(|value| !value.is_empty() && value.len() <= 128)
        .map(|value| value.to_string())
        .unwrap_or_else(|| uuid::Uuid::new_v4().to_string());
    let span = tracing::info_span!("request", request_id = %request_id);
    let mut response = tracing::Instrument::instrument(next.run(request), span).await;
    if let Ok(value) = axum::http::HeaderValue::from_str(&request_id) {
        response.headers_mut().insert("x-request-id", value);
    }
    response
}

/// `GET /internal/v1/runtime/diagnostics` — ops projection; carries no secrets
/// and never workspace contents.
async fn runtime_diagnostics_handler(State(app): State<Arc<AppState>>) -> Response {
    let checkpoint = app.checkpoints.diagnostics().await;
    AxumJson(serde_json::json!({
        "deviceId": app.device_id,
        "bootId": app.boot_id,
        "status": "ok",
        "checkpoint": checkpoint,
    }))
    .into_response()
}

/// Probe a direct-attach backend before CP persists a Workspace binding.
///
/// This endpoint reports backend availability only. It does not materialize a
/// Workspace and never returns a host path to a caller other than CP.
async fn direct_attach_probe_handler(
    AxumJson(request): AxumJson<DirectAttachProbeRequest>,
) -> Result<
    AxumJson<process_guard::BackendCapabilitySnapshot>,
    (StatusCode, AxumJson<serde_json::Value>),
> {
    process_guard::probe_direct_attach(request)
        .await
        .map(AxumJson)
        .map_err(runtime_problem)
}

/// Host root for the Run-checkpoint shadow repositories. Mirrors the hydrate
/// contract: `XIHE_WORKSPACE_HOST_ROOT` is the only source; a relative legacy
/// value is absolutized once, and the fallback keeps a misconfigured process
/// from writing to an absolute system path.
fn runtime_checkpoint_host_root() -> PathBuf {
    match storage::host_root_from_env() {
        Ok(root) => root,
        Err(detail) => {
            let fallback = storage::absolutize_path(std::path::Path::new(".xihe-workspaces"));
            tracing::warn!(
                %detail,
                resolved = %fallback.display(),
                "XIHE_WORKSPACE_HOST_ROOT is not configured; Run checkpoints resolve against the process-local .xihe-workspaces"
            );
            fallback
        }
    }
}

/// P1 dual-write configuration. `git` is the default and must not create a
/// store; `dual` requires a valid store and fails startup on bad VERSION.
fn runtime_checkpoint_storage(
    host_root: &std::path::Path,
) -> anyhow::Result<(CheckpointStorageMode, PathBuf)> {
    let raw = std::env::var("XIHE_CHECKPOINT_STORAGE").unwrap_or_else(|_| "git".to_string());
    let mode = CheckpointStorageMode::parse(&raw)
        .map_err(|error| anyhow::anyhow!("invalid XIHE_CHECKPOINT_STORAGE: {error}"))?;
    if mode == CheckpointStorageMode::Self_ {
        let environment = std::env::var("XIHE_ENV")
            .unwrap_or_default()
            .to_ascii_lowercase();
        if environment != "dev" && environment != "staging" {
            anyhow::bail!("SELF_MODE_FORBIDDEN: self mode requires XIHE_ENV=dev|staging");
        }
        if std::env::var("XIHE_CHECKPOINT_SELF_ACK").as_deref() != Ok("1") {
            anyhow::bail!("SELF_ACK_REQUIRED: set XIHE_CHECKPOINT_SELF_ACK=1 to enable self mode");
        }
    }
    let store_root = match std::env::var("XIHE_CHECKPOINT_STORE_PATH") {
        Ok(value) if !value.trim().is_empty() => PathBuf::from(value),
        _ => host_root.join(".xihe-store"),
    };
    Ok((mode, store_root))
}

fn runtime_checkpoint_gc_enabled() -> anyhow::Result<bool> {
    match std::env::var("XIHE_CHECKPOINT_GC")
        .unwrap_or_else(|_| "auto".to_string())
        .to_ascii_lowercase()
        .as_str()
    {
        "auto" => Ok(true),
        "off" => Ok(false),
        other => anyhow::bail!("invalid XIHE_CHECKPOINT_GC: {other:?} (expected auto|off)"),
    }
}

/// Nested-repository capture policy (PLAN-0361). Default `flatten` (L1): nested
/// repositories are captured file-by-file and restorable. `opaque` restores the
/// legacy PLAN-0338 gitlink behavior; `reject` refuses such captures with an
/// explicit `NESTED_REPO_LIMIT` degraded reason. `XIHE_CHECKPOINT_NESTED_POLICY`
/// selects the policy; the legacy `XIHE_CHECKPOINT_REJECT_NESTED_REPOS=true`
/// still forces `reject`.
fn runtime_checkpoint_nested_repo_policy() -> NestedRepoPolicy {
    if let Ok(value) = std::env::var("XIHE_CHECKPOINT_NESTED_POLICY") {
        match value.trim().to_ascii_lowercase().as_str() {
            "opaque" => return NestedRepoPolicy::Opaque,
            "reject" => return NestedRepoPolicy::Reject,
            "flatten" | "" => {}
            other => {
                tracing::warn!(
                    value = other,
                    "unknown XIHE_CHECKPOINT_NESTED_POLICY; using default flatten"
                );
            }
        }
    }
    let reject = std::env::var("XIHE_CHECKPOINT_REJECT_NESTED_REPOS")
        .is_ok_and(|value| value.eq_ignore_ascii_case("true") || value == "1");
    if reject {
        NestedRepoPolicy::Reject
    } else {
        NestedRepoPolicy::Flatten
    }
}

/// Internal HTTP surface (frozen routes). Kept as one function so the route
/// table is exercised by handler tests without starting a listener.
pub(crate) fn build_app_router(app_state: &Arc<AppState>) -> Router {
    let cors = CorsLayer::new()
        .allow_origin(Any)
        .allow_methods(Any)
        .allow_headers(Any);

    Router::new()
        .route("/health", get(obs::health))
        .route("/ready", get(ready))
        .route("/metrics", get(obs::metrics_handler))
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/executions/{tool_call_id}/cancel",
            post(cancel_execution_handler),
        )
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/mcp",
            any(workspace_mcp_handler),
        )
        .route(
            "/internal/v1/runtime/workspaces",
            post(create_workspace_handler),
        )
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/status",
            get(workspace_status_handler),
        )
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/materialize",
            post(workspace_materialize_handler),
        )
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/release",
            post(workspace_release_handler),
        )
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/imports",
            post(workspace_import_start_handler),
        )
        .route(
            "/internal/v1/runtime/source-directory",
            post(source_directory_handler),
        )
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/imports/{import_id}",
            get(workspace_import_status_handler),
        )
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/imports/{import_id}/cancel",
            post(workspace_import_cancel_handler),
        )
        .route(
            "/internal/v1/runtime/workspaces/delete",
            post(delete_workspace_handler),
        )
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/mcp/spawn",
            post(mcp_spawn_retired_handler),
        )
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/mcp/servers",
            get(mcp_servers_handler),
        )
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/mcp/servers/{server_id}",
            delete(mcp_session_stop_handler),
        )
        .route(
            "/internal/v1/runtime/remote-mcp/{workspace_id}/{server_id}/call",
            post(remote_mcp_call_handler),
        )
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/mcp/stdio/{server_id}",
            post(mcp_stdio_handler),
        )
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/checkpoints/capture",
            post(capture_checkpoint_handler),
        )
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/checkpoints/gc",
            post(checkpoint_gc_handler),
        )
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/checkpoints/cleanup",
            post(checkpoint_cleanup_handler),
        )
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/checkpoints/revert/preview",
            post(restore_preview_handler),
        )
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/checkpoints/revert",
            post(restore_execute_handler),
        )
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/checkpoints/blob",
            get(checkpoint_blob_handler),
        )
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/git-status",
            get(workspace_git_status_handler),
        )
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/git-diff",
            get(workspace_git_diff_handler),
        )
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/git-log",
            get(workspace_git_log_handler),
        )
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/git-facts",
            get(workspace_git_facts_handler),
        )
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/nested-repos",
            get(nested_repos_handler),
        )
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/nested-repos/classify",
            post(classify_nested_repos_handler),
        )
        .route(
            "/internal/v1/runtime/diagnostics",
            get(runtime_diagnostics_handler),
        )
        .route(
            "/internal/v1/runtime/capabilities/direct-attach/probe",
            post(direct_attach_probe_handler),
        )
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/jobs/status",
            post(workspace_job_status_handler),
        )
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/jobs/output",
            post(workspace_job_output_handler),
        )
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/jobs/cancel",
            post(workspace_job_cancel_handler),
        )
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/jobs/cleanup",
            post(workspace_job_cleanup_handler),
        )
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/jobs/capabilities",
            post(workspace_job_capabilities_handler),
        )
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/jobs/start",
            post(workspace_job_start_handler),
        )
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/files/read",
            post(ws_file_handler::handle_read_file),
        )
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/files/write/{*path}",
            post(ws_file_handler::handle_write_binary),
        )
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/files/list",
            post(ws_file_handler::handle_list_directory),
        )
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/files/delete",
            post(ws_file_handler::handle_delete_file),
        )
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/files/mkdir",
            post(ws_file_handler::handle_mkdir),
        )
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/files/stat",
            post(ws_file_handler::handle_stat),
        )
        .route(
            "/internal/v1/runtime/workspaces/{ws_id}/files/search",
            post(ws_file_handler::handle_search_files),
        )
        .layer(middleware::from_fn(internal_auth_middleware))
        .layer(middleware::from_fn(request_id_middleware))
        .layer(middleware::from_fn(obs::http_metrics_middleware))
        .layer(cors)
        .with_state(Arc::clone(app_state))
}

fn main() -> anyhow::Result<()> {
    let args: Vec<String> = std::env::args().skip(1).collect();
    // task-238：判据命令 —— 直接读**产物里**埋的构建身份，不连栈、不依赖 env、不启动 tokio。
    // 它回答的是「这个二进制是谁编译的」；「正在跑的那个进程是谁编译的」查 `GET /ready` 的 commit。
    if args.iter().any(|arg| arg == "--print-build-commit") {
        println!("{}", xihe_runtime::build_info::build_commit());
        return Ok(());
    }
    if args.iter().any(|arg| arg == "--file-worker") {
        return tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()?
            .block_on(xihe_runtime::file_worker::run(&args));
    }
    // PLAN-0307 T3.1/T3.5: config loading (env chain + CLI --set) runs before the
    // Tokio runtime starts so process-env writes stay on the main thread.
    let cli_overrides = dotenv_loader::parse_cli_overrides(&args).map_err(anyhow::Error::msg)?;
    dotenv_loader::load(&cli_overrides);
    // PLAN-0307 T3.4: reject dangerous factory defaults in prod (WARN in dev/test).
    xihe_runtime::security_defaults::enforce()?;

    tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()?
        .block_on(run())
}

async fn run() -> anyhow::Result<()> {
    // CP configuration is optional at startup. Keep readiness independent from CP and
    // refresh the optional config client after the HTTP listener is available.
    let log_dir = std::env::var("XIHE_LOG_DIR").unwrap_or_else(|_| "logs".to_string());
    let log_level = std::env::var("XIHE_LOG_LEVEL").ok();
    let runtime_log_level = std::env::var("XIHE_LOG_LEVEL_RUNTIME").ok();
    let runtime_log_filter = std::env::var("XIHE_RUNTIME_LOG_FILTER").ok();
    let log_path = PathBuf::from(&log_dir).join("runtime.log");
    if let Some(parent) = log_path.parent() {
        std::fs::create_dir_all(parent).ok();
    }
    let file_appender = tracing_appender::rolling::daily(log_dir, "runtime.log");
    let (non_blocking_file, _guard) = tracing_appender::non_blocking(file_appender);

    tracing_subscriber::registry()
        .with(resolve_runtime_log_filter_with(
            runtime_log_filter.as_deref(),
            runtime_log_level.as_deref(),
            log_level.as_deref(),
        ))
        .with(
            tracing_subscriber::fmt::layer()
                .with_writer(|| xihe_runtime::log_redact::RedactingWriter::new(std::io::stdout())),
        )
        .with(
            tracing_subscriber::fmt::layer()
                .with_writer(xihe_runtime::log_redact::RedactingMakeWriter::new(
                    non_blocking_file,
                ))
                .with_ansi(false)
                .json(),
        )
        .init();

    let runtime_host = std::env::var("XIHE_RUNTIME_HOST").unwrap_or_else(|_| "0.0.0.0".to_string());
    let runtime_port = std::env::var("XIHE_RUNTIME_PORT")
        .ok()
        .and_then(|value| value.parse::<u16>().ok())
        .unwrap_or(12633);
    let bind_addr = format!("{runtime_host}:{runtime_port}");

    let registry = Arc::new(WorkspaceRegistry::new());
    let manager = Arc::new(Mutex::new(WorkspaceManager::new()));
    let lifecycle = Arc::new(xihe_runtime::lifecycle::Lifecycle::new(
        registry.clone(),
        Arc::new(xihe_runtime::lifecycle::WorkspaceOperationLock::new()),
    ));
    let workspace_ensurer = Arc::new(WorkspaceEnsurer::from_env(
        lifecycle.clone(),
        manager.clone(),
    ));
    let router = Arc::new(WorkspaceExecutionRouter::new(
        workspace_ensurer.clone(),
        manager.clone(),
        registry.clone(),
        Arc::new(xihe_runtime::job_engine::JobEngine::new(
            "test-boot",
            std::env::temp_dir().join("xihe-runtime-router-job-output"),
        )),
    ));
    // PLAN-0347 T1.3: stdio MCP sessions (exec attach directly into the
    // workspace container; no in-container HTTP bridge).
    let mcp_sessions = Arc::new(
        McpSessionManager::new()
            .map_err(|error| anyhow::anyhow!("mcp session manager init failed: {error}"))?,
    );
    // PLAN-0347 T1.1/T1.2: execution seam object (single Docker implementation).
    let sandbox_backend: Arc<dyn SandboxBackend> = Arc::new(DockerBackend::new(
        workspace_ensurer.clone(),
        manager.clone(),
        router.clone(),
    ));
    // M2-3.1: device_id persistence (grill A random UUID file)
    let state_dir = device::resolve_state_dir();
    let device_id = match device::ensure_device_id(&state_dir).await {
        Ok(id) => id,
        Err(e) => {
            tracing::warn!(
                "device_id init failed (state_dir={:?}): {}, using ephemeral",
                state_dir,
                e
            );
            uuid::Uuid::new_v4().to_string()
        }
    };

    // A previous Runtime process may have exited before its graceful shutdown
    // handler ran. Remove only stale workspace containers owned by this run (or
    // unlabelled dev containers when no isolated E2E run is active); never touch
    // another isolated E2E run's containers.
    {
        let mut manager = manager.lock().await;
        if let Err(error) = manager.cleanup_orphans().await {
            tracing::warn!("runtime orphan cleanup failed: {}", error);
        }
    }

    let readiness = Arc::new(AtomicBool::new(true));
    // PLAN-0393: job output lives under the Runtime state dir; a previous
    // process's directories are unreachable (handles are not persisted), so
    // they are reaped on startup.
    let job_boot_id = uuid::Uuid::new_v4().to_string();
    let job_engine = Arc::new(xihe_runtime::job_engine::JobEngine::new(
        job_boot_id.clone(),
        device::resolve_state_dir().join("job-output"),
    ));
    let orphan_job_dirs = job_engine.reap_orphan_output_dirs();
    if orphan_job_dirs > 0 {
        tracing::info!(
            dirs = orphan_job_dirs,
            "PLAN-0393: reclaimed orphan job output directories"
        );
    }
    let checkpoint_host_root = runtime_checkpoint_host_root();
    let (checkpoint_storage, checkpoint_store_path) =
        runtime_checkpoint_storage(&checkpoint_host_root)?;
    let checkpoint_gc_enabled = runtime_checkpoint_gc_enabled()?;
    let checkpoint_service = CheckpointService::new(checkpoint_host_root)
        .with_nested_repo_policy(runtime_checkpoint_nested_repo_policy())
        .with_checkpoint_storage(checkpoint_storage, checkpoint_store_path)?
        .with_gc_enabled(checkpoint_gc_enabled);
    if checkpoint_storage == CheckpointStorageMode::Self_ {
        checkpoint_service
            .validate_self_startup()
            .map_err(anyhow::Error::msg)?;
    }
    let app_state = Arc::new(AppState {
        registry: registry.clone(),
        manager: manager.clone(),
        device_id: device_id.clone(),
        boot_id: job_boot_id,
        workspace_ensurer: workspace_ensurer.clone(),
        router: router.clone(),
        job_engine: job_engine.clone(),
        mcp_sessions: mcp_sessions.clone(),
        sandbox_backend: sandbox_backend.clone(),
        lifecycle: lifecycle.clone(),
        checkpoints: Arc::new(checkpoint_service),
        ready: readiness.clone(),
        imports: Arc::new(ImportManager::new()),
        workspace_event_watchers: WorkspaceEventWatchers::default(),
    });
    // `readiness` and `workspace_ensurer` are consumed by `app_state`; clone first
    // so the background loops can observe them without taking references into
    // `app_state` (which would require a second Arc to be cheap).
    let hb_ready = readiness.clone();
    let reaper_ready_marker = readiness.clone();
    let cp_poll_ensurer = workspace_ensurer.clone();

    tracing::info!(
        "Starting xihe Runtime MCP Server (Gateway mode) on {} (device_id={})",
        bind_addr,
        device_id
    );
    tracing::info!("readiness: true; Workspace Sandbox materialization is lazy");

    let ct = tokio_util::sync::CancellationToken::new();

    // XH Channel (PLAN-245): when XIHE_CHANNEL_URL is set, run the outbound
    // WebSocket control channel. Connection liveness drives the single-sink
    // rule (channel up → HTTP heartbeat idle; down → HTTP fallback).
    let channel_client =
        xihe_runtime::channel::ChannelClient::from_env(device_id.clone()).map(Arc::new);
    if let Some(channel) = channel_client.clone() {
        tracing::info!("channel: enabled url={}", channel.url);
        let channel_ct = ct.child_token();
        let channel_registry = registry.clone();
        tokio::spawn(async move {
            channel.run(channel_registry, channel_ct).await;
        });
    } else {
        tracing::info!("channel: disabled (XIHE_CHANNEL_URL not set); using HTTP heartbeat");
    }

    let reaper_registry = registry.clone();
    let reaper_lifecycle = lifecycle.clone();
    let reaper_sessions = mcp_sessions.clone();
    let reaper_manager = manager.clone();
    let reaper_router = router.clone();
    let reaper_workspace_event_watchers = app_state.workspace_event_watchers.clone();
    let reaper_cp_url =
        std::env::var("XIHE_CP_URL").unwrap_or_else(|_| "http://127.0.0.1:12631".to_string());
    let reaper_api_token =
        std::env::var("XIHE_CP_API_TOKEN").unwrap_or_else(|_| "dev-token-not-secure".to_string());
    let reaper_ct = ct.child_token();
    tokio::spawn(async move {
        idle_reaper_loop(
            ReaperContext {
                registry: reaper_registry,
                lifecycle: reaper_lifecycle,
                sessions: reaper_sessions,
                manager: reaper_manager,
                router: reaper_router,
                job_engine: job_engine.clone(),
                workspace_event_watchers: reaper_workspace_event_watchers,
                cp_url: reaper_cp_url,
                api_token: reaper_api_token,
            },
            reaper_ct,
        )
        .await;
    });

    let cp_poll_registry = registry.clone();
    let cp_poll_lifecycle = lifecycle.clone();
    let cp_poll_sessions = mcp_sessions.clone();
    let poll_ct = ct.child_token();
    tokio::spawn(async move {
        mcp_config_poll_loop(
            cp_poll_sessions,
            cp_poll_registry,
            cp_poll_lifecycle,
            cp_poll_ensurer,
            poll_ct,
        )
        .await;
    });

    let _hb_ready = hb_ready.clone();
    let hb_cp_url =
        std::env::var("XIHE_CP_URL").unwrap_or_else(|_| "http://127.0.0.1:12631".to_string());
    let hb_api_token =
        std::env::var("XIHE_CP_API_TOKEN").unwrap_or_else(|_| "dev-token-not-secure".to_string());
    let hb_device_id = device_id.clone();
    let hb_ct = ct.child_token();
    tokio::spawn(async move {
        heartbeat::heartbeat_loop(
            hb_ready,
            hb_cp_url,
            hb_api_token,
            hb_device_id,
            hb_ct,
            channel_client,
        )
        .await;
    });
    let _ = reaper_ready_marker;

    let service_ensurer = workspace_ensurer;
    let service_workspace_event_watchers = app_state.workspace_event_watchers.clone();
    let service = StreamableHttpService::new(
        move || {
            let ws_id = CURRENT_WS_ID
                .try_with(|id| id.clone())
                .unwrap_or_else(|_| "default".to_string());
            // Lazy, per-workspace materialization. Errors are surfaced through the
            // rmcp service handler so the caller observes a structured Problem+JSON.
            // block_in_place: rmcp invokes this closure from async worker threads;
            // a bare block_on panics with "Cannot start a runtime from within a runtime".
            let materialized = tokio::task::block_in_place(|| {
                tokio::runtime::Handle::current().block_on(async {
                    let instance = service_ensurer
                        .ensure_workspace_materialized(&ws_id)
                        .await?;
                    // PLAN-0639 M7 (VM14): same declared-root handoff as the HTTP path.
                    let declared_roots = service_ensurer
                        .declared_roots(&ws_id)
                        .await
                        .unwrap_or_default();
                    if let Err(error) = service_workspace_event_watchers
                        .ensure(&ws_id, &ws_id, &instance.workspace_path, declared_roots)
                        .await
                    {
                        tracing::warn!(
                            "workspace filesystem watcher unavailable workspaceId={} error={}",
                            ws_id,
                            error
                        );
                    }
                    Ok::<_, xihe_runtime::error::RuntimeError>(instance)
                })
            });
            let instance = match materialized {
                Ok(instance) => instance,
                Err(error) => {
                    return Err(std::io::Error::other(format!(
                        "workspace materialization failed: {error}"
                    )));
                }
            };
            let profile = instance.profile;
            // task-1008: share one page per (workspace, Xihe session) across every MCP
            // protocol session — CP opens a fresh one per tool call (decision #34).
            let session_id = CURRENT_SESSION_ID
                .try_with(|id| id.clone())
                .unwrap_or_default();
            let browser = Arc::new(browser_tools::browser_sessions().tools_for(
                browser_tools::BrowserSessionKey::new(&ws_id, &session_id),
                || browser_tools::BrowserTools::new(&instance.workspace_path),
            ));
            let runtime = XiheRuntime::with_browser(
                &ws_id,
                &instance.workspace_path,
                profile,
                router.clone(),
                browser,
            );
            Ok(runtime)
        },
        LocalSessionManager::default().into(),
        StreamableHttpServerConfig::default()
            .with_cancellation_token(ct.child_token())
            .with_allowed_hosts(["localhost", "127.0.0.1", "runtime", "runtime:8001"]),
    );
    let _ = MCP_SERVICE.set(service);
    // Drop the registry handle for clarity; the Streamable service keeps its own
    // references via `service_ensurer` which is cloned below if needed.
    drop(registry);

    let router = build_app_router(&app_state);

    let tcp_listener = match tokio::net::TcpListener::bind(&bind_addr).await {
        Ok(listener) => listener,
        Err(error) => {
            tracing::error!(
                "Failed to bind runtime server to {}: {}. \
                 Override with XIHE_RUNTIME_PORT or free the port.",
                bind_addr,
                error
            );
            return Err(error.into());
        }
    };

    tracing::info!("Runtime MCP Server listening on {}", bind_addr);

    axum::serve(
        tcp_listener,
        router.into_make_service_with_connect_info::<std::net::SocketAddr>(),
    )
    .with_graceful_shutdown(async move {
        if let Err(e) = tokio::signal::ctrl_c().await {
            tracing::warn!("Failed to listen for shutdown signal: {}", e);
        }
        ct.cancel();
    })
    .await?;

    // Cold shutdown: stop all managed sandboxes (keep host storage). PLAN-201 M2.6 / M3.6.
    // This is bounded: each stop has 10s timeout inside WorkspaceManager::stop_container.
    tracing::info!("runtime_shutdown_started: draining and stopping managed sandboxes");
    app_state.mcp_sessions.shutdown_all().await;
    {
        let ids: Vec<String> = {
            let mgr = app_state.manager.lock().await;
            mgr.list_workspaces()
                .iter()
                .map(|s| s.ws_id.clone())
                .collect()
        };
        if ids.is_empty() {
            tracing::info!("runtime_shutdown_draining: no managed sandboxes");
        } else {
            tracing::info!(
                "runtime_shutdown_draining: stopping {} sandbox(es)",
                ids.len()
            );
        }
        for ws_id in ids {
            let res = {
                let mut mgr = app_state.manager.lock().await;
                mgr.delete_workspace(&ws_id).await
            };
            match res {
                Ok(_) => tracing::info!("sandbox_deleted: ws_id={} storage_preserved=true", ws_id),
                Err(e) => {
                    let msg = e.to_string();
                    if msg.contains("SandboxNotFound") || msg.contains("not found") {
                        tracing::info!("sandbox_delete_skipped: ws_id={} not tracked", ws_id);
                    } else {
                        tracing::warn!("sandbox_delete_failed: ws_id={} err={}", ws_id, msg);
                    }
                }
            }
        }
    }
    tracing::info!("runtime_shutdown_finished: managed sandboxes drained, host storage preserved");

    Ok(())
}

#[cfg(test)]
mod cancel_endpoint_tests {
    use super::{ExecutionEnd, cancel_status};
    use axum::extract::{Path, State};
    use axum::http::StatusCode;

    #[test]
    fn cancel_status_maps_every_outcome() {
        assert_eq!(
            cancel_status(Some(ExecutionEnd::Cancelled { confirmed: true })),
            ("cancelled", true)
        );
        assert_eq!(
            cancel_status(Some(ExecutionEnd::Cancelled { confirmed: false })),
            ("unconfirmed", false)
        );
        assert_eq!(
            cancel_status(Some(ExecutionEnd::Completed)),
            ("already_finished", false),
            "a naturally finished execution must not be reported as cancelled"
        );
        assert_eq!(cancel_status(None), ("unconfirmed", false));
    }

    /// PLAN-0317 T2.3：端点级证据（无需 Docker）——未知 item 返回 404；
    /// 已登记执行触发后由执行侧回报确认，端点返回 cancelled/confirmed。
    #[tokio::test]
    async fn cancel_endpoint_returns_404_for_unknown_and_cancelled_for_registered() {
        let state = super::remote_handler_tests::test_state("http://127.0.0.1:1").await;

        let unknown = super::cancel_execution_handler(
            State(state.clone()),
            Path(("ws-1".to_string(), "missing".to_string())),
        )
        .await;
        assert_eq!(unknown.status(), StatusCode::NOT_FOUND);

        let registration = state.router.in_flight().register("ws-1", "item-1");
        let reporter = registration.outcome.clone();
        tokio::spawn(async move {
            registration.token.cancelled().await;
            let _ = reporter.send(Some(ExecutionEnd::Cancelled { confirmed: true }));
        });

        let cancelled = super::cancel_execution_handler(
            State(state.clone()),
            Path(("ws-1".to_string(), "item-1".to_string())),
        )
        .await;
        assert_eq!(cancelled.status(), StatusCode::OK);
        let body = axum::body::to_bytes(cancelled.into_body(), usize::MAX)
            .await
            .expect("read cancel body");
        let json: serde_json::Value = serde_json::from_slice(&body).expect("cancel JSON");
        assert_eq!(json["status"], "cancelled");
        assert_eq!(json["confirmed"], true);

        // Cross-workspace attempts must not find the execution (spec S1.6).
        let cross = super::cancel_execution_handler(
            State(state),
            Path(("ws-2".to_string(), "item-1".to_string())),
        )
        .await;
        assert_eq!(cross.status(), StatusCode::NOT_FOUND);
    }
}

#[cfg(test)]
mod job_cancel_tests {
    use super::job_cancel_response;

    /// PLAN-0366 T1.3：容器状态折叠——cancelled 原样；failed/缺失/未知一律
    /// failed（终止未确认，CP 折叠 502）。
    #[test]
    fn cancel_response_folds_container_status() {
        let cancelled = job_cancel_response("job-1", &serde_json::json!({"status": "cancelled"}));
        assert_eq!(cancelled["jobId"], "job-1");
        assert_eq!(cancelled["status"], "cancelled");

        let failed = job_cancel_response("job-2", &serde_json::json!({"status": "failed"}));
        assert_eq!(failed["jobId"], "job-2");
        assert_eq!(failed["status"], "failed");

        for value in [
            serde_json::json!({}),
            serde_json::json!({"status": "weird"}),
        ] {
            assert_eq!(
                job_cancel_response("job-3", &value)["status"],
                "failed",
                "missing or unknown container status must never be reported as cancelled"
            );
        }
    }
}

#[cfg(test)]
mod remote_handler_tests {
    include!("http/internal/remote_handler_tests_a.rs");
    include!("http/internal/remote_handler_tests_b.rs");
}

#[cfg(test)]
mod job_engine_route_tests {
    include!("http/process/job_engine_route_tests_a.rs");
    include!("http/process/job_engine_route_tests_b.rs");
}

#[cfg(test)]
mod remote_mcp_error_map_tests {
    //! PLAN-0654 T1.4: the outward mapping keeps HTTP 502 for every upstream/transport
    //! class (user ruling) while `code`/`category`/`upstreamStatus` carry the diagnosis.

    use super::remote_mcp_error_response;
    use axum::http::StatusCode;
    use xihe_runtime::remote_mcp::RemoteMcpError;

    fn map(error: RemoteMcpError) -> (u16, String, String, Option<u16>) {
        let (status, _headers, body) = remote_mcp_error_response(error);
        let value = body.0;
        (
            status.as_u16(),
            value
                .get("code")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .to_string(),
            value
                .get("category")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .to_string(),
            value
                .get("upstreamStatus")
                .and_then(|v| v.as_u64())
                .map(|n| n as u16),
        )
    }

    #[test]
    fn http_status_406_maps_to_protocol_not_acceptable() {
        let (status, code, category, upstream) =
            map(RemoteMcpError::HttpStatus(StatusCode::NOT_ACCEPTABLE));
        assert_eq!(status, 502);
        assert_eq!(code, "REMOTE_MCP_PROTOCOL_NOT_ACCEPTABLE");
        assert_eq!(category, "protocol");
        assert_eq!(upstream, Some(406));
    }

    #[test]
    fn http_status_404_maps_to_upstream_not_found() {
        let (status, code, category, upstream) =
            map(RemoteMcpError::HttpStatus(StatusCode::NOT_FOUND));
        assert_eq!(status, 502);
        assert_eq!(code, "REMOTE_MCP_UPSTREAM_NOT_FOUND");
        assert_eq!(category, "upstream_status");
        assert_eq!(upstream, Some(404));
    }

    #[test]
    fn http_status_500_maps_to_upstream_status_error() {
        let (status, code, category, upstream) = map(RemoteMcpError::HttpStatus(
            StatusCode::INTERNAL_SERVER_ERROR,
        ));
        assert_eq!(status, 502);
        assert_eq!(code, "REMOTE_MCP_UPSTREAM_STATUS_ERROR");
        assert_eq!(category, "upstream_status");
        assert_eq!(upstream, Some(500));
    }

    #[test]
    fn transport_variants_keep_502_with_distinct_codes() {
        for (error, expected) in [
            (RemoteMcpError::DnsFailed, "REMOTE_MCP_DNS_FAILED"),
            (RemoteMcpError::ConnectRefused, "REMOTE_MCP_CONNECT_REFUSED"),
            (RemoteMcpError::TlsFailed, "REMOTE_MCP_TLS_FAILED"),
            (
                RemoteMcpError::TransportFailed,
                "REMOTE_MCP_TRANSPORT_FAILED",
            ),
        ] {
            let (status, code, _category, upstream) = map(error);
            assert_eq!(status, 502, "{expected} must stay 502");
            assert_eq!(code, expected);
            assert_eq!(upstream, None);
        }
    }

    #[test]
    fn regression_variants_keep_their_existing_codes() {
        let (status, code, _, _) = map(RemoteMcpError::AuthorizationRequired);
        assert_eq!((status, code.as_str()), (401, "AUTHORIZATION_REQUIRED"));
        let (status, code, _, _) = map(RemoteMcpError::Timeout);
        assert_eq!((status, code.as_str()), (408, "TIMEOUT"));
        let (status, code, _, _) = map(RemoteMcpError::EndpointNotAllowed("x".into()));
        assert_eq!((status, code.as_str()), (422, "ENDPOINT_NOT_ALLOWED"));
        let (status, code, _, _) = map(RemoteMcpError::JsonRpc("boom".into()));
        assert_eq!((status, code.as_str()), (502, "REMOTE_MCP_ERROR"));
    }

    /// A connection to a closed loopback port yields a real `reqwest::Error`, letting us
    /// exercise the `InvalidJson`/`Request` arms and the transport classifier end to end.
    async fn sample_reqwest_error() -> reqwest::Error {
        reqwest::Client::new()
            .get("http://127.0.0.1:1/")
            .send()
            .await
            .expect_err("connecting to a closed port must fail")
    }

    #[tokio::test]
    async fn invalid_json_and_request_have_distinct_codes() {
        let error = sample_reqwest_error().await;
        let (status, code, category, upstream) = map(RemoteMcpError::InvalidJson(error));
        assert_eq!(status, 502);
        assert_eq!(code, "REMOTE_MCP_INVALID_RESPONSE");
        assert_eq!(category, "invalid_response");
        assert_eq!(upstream, None);

        let error = sample_reqwest_error().await;
        let (status, code, category, upstream) = map(RemoteMcpError::Request(error));
        assert_eq!(status, 502);
        assert_eq!(code, "REMOTE_MCP_TRANSPORT_FAILED");
        assert_eq!(category, "transport");
        assert_eq!(upstream, None);
    }
}
