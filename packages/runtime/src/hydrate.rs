use std::path::PathBuf;
use std::sync::Arc;
use std::time::Duration;

use percent_encoding::{AsciiSet, CONTROLS, utf8_percent_encode};
use reqwest::Client;
use serde::Deserialize;
use tokio::sync::Mutex;
use tracing::{error, info, warn};

use crate::error::{Result, RuntimeError};
use crate::gateway::{InstanceState, MaterializationState, WorkspaceRegistry, XiheRuntimeInstance};
use crate::lifecycle::{Lifecycle, WorkspaceOperationGuard};
use crate::sandbox::SecurityProfile;
use crate::storage;
use crate::workspace::{WorkspaceManager, WorkspaceState};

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

#[derive(Debug, Clone, Deserialize)]
pub struct WorkspaceExecutionSpec {
    #[serde(rename = "workspaceId")]
    pub workspace_id: String,
    pub generation: u64,
    #[serde(rename = "sandboxSpecHash")]
    pub sandbox_spec_hash: String,
    #[serde(rename = "sandboxSpec")]
    pub sandbox_spec: serde_json::Value,
    #[serde(rename = "storageBackend")]
    pub storage_backend: String,
    #[serde(rename = "storageRef")]
    pub storage_ref: String,
    #[serde(rename = "storageMode", default = "default_storage_mode")]
    pub storage_mode: String,
    #[serde(rename = "hostPath", default)]
    pub host_path: Option<String>,
    /// PLAN-0639 M1: ordered root list [{rootId, hostPath}].  Absent on legacy specs.
    #[serde(rename = "roots", default)]
    pub roots: Option<Vec<SpecRoot>>,
    #[serde(rename = "executionMode", default = "default_execution_mode")]
    pub execution_mode: String,
    /// CP-owned run permission snapshot result. Absent on legacy specs,
    /// which preserve the pre-D-1982 `workspace` behaviour.
    #[serde(rename = "isolation", default)]
    pub isolation: Option<IsolationMode>,
}

/// Root access axis. `Read` is the default so a legacy spec that never declared
/// an access value cannot silently become writable.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum RootAccess {
    Read,
    Write,
}

impl RootAccess {
    pub fn is_write(self) -> bool {
        matches!(self, Self::Write)
    }

    pub fn as_str(self) -> &'static str {
        match self {
            Self::Read => "read",
            Self::Write => "write",
        }
    }
}

/// Isolation mode supplied by the run permission snapshot (CP-owned schema).
///
/// Runtime only consumes the result: `scoped` means the CP narrowed the roots
/// for this run, while `workspace` keeps the pre-D-1982 whole-workspace grant.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum IsolationMode {
    Scoped,
    Workspace,
}

impl IsolationMode {
    pub fn is_scoped(self) -> bool {
        matches!(self, Self::Scoped)
    }
}

/// PLAN-0639 M1: one entry of `WorkspaceExecutionSpec.roots`.
#[derive(Debug, Clone, Deserialize)]
pub struct SpecRoot {
    #[serde(rename = "rootId")]
    pub root_id: String,
    #[serde(rename = "hostPath")]
    pub host_path: String,
    #[serde(rename = "access", default = "default_root_access")]
    pub access: RootAccess,
}

fn default_storage_mode() -> String {
    "managed_import".to_string()
}

fn default_execution_mode() -> String {
    "docker".to_string()
}

fn default_root_access() -> RootAccess {
    RootAccess::Read
}

/// The resolved root set handed to filesystem/exec consumers.
///
/// This is the one place where `SpecRoot` defaults and isolation are applied.
/// Consumers that only need path routing use [`Self::paths`]; the MXC adapter
/// receives the full value so its policy never re-derives access or isolation.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DeclaredRoot {
    pub root_id: String,
    pub host_path: String,
    pub access: RootAccess,
}

