// task-1331: moved verbatim out of process_guard.rs (pure split, no behaviour change).

use super::*;

pub(super) fn mxc_path(path: &Path) -> String {
    let value = path.to_string_lossy();
    if let Some(unc) = value.strip_prefix(r"\\?\UNC\") {
        format!(r"\\{unc}")
    } else {
        value.strip_prefix(r"\\?\").unwrap_or(&value).to_string()
    }
}

pub fn quote_windows_argument(value: &str) -> String {
    if value.is_empty() || value.chars().any(char::is_whitespace) {
        format!("\"{}\"", value.replace('"', "\\\""))
    } else {
        value.to_string()
    }
}

#[cfg(windows)]
#[derive(Debug)]
pub(super) enum MxcProbeCommandFailure {
    Spawn(String),
    TimedOut,
}

/// One `wxc-exec --probe` invocation under the resolved budget. `kill_on_drop`
/// matters because dropping the timeout future must not leave a probe running
/// after we already answered CP "unavailable".
#[cfg(windows)]
pub(super) async fn run_mxc_probe_command(
    executable: &str,
    args: &[&str],
    timeout: Duration,
) -> std::result::Result<std::process::Output, MxcProbeCommandFailure> {
    let mut command = tokio::process::Command::new(executable);
    command.args(args).kill_on_drop(true);
    hide_console_window(&mut command);
    match tokio::time::timeout(timeout, command.output()).await {
        Ok(Ok(output)) => Ok(output),
        Ok(Err(error)) => Err(MxcProbeCommandFailure::Spawn(error.to_string())),
        Err(_) => Err(MxcProbeCommandFailure::TimedOut),
    }
}

pub(super) async fn probe_mxc() -> Result<BackendCapabilitySnapshot> {
    #[cfg(not(windows))]
    {
        return Ok(BackendCapabilitySnapshot::unavailable(
            "windows-mxc",
            "builtin",
            "experimental",
            "windows-mxc",
            "UNSUPPORTED_PLATFORM",
            Some(diagnostics(None)),
        ));
    }

    #[cfg(windows)]
    {
        // D-1985: capability is answered by the compiled SDK first. The legacy
        // `wxc-exec.exe --probe` is a debug/compatibility path only and must not
        // decide whether production MXC is available.
        let sdk_available = match crate::mxc_sdk::probe_backend(
            crate::job_engine::MxcContainment::ProcessContainer,
        ) {
            Ok(()) => true,
            Err(error) => {
                tracing::warn!(
                    backend = "windows-mxc",
                    code = error.code,
                    message = %error.message,
                    "mxc SDK capability probe failed"
                );
                false
            }
        };
        if sdk_available {
            return Ok(BackendCapabilitySnapshot::available(
                "windows-mxc",
                "builtin",
                "experimental",
                "windows-mxc",
                Some(diagnostics(None)),
            ));
        }
        // D-1985: the SDK is the production path. The legacy executable is a
        // debug/probe-only fallback and must be opted in explicitly; a machine
        // that merely has an old exe installed does not make MXC available.
        if std::env::var("XIHE_MXC_LEGACY_EXE_PROBE").ok().as_deref() != Some("1") {
            return Ok(BackendCapabilitySnapshot::unavailable(
                "windows-mxc",
                "builtin",
                "experimental",
                "windows-mxc",
                crate::mxc_sdk::SDK_UNAVAILABLE_CODE,
                Some(diagnostics(None)),
            ));
        }
        let executable = match crate::mxc_install::resolve_mxc_executable() {
            Ok(resolved) => resolved.path.to_string_lossy().into_owned(),
            Err(error) => {
                // task-992: "not installed" is a selector-facing state, not a raw
                // spawn failure; checksum mismatches must never fall back to PATH.
                return Ok(BackendCapabilitySnapshot::unavailable(
                    "windows-mxc",
                    "builtin",
                    "experimental",
                    "windows-mxc",
                    error.code(),
                    Some(diagnostics(None)),
                ));
            }
        };
        let probe_timeout =
            resolve_mxc_probe_timeout(std::env::var(MXC_PROBE_TIMEOUT_ENV).ok().as_deref());
        let output = match run_mxc_probe_command(&executable, &["--probe"], probe_timeout).await {
            Ok(output) => output,
            Err(MxcProbeCommandFailure::Spawn(error)) => {
                return Ok(BackendCapabilitySnapshot::unavailable(
                    "windows-mxc",
                    "builtin",
                    "experimental",
                    "windows-mxc",
                    format!("SANDBOX_PROBE_FAILED: {error}"),
                    Some(diagnostics(None)),
                ));
            }
            Err(MxcProbeCommandFailure::TimedOut) => {
                tracing::warn!(
                    backend = "windows-mxc",
                    timeout_ms = probe_timeout.as_millis() as u64,
                    "mxc probe timed out"
                );
                return Ok(BackendCapabilitySnapshot::unavailable(
                    "windows-mxc",
                    "builtin",
                    "experimental",
                    "windows-mxc",
                    "SANDBOX_PROBE_FAILED: probe timed out",
                    Some(diagnostics(None)),
                ));
            }
        };

        if !output.status.success() {
            return Ok(BackendCapabilitySnapshot::unavailable(
                "windows-mxc",
                "builtin",
                "experimental",
                "windows-mxc",
                "SANDBOX_PROBE_FAILED",
                Some(diagnostics(None)),
            ));
        }
        let payload: serde_json::Value = match serde_json::from_slice(&output.stdout) {
            Ok(payload) => payload,
            Err(error) => {
                return Ok(BackendCapabilitySnapshot::unavailable(
                    "windows-mxc",
                    "builtin",
                    "experimental",
                    "windows-mxc",
                    format!("SANDBOX_PROBE_FAILED: invalid probe JSON: {error}"),
                    Some(diagnostics(None)),
                ));
            }
        };
        let engine_version = payload
            .get("version")
            .and_then(serde_json::Value::as_str)
            .map(str::to_string);
        // task-545: record which isolation tier MXC would actually enforce. This
        // is a log field on purpose — DEV-031/AGENTS keeps the MXC tier out of
        // API responses, and the value must not be inferred from the policy.
        let readout = MxcProbeReadout::from_probe_payload(&payload);
        tracing::info!(
            backend = "windows-mxc",
            isolation_tier = readout.tier.as_deref().unwrap_or("unknown"),
            needs_dacl_augmentation = readout.needs_dacl_augmentation,
            probe_warnings = readout.warnings.len(),
            "mxc probe: isolation tier resolved"
        );
        if let Some(reason) = readout.degradation_reason() {
            tracing::warn!(
                backend = "windows-mxc",
                isolation_tier = readout.tier.as_deref().unwrap_or("unknown"),
                needs_dacl_augmentation = readout.needs_dacl_augmentation,
                "mxc probe: isolation below T1 base-container: {reason}"
            );
        }
        Ok(BackendCapabilitySnapshot::available(
            "windows-mxc",
            "builtin",
            "experimental",
            "windows-mxc",
            Some(diagnostics(engine_version)),
        ))
    }
}
