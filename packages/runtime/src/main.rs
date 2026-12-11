use std::sync::Arc;
use std::sync::OnceLock;
use std::sync::atomic::AtomicBool;

#[cfg(test)]
use axum::Json as AxumJson;
use axum::Router;
#[cfg(test)]
use axum::extract::Path;
#[cfg(test)]
use axum::extract::State;
#[cfg(test)]
use axum::http::{HeaderMap, StatusCode};
use axum::middleware;
#[cfg(test)]
use axum::response::IntoResponse;
use axum::routing::{any, delete, get, post};
use rmcp::transport::streamable_http_server::session::local::LocalSessionManager;
use rmcp::transport::streamable_http_server::{StreamableHttpServerConfig, StreamableHttpService};
use std::path::PathBuf;
#[cfg(test)]
use std::sync::atomic::Ordering;
use tracing_subscriber::prelude::*;

mod browser_tools;
mod http;
mod import_job;
mod workspace_events;
mod ws_file_handler;
use crate::import_job::ImportManager;
pub(crate) use http::cancel::*;
pub(crate) use http::checkpoint::*;
pub(crate) use http::checkpoint_env::*;
pub(crate) use http::diagnostics::*;
pub(crate) use http::errors::*;
pub(crate) use http::health::*;
pub(crate) use http::internal::*;
pub(crate) use http::log_filter::*;
pub(crate) use http::mcp_tools::*;
pub(crate) use http::middleware_request_id::*;
pub(crate) use http::process::*;
use http::reaper::{ReaperContext, idle_reaper_loop};
pub(crate) use http::workspace::*;
use tokio::sync::Mutex;
use workspace_events::WorkspaceEventWatchers;
use xihe_runtime::backend::{DockerBackend, SandboxBackend};
use xihe_runtime::checkpoint::CheckpointStorageMode;
use xihe_runtime::checkpoint_api::CheckpointService;
use xihe_runtime::device;
use xihe_runtime::dotenv_loader;
#[cfg(test)]
use xihe_runtime::error::RuntimeError;
#[cfg(test)]
use xihe_runtime::executor::ExecutionEnd;
use xihe_runtime::executor::WorkspaceExecutionRouter;
use xihe_runtime::gateway::WorkspaceRegistry;
use xihe_runtime::heartbeat;
use xihe_runtime::hydrate::WorkspaceEnsurer;

