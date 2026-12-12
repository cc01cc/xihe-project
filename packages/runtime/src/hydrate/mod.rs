use std::path::PathBuf;
use std::sync::Arc;
use std::time::Duration;

use percent_encoding::{AsciiSet, CONTROLS, utf8_percent_encode};
use reqwest::Client;
use tokio::sync::Mutex;
use tracing::{error, info, warn};

use crate::error::{Result, RuntimeError};
use crate::gateway::{InstanceState, MaterializationState, WorkspaceRegistry, XiheRuntimeInstance};
use crate::lifecycle::{Lifecycle, WorkspaceOperationGuard};
use crate::storage;
use crate::workspace::{WorkspaceManager, WorkspaceState};

#[cfg(test)]
use crate::sandbox::SecurityProfile;

mod spec;

pub use spec::{
    DeclaredRoot, IsolationMode, ResolvedRoots, RootAccess, SpecRoot, WorkspaceExecutionSpec,
};
use spec::{declared_root_list, direct_attach_default_root};

const EXECUTION_SPEC_PATH: &str = "/internal/v1/runtime/workspaces/{workspaceId}/execution-spec";
const DEFAULT_IMAGE: &str = "xihe/workspace:latest";

// Encode every byte except the characters accepted by the CP workspace route.
const PATH_SEGMENT_ENCODE_SET: &AsciiSet = &CONTROLS
    .add(b' ')
    .add(b'"')
    .add(b'#')
    .add(b'%')
    .add(b'/')
    .add(b'?')
    .add(b'\\');

pub fn is_safe_workspace_id(workspace_id: &str) -> bool {
    !workspace_id.is_empty()
        && workspace_id
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || byte == b'-' || byte == b'_')
}

#[derive(Clone)]
pub struct ExecutionSpecClient {
    client: Client,
    cp_url: String,
    api_token: String,
}

impl ExecutionSpecClient {
    pub fn new(cp_url: &str, api_token: &str) -> Self {
        Self {
            client: Client::builder()
                .timeout(Duration::from_secs(3))
                .build()
                .expect("failed to build execution spec HTTP client"),
            cp_url: cp_url.trim_end_matches('/').to_string(),
            api_token: api_token.to_string(),
        }
    }

    pub fn from_env() -> Self {
        let cp_url =
            std::env::var("XIHE_CP_URL").unwrap_or_else(|_| "http://127.0.0.1:12631".to_string());
        let api_token = crate::runtime_auth::service_token().unwrap_or_default();
        Self::new(&cp_url, &api_token)
    }

    pub async fn fetch_for_workspace(&self, workspace_id: &str) -> Result<WorkspaceExecutionSpec> {
        if !is_safe_workspace_id(workspace_id) {
            return Err(RuntimeError::InvalidExecutionSpec {
                workspace_id: workspace_id.to_string(),
                detail: "workspaceId contains characters not accepted by the runtime route"
                    .to_string(),
            });
        }
        let encoded_workspace_id = utf8_percent_encode(workspace_id, PATH_SEGMENT_ENCODE_SET);
        let url = format!(
            "{}{}",
            self.cp_url,
            EXECUTION_SPEC_PATH.replace("{workspaceId}", &encoded_workspace_id.to_string())
        );
        let response = self
            .client
            .get(&url)
            .bearer_auth(&self.api_token)
            .send()
            .await
            .map_err(|error| RuntimeError::ExecutionSpecUnavailable {
                workspace_id: workspace_id.to_string(),
                detail: format!("request failed: {error}"),
            })?;

        if response.status() == reqwest::StatusCode::NOT_FOUND {
            return Err(RuntimeError::ExecutionSpecNotFound(
                workspace_id.to_string(),
            ));
        }
        if !response.status().is_success() {
            return Err(RuntimeError::ExecutionSpecUnavailable {
                workspace_id: workspace_id.to_string(),
                detail: format!("CP returned {}", response.status()),
            });
        }

        let spec = response
            .json::<WorkspaceExecutionSpec>()
            .await
            .map_err(|error| RuntimeError::InvalidExecutionSpec {
                workspace_id: workspace_id.to_string(),
                detail: format!("response JSON is invalid: {error}"),
            })?;
        spec.validate_for_workspace(workspace_id)?;
        Ok(spec)
    }
}

fn read_host_root() -> Option<PathBuf> {
    match std::env::var("XIHE_WORKSPACE_HOST_ROOT") {
        Ok(raw) if !raw.trim().is_empty() => match storage::absolutize_host_root(&raw) {
            Ok(root) => Some(root),
            Err(detail) => {
                warn!(%detail, "XIHE_WORKSPACE_HOST_ROOT is invalid; workspace materialization will fail closed");
                None
            }
        },
        _ => None,
    }
}

pub struct WorkspaceEnsurer {
    /// Read-side cache access; every write goes through `lifecycle`.
    registry: Arc<WorkspaceRegistry>,
    /// Single authoritative write path for lifecycle state.
    lifecycle: Arc<Lifecycle>,
    manager: Arc<Mutex<WorkspaceManager>>,
    client: ExecutionSpecClient,
    host_root: Option<PathBuf>,
    default_image: String,
    materialize_timeout: Duration,
    materialize_timeout_source: &'static str,
}

#[cfg(test)]
mod tests {
    use crate::gateway::MaterializationState;
    use crate::lifecycle::{Lifecycle, WorkspaceOperationLock};
    use axum::Router;
    use axum::extract::{Path, State};
    use axum::response::IntoResponse;
    use axum::routing::get;
    use mockito::Server;
    use tokio::sync::{Notify, oneshot};

    use super::*;

    include!("tests_ensurer.rs");
    include!("tests_ensurer_b.rs");
}
mod impl_a;
mod impl_b;
