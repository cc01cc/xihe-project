pub(crate) use std::sync::Arc;
pub(crate) use std::sync::OnceLock;
pub(crate) use std::sync::atomic::AtomicBool;

#[cfg(test)]
pub(crate) use axum::Json as AxumJson;
pub(crate) use axum::Router;
#[cfg(test)]
pub(crate) use axum::extract::Path;
#[cfg(test)]
pub(crate) use axum::extract::State;
#[cfg(test)]
pub(crate) use axum::http::{HeaderMap, StatusCode};
pub(crate) use axum::middleware;
#[cfg(test)]
pub(crate) use axum::response::IntoResponse;
pub(crate) use axum::routing::{any, delete, get, post};
pub(crate) use rmcp::transport::streamable_http_server::session::local::LocalSessionManager;
pub(crate) use rmcp::transport::streamable_http_server::{
    StreamableHttpServerConfig, StreamableHttpService,
};
pub(crate) use std::path::PathBuf;
#[cfg(test)]
pub(crate) use std::sync::atomic::Ordering;
pub(crate) use tracing_subscriber::prelude::*;
mod app_router;
tokio::task_local! {
    static CURRENT_WS_ID: String;
    /// The Xihe session id (`X-Session-Id`), threaded to the MCP service
    /// factory so the browser page can be keyed by session instead of by MCP protocol
    /// session (CP→Runtime stays stateless).
    static CURRENT_SESSION_ID: String;
}
mod app_state;
pub(crate) use app_router::*;
pub use app_state::*;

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

fn main() -> anyhow::Result<()> {
    let args: Vec<String> = std::env::args().skip(1).collect();
    // 判据命令 —— 直接读**产物里**埋的构建身份，不连栈、不依赖 env、不启动 tokio。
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
    // Config loading (env chain + CLI --set) runs before the
    // Tokio runtime starts so process-env writes stay on the main thread.
    let cli_overrides = dotenv_loader::parse_cli_overrides(&args).map_err(anyhow::Error::msg)?;
    dotenv_loader::load(&cli_overrides);
    xihe_runtime::runtime_auth::validate_startup()?;
    xihe_runtime::run_lease::validate_startup()?;
    // Reject dangerous factory defaults in prod (WARN in dev/test).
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

    /// 端点级证据（无需 Docker）——未知 item 返回 404；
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

        // Cross-workspace attempts must not find the execution.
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

    /// 容器状态折叠——cancelled 原样；failed/缺失/未知一律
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
mod lease_middleware_tests;

#[cfg(test)]
mod remote_mcp_error_map_tests;

#[cfg(test)]
mod remote_handler_tests {
    include!("http/internal/remote_handler_tests_a.rs");
    include!("http/internal/remote_handler_tests_a2.rs");
    include!("http/internal/remote_handler_tests_a3.rs");
    include!("http/internal/remote_handler_tests_b.rs");
}

#[cfg(test)]
mod job_engine_route_tests {
    include!("http/process/job_engine_route_tests_a.rs");
    include!("http/process/job_engine_route_tests_a2.rs");
    include!("http/process/job_engine_route_tests_b.rs");
    include!("http/process/job_engine_route_tests_b2.rs");
    include!("http/process/job_engine_route_tests_b3.rs");
}