impl DeclaredRoot {
    pub fn as_pair(&self) -> (String, String) {
        (self.root_id.clone(), self.host_path.clone())
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ResolvedRoots {
    pub isolation: IsolationMode,
    pub roots: Vec<DeclaredRoot>,
}

impl ResolvedRoots {
    /// Path-only projection for checkpoint/watcher consumers that do not
    /// decide access; access is still enforced at the MXC/exec seam.
    pub fn paths(&self) -> Vec<(String, String)> {
        self.roots.iter().map(DeclaredRoot::as_pair).collect()
    }
}

impl Default for ResolvedRoots {
    fn default() -> Self {
        Self {
            isolation: IsolationMode::Workspace,
            roots: Vec::new(),
        }
    }
}

/// Resolve the declared root list from a fetched ExecutionSpec.
///
/// Root routing has no positional or workspace-id fallback. An absent/empty
/// root list, a blank id, a duplicate id/path, or a non-absolute path fails
/// closed before any tool can select a boundary.
fn declared_root_list(spec: &WorkspaceExecutionSpec) -> Result<ResolvedRoots> {
    let roots = spec
        .roots
        .as_deref()
        .filter(|roots| !roots.is_empty())
        .ok_or_else(|| RuntimeError::InvalidExecutionSpec {
            workspace_id: spec.workspace_id.clone(),
            detail: "execution spec declares no roots".to_string(),
        })?;
    let resolved = ResolvedRoots {
        isolation: spec.isolation(),
        roots: roots
            .iter()
            .map(|root| DeclaredRoot {
                root_id: root.root_id.clone(),
                host_path: root.host_path.clone(),
                access: root.access,
            })
            .collect(),
    };
    crate::call_scope::validate_frozen(&resolved).map_err(|error| {
        RuntimeError::InvalidExecutionSpec {
            workspace_id: spec.workspace_id.clone(),
            detail: error.to_string(),
        }
    })?;
    Ok(resolved)
}

fn direct_attach_default_root<'a>(
    spec: &WorkspaceExecutionSpec,
    declared: &'a ResolvedRoots,
) -> Result<&'a DeclaredRoot> {
    let host_path = spec
        .host_path
        .as_deref()
        .map(str::trim)
        .filter(|path| !path.is_empty())
        .ok_or_else(|| RuntimeError::InvalidExecutionSpec {
            workspace_id: spec.workspace_id.clone(),
            detail: "direct_attach execution spec has no default root hostPath".to_string(),
        })?;
    let host_path = crate::call_scope::normalize_path(host_path).map_err(|error| {
        RuntimeError::InvalidExecutionSpec {
            workspace_id: spec.workspace_id.clone(),
            detail: error.to_string(),
        }
    })?;
    declared
        .roots
        .iter()
        .find(|root| {
            crate::call_scope::normalize_path(&root.host_path)
                .is_ok_and(|candidate| candidate == host_path)
        })
        .ok_or_else(|| RuntimeError::InvalidExecutionSpec {
            workspace_id: spec.workspace_id.clone(),
            detail: "direct_attach default hostPath is not a declared root".to_string(),
        })
}

impl WorkspaceExecutionSpec {
    pub fn isolation(&self) -> IsolationMode {
        self.isolation.unwrap_or(IsolationMode::Workspace)
    }

    pub fn validate_for_workspace(&self, workspace_id: &str) -> Result<()> {
        if self.workspace_id != workspace_id {
            return Err(RuntimeError::InvalidExecutionSpec {
                workspace_id: workspace_id.to_string(),
                detail: format!(
                    "response workspaceId {:?} does not match requested workspaceId {:?}",
                    self.workspace_id, workspace_id
                ),
            });
        }
        if self.generation == 0 {
            return Err(RuntimeError::InvalidExecutionSpec {
                workspace_id: workspace_id.to_string(),
                detail: "generation must be greater than zero".to_string(),
            });
        }
        if !is_sha256_hex(&self.sandbox_spec_hash) {
            return Err(RuntimeError::InvalidExecutionSpec {
                workspace_id: workspace_id.to_string(),
                detail: "sandboxSpecHash must be a 64-character hexadecimal hash".to_string(),
            });
        }
        if self.storage_backend != "host_directory" {
            return Err(RuntimeError::InvalidExecutionSpec {
                workspace_id: workspace_id.to_string(),
                detail: format!(
                    "unsupported storageBackend {:?}; only host_directory is allowed",
                    self.storage_backend
                ),
            });
        }
        if self.storage_ref.is_empty() {
            return Err(RuntimeError::InvalidExecutionSpec {
                workspace_id: workspace_id.to_string(),
                detail: "storageRef must not be empty".to_string(),
            });
        }
        match self.storage_mode.as_str() {
            "managed_import" if self.execution_mode == "docker" && self.host_path.is_none() => {}
            "direct_attach"
                if matches!(self.execution_mode.as_str(), "windows-mxc" | "windows-host")
                    && self
                        .host_path
                        .as_ref()
                        .is_some_and(|path| !path.trim().is_empty()) => {}
            _ => {
                return Err(RuntimeError::InvalidExecutionSpec {
                    workspace_id: workspace_id.to_string(),
                    detail: format!(
                        "storageMode {:?}, hostPath presence, and executionMode {:?} are incompatible",
                        self.storage_mode, self.execution_mode
                    ),
                });
            }
        }
        if !self.sandbox_spec.is_object() {
            return Err(RuntimeError::InvalidExecutionSpec {
                workspace_id: workspace_id.to_string(),
                detail: "sandboxSpec must be a JSON object".to_string(),
            });
        }
        self.security_profile(workspace_id)?;
        if let Some(image) = self.sandbox_spec.get("image")
            && (!image.is_string() || image.as_str().is_some_and(str::is_empty))
        {
            return Err(RuntimeError::InvalidExecutionSpec {
                workspace_id: workspace_id.to_string(),
                detail: "sandboxSpec.image must be a non-empty string when present".to_string(),
            });
        }
        Ok(())
    }

