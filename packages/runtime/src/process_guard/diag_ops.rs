use super::*;

pub(crate) fn platform_diagnostics() -> PlatformDiagnostics {
    PlatformDiagnostics {
        runtime_os: std::env::consts::OS.to_string(),
        runtime_arch: std::env::consts::ARCH.to_string(),
        execution_os: std::env::consts::OS.to_string(),
        execution_arch: std::env::consts::ARCH.to_string(),
    }
}

/// What MXC's `--probe` says about the isolation tier it would select.
///
/// The probe reports `tier` / `needsDaclAugmentation` /
/// `warnings`; reading only `version` would make a silent
/// downgrade T1 BaseContainer -> T3 AppContainer+DACL invisible. Tier names
/// come from MXC's own enforcement-tier table (T1 `base-container`, T2
/// `appcontainer-bfs`, T3 `appcontainer`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MxcProbeReadout {
    pub tier: Option<String>,
    pub needs_dacl_augmentation: bool,
    pub warnings: Vec<String>,
}

impl MxcProbeReadout {
    pub fn from_probe_payload(payload: &serde_json::Value) -> Self {
        Self {
            tier: payload
                .get("tier")
                .and_then(serde_json::Value::as_str)
                .map(str::to_string),
            needs_dacl_augmentation: payload
                .get("needsDaclAugmentation")
                .and_then(serde_json::Value::as_bool)
                .unwrap_or(false),
            warnings: payload
                .get("warnings")
                .and_then(serde_json::Value::as_array)
                .map(|values| {
                    values
                        .iter()
                        .filter_map(serde_json::Value::as_str)
                        .map(str::to_string)
                        .collect()
                })
                .unwrap_or_default(),
        }
    }

    /// True when the probe reports the strongest tier (T1 BaseContainer). Any
    /// other answer means the policy will be enforced by a weaker mechanism.
    pub fn is_strongest_tier(&self) -> bool {
        self.tier.as_deref() == Some("base-container")
    }

    /// Why the tier is not the strongest one, for logging (no policy change).
    pub fn degradation_reason(&self) -> Option<String> {
        if self.is_strongest_tier() {
            return None;
        }
        let tier = self.tier.as_deref().unwrap_or("unknown");
        Some(if self.needs_dacl_augmentation {
            format!("isolation tier {tier} (appcontainer + host DACL mutation)")
        } else {
            format!("isolation tier {tier}")
        })
    }
}

pub(crate) fn diagnostics(engine_version: Option<String>) -> BackendDiagnostics {
    BackendDiagnostics {
        platform: Some(platform_diagnostics()),
        engine_version,
        extra: BTreeMap::new(),
    }
}

pub(crate) fn validate_direct_attach_path(path: &str) -> Result<PathBuf> {
    let raw = path.trim();
    if raw.is_empty() {
        return Err(RuntimeError::InvalidPath(
            "hostPath is required for direct_attach".to_string(),
        ));
    }
    let candidate = PathBuf::from(raw);
    if !candidate.is_absolute() {
        return Err(RuntimeError::InvalidPath(
            "hostPath must be an absolute path".to_string(),
        ));
    }
    let canonical = std::fs::canonicalize(&candidate).map_err(|error| {
        RuntimeError::InvalidPath(format!("hostPath is not accessible: {error}"))
    })?;
    if !canonical.is_dir() {
        return Err(RuntimeError::InvalidPath(
            "hostPath must refer to a directory".to_string(),
        ));
    }
    Ok(canonical)
}

pub async fn probe_direct_attach(
    request: DirectAttachProbeRequest,
) -> Result<BackendCapabilitySnapshot> {
    if request.storage_mode != "direct_attach" {
        return Err(RuntimeError::InvalidPath(
            "direct attach probe requires storageMode=direct_attach".to_string(),
        ));
    }
    let _path = validate_direct_attach_path(&request.host_path)?;
    match request.execution_mode.as_str() {
        "windows-host" => probe_windows_host(),
        "windows-mxc" => probe_mxc().await,
        other => Err(RuntimeError::Unsupported {
            capability: "executionMode".to_string(),
            reason: format!("unsupported direct-attach execution mode {other:?}"),
        }),
    }
}

pub(crate) fn probe_windows_host() -> Result<BackendCapabilitySnapshot> {
    #[cfg(not(windows))]
    {
        return Ok(BackendCapabilitySnapshot::unavailable(
            "windows-host",
            "builtin",
            "stable",
            "windows-host",
            "UNSUPPORTED_PLATFORM",
            Some(diagnostics(None)),
        ));
    }

    #[cfg(windows)]
    {
        Ok(BackendCapabilitySnapshot::available(
            "windows-host",
            "builtin",
            "stable",
            "windows-host",
            Some(diagnostics(None)),
        ))
    }
}
