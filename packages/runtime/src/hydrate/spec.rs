//! Execution-spec types and root resolution split out of `hydrate.rs`.

use serde::Deserialize;

use crate::error::{Result, RuntimeError};
use crate::sandbox::SecurityProfile;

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
pub(crate) fn declared_root_list(spec: &WorkspaceExecutionSpec) -> Result<ResolvedRoots> {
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

pub(crate) fn direct_attach_default_root<'a>(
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