    pub fn security_profile(&self, workspace_id: &str) -> Result<SecurityProfile> {
        match self
            .sandbox_spec
            .get("profile")
            .and_then(serde_json::Value::as_str)
        {
            None | Some("strict") => Ok(SecurityProfile::Strict),
            Some("coding") => Ok(SecurityProfile::Coding),
            Some("isolated") => Ok(SecurityProfile::Isolated),
            Some(profile) => Err(RuntimeError::InvalidExecutionSpec {
                workspace_id: workspace_id.to_string(),
                detail: format!("unsupported sandbox profile {profile:?}"),
            }),
        }
    }

    pub fn image<'a>(&'a self, default_image: &'a str) -> &'a str {
        self.sandbox_spec
            .get("image")
            .and_then(serde_json::Value::as_str)
            .filter(|image| !image.is_empty())
            .unwrap_or(default_image)
    }
}

fn is_sha256_hex(value: &str) -> bool {
    value.len() == 64 && value.bytes().all(|byte| byte.is_ascii_hexdigit())
}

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
        let api_token = std::env::var("XIHE_CP_API_TOKEN")
            .unwrap_or_else(|_| "dev-token-not-secure".to_string());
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
    /// Read-side cache access; every write goes through `lifecycle`
    /// (PLAN-0347 T1.2, invariant I2).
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

impl WorkspaceEnsurer {
    pub fn new(
        lifecycle: Arc<Lifecycle>,
        manager: Arc<Mutex<WorkspaceManager>>,
        client: ExecutionSpecClient,
        host_root: Option<PathBuf>,
    ) -> Self {
        let registry = lifecycle.registry().clone();
        // PLAN-0323 M-1: total materialization bound (queue wait excluded).
        let default_timeout = Duration::from_secs(600);
        let (materialize_timeout, materialize_timeout_source) = match std::env::var(
            "XIHE_WORKSPACE_MATERIALIZE_TIMEOUT_SECS",
        ) {
            Ok(raw) => match raw.trim().parse::<u64>() {
                Ok(secs) if secs > 0 => (Duration::from_secs(secs), "env"),
                _ => {
                    warn!(
                        value = %raw,
                        "XIHE_WORKSPACE_MATERIALIZE_TIMEOUT_SECS is invalid; falling back to default"
                    );
                    (default_timeout, "default")
                }
            },
            Err(_) => (default_timeout, "default"),
        };
        Self {
            registry,
            lifecycle,
            manager,
            client,
            host_root: host_root.map(|root| storage::absolutize_path(&root)),
            default_image: std::env::var("XIHE_WORKSPACE_IMAGE")
                .unwrap_or_else(|_| DEFAULT_IMAGE.to_string()),
            materialize_timeout,
            materialize_timeout_source,
        }
    }

    /// Test/embedding hook: override the materialization timeout (source=injected).
    #[cfg(test)]
    pub fn with_materialize_timeout(mut self, timeout: Duration) -> Self {
        self.materialize_timeout = timeout;
        self.materialize_timeout_source = "injected";
        self
    }

