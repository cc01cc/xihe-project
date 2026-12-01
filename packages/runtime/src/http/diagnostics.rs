//! 运行期诊断与直连探测（自 `main.rs` 原样搬移，task-1262 刀 8）。
//!
//! 含 `runtime_diagnostics_handler`（ops 投影，不含密钥与工作区内容）与
//! `direct_attach_probe_handler`（仅报告后端可用性，不物化、不回传宿主路径）。函数体零改动。

use std::sync::Arc;

use axum::Json as AxumJson;
use axum::extract::State;
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};

use xihe_runtime::process_guard::{self, DirectAttachProbeRequest};

use crate::AppState;
use crate::http::errors::runtime_problem;

/// `GET /internal/v1/runtime/diagnostics` — ops projection; carries no secrets
/// and never workspace contents.
pub(crate) async fn runtime_diagnostics_handler(State(app): State<Arc<AppState>>) -> Response {
    let checkpoint = app.checkpoints.diagnostics().await;
    let mxc = xihe_runtime::mxc_sdk::capability();
    AxumJson(serde_json::json!({
        "deviceId": app.device_id,
        "bootId": app.boot_id,
        "status": "ok",
        "checkpoint": checkpoint,
        "mxc": {
            "sdk": mxc.sdk,
            "sdkVersion": xihe_runtime::mxc_sdk::MXC_SDK_VERSION,
            "isolationSession": mxc.isolation_session,
            "processContainerPty": mxc.process_container_pty,
        },
        "terminal": xihe_runtime::terminal::capability("windows-mxc"),
    }))
    .into_response()
}

/// Probe a direct-attach backend before CP persists a Workspace binding.
///
/// This endpoint reports backend availability only. It does not materialize a
/// Workspace and never returns a host path to a caller other than CP.
pub(crate) async fn direct_attach_probe_handler(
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