#[cfg(test)]
use xihe_runtime::backend::SandboxHandle;
use xihe_runtime::mcp_session::McpSessionManager;
use xihe_runtime::observability as obs;
#[cfg(test)]
use xihe_runtime::remote_mcp::RemoteMcpError;
use xihe_runtime::remote_mcp::RequestStateStore;
#[cfg(test)]
use xihe_runtime::sandbox::SecurityProfile;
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
    /// D-1985: independent PTY tool face (`terminal_*`).
    pub terminals: Arc<xihe_runtime::terminal::TerminalManager>,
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
    /// task-2281: local verdicts for revoked run Leases (persisted across restarts).
    pub lease_revocations: Arc<xihe_runtime::run_lease::RevocationStore>,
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
        let declared_roots = self
            .workspace_ensurer
            .declared_roots(workspace_id)
            .await
            .unwrap_or_default();
        let declared_paths = declared_roots.paths();
        for (root_id, host_path) in &declared_paths {
            if root_id.ends_with(":git") {
                continue;
            }
            if let Err(error) = self
                .workspace_event_watchers
                .ensure(workspace_id, root_id, host_path, declared_paths.clone())
                .await
            {
                tracing::warn!(
                    "workspace filesystem watcher unavailable workspaceId={} rootId={} error={}",
                    workspace_id,
                    root_id,
                    error
                );
            }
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
    /// operation. An unmaterialized workspace has no checkpoint root set.
    ///
    /// task-2089: refreshes the workspace's declared roots into the same engine.
    /// A spec fetch failure clears the set instead of preserving an implicit
    /// first-root route; later checkpoint requests fail closed until it refreshes.
    pub async fn refresh_checkpoint_work_tree(&self, workspace_id: &str) {
        match self.registry.get(workspace_id).await {
            Some(instance) => {
                self.checkpoints
                    .set_work_tree(workspace_id, PathBuf::from(&instance.workspace_path));
                match self.workspace_ensurer.declared_roots(workspace_id).await {
                    Ok(roots) => self
                        .checkpoints
                        .set_declared_roots(workspace_id, roots.paths()),
                    Err(error) => {
                        tracing::warn!(
                            workspace_id,
                            error = %error,
                            "declared roots unavailable; checkpoint root routing cleared"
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

// PLAN-0534 的 commit 读面已迁到 `xihe_runtime::build_info`（task-238/BL-324）：
// 先读**构建期埋入**的值，`XIHE_BUILD_COMMIT` 降级为「埋点缺失时的部署期覆盖位」，
// 两者都没有 ⇒ `unknown`（不再回落到 `None`/null，因为「读不到」必须与「值是空」可区分）。
// 旧函数体（只读 env、非法值默默变 None）已删——有钱难买早知道：quiet fallback 就是
// 「字段恒为 null 但没人知道为什么」的那个形态。

/// Internal HTTP surface (frozen routes). Kept as one function so the route
/// table is exercised by handler tests without starting a listener.
pub(crate) fn build_app_router(app_state: &Arc<AppState>) -> Router {
    let cors = http::cors::cors_layer_from_env();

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
            "/internal/v1/runtime/leases/revoke",
            post(http::lease::revoke_lease_handler),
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
        .layer(middleware::from_fn_with_state(
            Arc::clone(app_state),
            internal_auth_middleware,
        ))
        .layer(middleware::from_fn(obs::http_metrics_middleware))
        .layer(cors)
        // Outermost: every auth/error/CORS response carries the same id.
        .layer(middleware::from_fn(request_id_middleware))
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
    xihe_runtime::runtime_auth::validate_startup()?;
    xihe_runtime::run_lease::validate_startup()?;
    // PLAN-0307 T3.4: reject dangerous factory defaults in prod (WARN in dev/test).
    xihe_runtime::security_defaults::enforce()?;

    tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()?
        .block_on(async {
            ws_file_handler::start_workspace_event_spool().await;
            http::run::run().await
        })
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

        let registration = state
            .router
            .in_flight()
            .register_with_invocation("ws-1", "item-1", None);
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
mod lease_middleware_tests {
    use super::*;
    use axum::body::Body;
    use axum::http::Request;
    use std::ffi::OsString;
    use tower::ServiceExt;

    const TOKEN: &str = "xhlease.v1.eyJ2IjoxLCJqdGkiOiIxMTExMTExMS0xMTExLTQxMTEtODExMS0xMTExMTExMTExMTEiLCJydW5JZCI6IjIyMjIyMjIyLTIyMjItNDIyMi04MjIyLTIyMjIyMjIyMjIyMiIsInNlc3Npb25JZCI6IjMzMzMzMzMzLTMzMzMtNDMzMy04MzMzLTMzMzMzMzMzMzMzMyIsIndvcmtzcGFjZUlkIjoiNDQ0NDQ0NDQtNDQ0NC00NDQ0LTg0NDQtNDQ0NDQ0NDQ0NDQ0IiwiYXVkIjoieGloZS1ydW4tYm91bmQiLCJvcHMiOjIwNDcsImlhdCI6IjIwMjUtMDEtMDFUMDA6MDA6MDBaIiwiZXhwIjoiMjAzMC0xMi0xMVQwMDowMDowMFoifQ.glM-0U4ovd1eN-q7SlNJphg_TR94mO7_7OKMBlA8Ovg";
    const RUN: &str = "22222222-2222-4222-8222-222222222222";
    const WS: &str = "44444444-4444-4444-8444-444444444444";

    static ENV_LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());

    struct InboundTokenPin {
        previous: Option<OsString>,
    }

    #[allow(unsafe_code)]
    impl InboundTokenPin {
        fn set(value: &str) -> Self {
            let previous = std::env::var_os(xihe_runtime::runtime_auth::INBOUND_ENV);
            unsafe {
                std::env::set_var(xihe_runtime::runtime_auth::INBOUND_ENV, value);
            }
            Self { previous }
        }
    }

    #[allow(unsafe_code)]
    impl Drop for InboundTokenPin {
        fn drop(&mut self) {
            unsafe {
                match self.previous.take() {
                    Some(previous) => {
                        std::env::set_var(xihe_runtime::runtime_auth::INBOUND_ENV, previous)
                    }
                    None => std::env::remove_var(xihe_runtime::runtime_auth::INBOUND_ENV),
                }
            }
        }
    }

    fn request(path: &str, lease: Option<&str>, run: Option<&str>) -> Request<Body> {
        let mut builder = Request::builder().method("GET").uri(path).header(
            xihe_runtime::runtime_auth::INBOUND_HEADER,
            xihe_runtime::runtime_auth::TEST_INBOUND_TOKEN,
        );
        if let Some(lease) = lease {
            builder = builder.header(xihe_runtime::run_lease::LEASE_HEADER, lease);
        }
        if let Some(run) = run {
            builder = builder.header("x-chat-run-id", run);
        }
        builder.body(Body::empty()).expect("request")
    }

    async fn status(state: &std::sync::Arc<AppState>, request: Request<Body>) -> u16 {
        build_app_router(state)
            .oneshot(request)
            .await
            .expect("router response")
            .status()
            .as_u16()
    }

    #[tokio::test]
    async fn run_bound_request_requires_a_lease_and_matching_scope() {
        let state = super::remote_handler_tests::test_state("http://127.0.0.1:1").await;
        let path = format!("/internal/v1/runtime/workspaces/{WS}/status");

        assert_eq!(401, status(&state, request(&path, None, Some(RUN))).await);
        assert_eq!(
            404,
            status(&state, request(&path, Some(TOKEN), Some(RUN))).await,
            "valid lease passes the middleware; unknown workspace is the handler's 404"
        );
        assert_eq!(
            403,
            status(&state, request(&path, Some(TOKEN), Some("other-run"))).await
        );
        let other_ws = "/internal/v1/runtime/workspaces/other-ws/status";
        assert_eq!(
            403,
            status(&state, request(other_ws, Some(TOKEN), Some(RUN))).await
        );
    }

    #[tokio::test]
    async fn revoked_lease_is_refused_locally() {
        let state = super::remote_handler_tests::test_state("http://127.0.0.1:1").await;
        state
            .lease_revocations
            .revoke(
                "11111111-1111-4111-8111-111111111111",
                chrono::Utc::now() + chrono::Duration::hours(1),
            )
            .expect("revoke");
        let path = format!("/internal/v1/runtime/workspaces/{WS}/status");
        assert_eq!(
            401,
            status(&state, request(&path, Some(TOKEN), Some(RUN))).await
        );
    }

    #[tokio::test]
    async fn auth_rejection_reuses_the_request_id_header_and_body() {
        let _env = ENV_LOCK.lock().expect("env lock");
        let _pin = InboundTokenPin::set(xihe_runtime::runtime_auth::TEST_INBOUND_TOKEN);
        let state = super::remote_handler_tests::test_state("http://127.0.0.1:1").await;
        let response = build_app_router(&state)
            .oneshot(
                Request::builder()
                    .method("GET")
                    .uri("/internal/v1/runtime/workspaces/ws-auth/status")
                    .header("x-request-id", "req-auth-401")
                    .body(Body::empty())
                    .expect("request"),
            )
            .await
            .expect("router response");
        assert_eq!(response.status().as_u16(), 401);
        assert_eq!(
            response
                .headers()
                .get("x-request-id")
                .and_then(|value| value.to_str().ok()),
            Some("req-auth-401")
        );
        let body = axum::body::to_bytes(response.into_body(), usize::MAX)
            .await
            .expect("body");
        let body: serde_json::Value = serde_json::from_slice(&body).expect("json");
        assert_eq!(body["requestId"], "req-auth-401");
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