    /// PLAN-0344 T1.3：当前缓存实例是否为暂停态（用于 unpause 激活前判定，
    /// 恢复后折算 job 暂停时长）。纯内存查询，不触发任何 Docker 调用。
    pub async fn workspace_is_paused(&self, workspace_id: &str) -> bool {
        self.registry
            .get(workspace_id)
            .await
            .is_some_and(|instance| instance.state == InstanceState::Paused)
    }

    /// The declared roots from the targeted ExecutionSpec. Missing roots fail
    /// closed; there is no hostPath-derived primary-root synthesis.
    pub async fn declared_roots(&self, workspace_id: &str) -> Result<ResolvedRoots> {
        let spec = self.client.fetch_for_workspace(workspace_id).await?;
        let declared = declared_root_list(&spec)?;
        match crate::run_scope::current_root_grants() {
            Some(grants) => crate::run_scope::apply(&grants, declared).map_err(|detail| {
                RuntimeError::InvalidExecutionSpec {
                    workspace_id: workspace_id.to_string(),
                    detail,
                }
            }),
            None => Ok(declared),
        }
    }

    pub fn from_env(lifecycle: Arc<Lifecycle>, manager: Arc<Mutex<WorkspaceManager>>) -> Self {
        let host_root = read_host_root();
        Self::new(
            lifecycle,
            manager,
            ExecutionSpecClient::from_env(),
            host_root,
        )
    }

    /// Test/embedding entry point: explicit spec client (no env reads).
    pub fn from_env_with_client(
        lifecycle: Arc<Lifecycle>,
        manager: Arc<Mutex<WorkspaceManager>>,
        client: ExecutionSpecClient,
    ) -> Self {
        let host_root = read_host_root();
        Self::new(lifecycle, manager, client, host_root)
    }

    async fn failure<T>(&self, workspace_id: &str, error: RuntimeError) -> Result<T> {
        let detail = error.to_string();
        let deleted_after_destroy = matches!(&error, RuntimeError::ExecutionSpecNotFound(_))
            && self
                .registry
                .status(workspace_id)
                .await
                .is_some_and(|status| status.state == MaterializationState::Released);
        if !deleted_after_destroy {
            self.lifecycle
                .fail_materialization(workspace_id, &detail)
                .await;
        }
        error!(workspace_id, error = %detail, "workspace materialization failed");
        Err(error)
    }

    /// PLAN-242 M2: identity-only check for remote MCP calls. Fetches the
    /// targeted ExecutionSpec (fail-closed on unknown id) without creating
    /// any container or host directory.
    pub async fn ensure_workspace_identity(&self, workspace_id: &str) -> Result<()> {
        if !is_safe_workspace_id(workspace_id) {
            return self
                .failure(
                    workspace_id,
                    RuntimeError::InvalidExecutionSpec {
                        workspace_id: workspace_id.to_string(),
                        detail: "workspaceId contains invalid route characters".to_string(),
                    },
                )
                .await;
        }
        let _guard = self.lifecycle.operation_lock().lock(workspace_id).await;
        self.client
            .fetch_for_workspace(workspace_id)
            .await
            .map(|_| ())
    }

    pub async fn ensure_workspace_materialized(
        &self,
        workspace_id: &str,
    ) -> Result<XiheRuntimeInstance> {
        let guard = self.lifecycle.operation_lock().lock(workspace_id).await;
        self.ensure_workspace_materialized_with_guard(&guard).await
    }

    /// Materialize while the caller owns the workspace operation guard. This
    /// lets the HTTP handler hold one guard across its state write and the
    /// materialization/watcher setup without recursively acquiring the lock.
    pub async fn ensure_workspace_materialized_with_guard(
        &self,
        guard: &WorkspaceOperationGuard,
    ) -> Result<XiheRuntimeInstance> {
        let workspace_id = guard.workspace_id();
        if !is_safe_workspace_id(workspace_id) {
            return self
                .failure(
                    workspace_id,
                    RuntimeError::InvalidExecutionSpec {
                        workspace_id: workspace_id.to_string(),
                        detail: "workspaceId contains invalid route characters".to_string(),
                    },
                )
                .await;
        }

        // PLAN-0323 M-1: bound materialization work so a stuck Docker
        // create/start cannot leave the workspace in `materializing` forever.
        // The timer starts after the per-workspace lock is acquired so queued
        // callers are not charged for a peer's in-flight work. Partial
        // containers are left to the next ensure's pre-create cleanup.
        let timeout = self.materialize_timeout;
        match tokio::time::timeout(timeout, self.materialize_locked(workspace_id)).await {
            Ok(result) => result,
            Err(_) => {
                self.failure(
                    workspace_id,
                    RuntimeError::WorkspaceMaterializationFailed {
                        workspace_id: workspace_id.to_string(),
                        detail: format!(
                            "workspace materialization timed out after {timeout:?} (layer=runtime.materialize, source={})",
                            self.materialize_timeout_source
                        ),
                    },
                )
                .await
            }
        }
    }

    async fn materialize_locked(&self, workspace_id: &str) -> Result<XiheRuntimeInstance> {
        // A cache hit must still be checked against CP. Comparing the Registry with
        // itself cannot detect a changed ExecutionSpec.
        let cached_instance = self.registry.get(workspace_id).await;
        let spec = match self.client.fetch_for_workspace(workspace_id).await {
            Ok(spec) => spec,
            Err(error) => return self.failure(workspace_id, error).await,
        };
        let profile = match spec.security_profile(workspace_id) {
            Ok(profile) => profile,
            Err(error) => return self.failure(workspace_id, error).await,
        };
        let workspace_path = if spec.storage_mode == "direct_attach" {
            let declared = match declared_root_list(&spec) {
                Ok(declared) => declared,
                Err(error) => return self.failure(workspace_id, error).await,
            };
            let default_root = match direct_attach_default_root(&spec, &declared) {
                Ok(root) => root,
                Err(error) => return self.failure(workspace_id, error).await,
            };
            let default_root_path = PathBuf::from(&default_root.host_path);
            match tokio::fs::canonicalize(&default_root_path).await {
                Ok(path) if path.is_dir() => path,
                Ok(_) => {
                    return self
                        .failure(
                            workspace_id,
                            RuntimeError::InvalidPath(
                                "direct-attach default root is not a directory".to_string(),
                            ),
                        )
                        .await;
                }
                Err(error) => {
                    return self
                        .failure(
                            workspace_id,
                            RuntimeError::InvalidPath(format!(
                                "direct-attach default root is not accessible: {error}"
                            )),
                        )
                        .await;
                }
            }
        } else {
            let host_root = match self.host_root.as_deref() {
                Some(host_root) => host_root,
                None => {
                    return self
                        .failure(
                            workspace_id,
                            RuntimeError::WorkspaceMaterializationFailed {
                                workspace_id: workspace_id.to_string(),
                                detail: "XIHE_WORKSPACE_HOST_ROOT is not configured".to_string(),
                            },
                        )
                        .await;
                }
            };
            match storage::resolve_host_path(
                &host_root.to_string_lossy(),
                &spec.storage_ref,
                workspace_id,
            )
            .await
            {
                Ok(path) => path,
                Err(error) => return self.failure(workspace_id, error).await,
            }
        };
        let workspace_path_string = workspace_path.to_string_lossy().to_string();
        let image = spec.image(&self.default_image).to_string();

        if let Some(instance) = cached_instance.as_ref()
            && instance.generation == spec.generation
            && instance.spec_hash == spec.sandbox_spec_hash
            && instance.profile == profile
            && instance.workspace_path == workspace_path_string
            && instance.state == InstanceState::Active
            // PLAN-0379 T3.5: CP bumps generation on a mode switch, so this is
            // defense-in-depth — a stale mode must never satisfy a cache hit.
            && instance.execution_mode == spec.execution_mode
        {
            self.registry.update_last_active(workspace_id).await;
            if let Err(error) = self
                .lifecycle
                .mark_ready(workspace_id, spec.generation, &spec.sandbox_spec_hash)
                .await
            {
                warn!(workspace_id, error = %error, "cache-hit revalidation: mark_ready failed");
            }
            info!(
                workspace_id,
                generation = spec.generation,
                spec_hash = %spec.sandbox_spec_hash,
                "workspace materialization cache hit validated against targeted ExecutionSpec"
            );
            return Ok(instance.clone());
        }

        if let Some(instance) = cached_instance.as_ref() {
            if !matches!(instance.state, InstanceState::Active) {
                info!(
                    workspace_id,
                    cached_state = ?instance.state,
                    "workspace cache skipped: container not active (reaper or external stop); reconciling"
                );
            } else if instance.generation != spec.generation {
                info!(
                    workspace_id,
                    cached_generation = instance.generation,
                    live_generation = spec.generation,
                    "workspace stale generation detected (fencing); reconciling"
                );
            } else {
                info!(
                    workspace_id,
                    cached_spec_hash = %instance.spec_hash,
                    live_spec_hash = %spec.sandbox_spec_hash,
                    "workspace spec hash drift detected; reconciling"
                );
            }
        }

        self.lifecycle.begin_materialize(workspace_id).await;

        if spec.storage_mode == "direct_attach" {
            self.lifecycle
                .register_ready_with_mode(
                    workspace_id,
                    &workspace_path_string,
                    profile,
                    spec.generation,
                    &spec.sandbox_spec_hash,
                    &spec.execution_mode,
                )
                .await?;
            return self.registry.get(workspace_id).await.ok_or_else(|| {
                RuntimeError::WorkspaceMaterializationFailed {
                    workspace_id: workspace_id.to_string(),
                    detail: "direct-attach registration did not create a runtime instance"
                        .to_string(),
                }
            });
        }

        // PLAN-0345 T2.1 (M-2, decision #16): a Paused container must be
        // unpaused, never force-recreated — recreation would destroy process
        // state that Docker pause explicitly preserves. Unpause failure is
        // fail-closed: no silent fallback to recreate.
        if cached_instance
            .as_ref()
            .is_some_and(|i| i.state == InstanceState::Paused)
        {
            let unpause_result = {
                let manager = self.manager.lock().await;
                manager.unpause_container(workspace_id).await
            };
            match unpause_result {
                Ok(()) => {
                    info!(
                        workspace_id,
                        "paused workspace unpaused during materialization (M-2 activation path)"
                    );
                    if let Err(error) = self
                        .lifecycle
                        .mark_ready(workspace_id, spec.generation, &spec.sandbox_spec_hash)
                        .await
                    {
                        return self.failure(workspace_id, error).await;
                    }
                    return Ok(cached_instance.expect("paused instance checked above"));
                }
                Err(error) => {
                    return self
                        .failure(
                            workspace_id,
                            RuntimeError::WorkspaceMaterializationFailed {
                                workspace_id: workspace_id.to_string(),
                                detail: format!(
                                    "unpause failed (fail-closed, no recreate fallback): {error}"
                                ),
                            },
                        )
                        .await;
                }
            }
        }

        let force_recreate = cached_instance.is_some();

        let container_state = {
            let mut manager = self.manager.lock().await;
            let result = if force_recreate {
                manager
                    .recreate_workspace(workspace_id, &workspace_path_string, profile, &image)
                    .await
            } else if let Some(existing) = manager.get_state(workspace_id).cloned() {
                if existing.workspace_path == workspace_path_string && existing.profile == profile {
                    Ok(existing)
                } else {
                    manager
                        .recreate_workspace(workspace_id, &workspace_path_string, profile, &image)
                        .await
                }
            } else {
                manager
                    .create_workspace(workspace_id, &workspace_path_string, profile, &image)
                    .await
            };
            match result {
                Ok(state) => Some(state),
                Err(error) => return self.failure(workspace_id, error).await,
            }
        };

        if let Err(error) = self
            .lifecycle
            .register_ready(
                workspace_id,
                &workspace_path_string,
                profile,
                spec.generation,
                &spec.sandbox_spec_hash,
            )
            .await
        {
            return self.failure(workspace_id, error).await;
        }
        let instance = self
            .registry
            .get(workspace_id)
            .await
            .expect("workspace registry entry must exist after materialization");
        info!(
            workspace_id,
            generation = spec.generation,
            spec_hash = %spec.sandbox_spec_hash,
            container = container_state
                .as_ref()
                .map(|state: &WorkspaceState| state.container_name.as_str())
                .unwrap_or("none"),
            "workspace materialization cache miss completed"
        );
        Ok(instance)
    }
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

    include!("hydrate/tests_ensurer.rs");
}
