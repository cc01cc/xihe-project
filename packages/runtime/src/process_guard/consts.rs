use super::*;

pub const CONTRACT_VERSION: &str = "v1";

/// The `--probe` invocation is the first thing a fresh install runs
/// and it is expensive while the image is still cold (Defender first scan,
/// OneDrive hydration, four workspace creates racing). Measured on this host:
/// cold 4-way p95 1.05 s / max 1.12 s over 10 rounds. A 3 s budget leaves
/// under 3x headroom and produces real `probe timed out` responses during
/// first-run installs, so the default is 10 s and operators can
/// tighten it per host with `XIHE_MXC_PROBE_TIMEOUT_MS`.
#[cfg(windows)]
pub(crate) const DEFAULT_MXC_PROBE_TIMEOUT: Duration = Duration::from_secs(10);

#[cfg(windows)]
pub(crate) const MIN_MXC_PROBE_TIMEOUT: Duration = Duration::from_secs(1);

#[cfg(windows)]
pub(crate) const MAX_MXC_PROBE_TIMEOUT: Duration = Duration::from_secs(60);

#[cfg(windows)]
pub(crate) const MXC_PROBE_TIMEOUT_ENV: &str = "XIHE_MXC_PROBE_TIMEOUT_MS";

/// Parse the operator override. Missing/invalid values fall back to the
/// default; valid values are clamped so a typo cannot disable the probe gate.
#[cfg(windows)]
pub(crate) fn resolve_mxc_probe_timeout(raw: Option<&str>) -> Duration {
    raw.and_then(|value| value.trim().parse::<u64>().ok())
        .map(Duration::from_millis)
        .unwrap_or(DEFAULT_MXC_PROBE_TIMEOUT)
        .clamp(MIN_MXC_PROBE_TIMEOUT, MAX_MXC_PROBE_TIMEOUT)
}

/// `CREATE_NO_WINDOW` (`0x0800_0000`): create the child without a console
/// window. Every process this module spawns is captured through pipes and never
/// needs a console; without the flag each one flashes a terminal and steals
/// focus on Windows (the same flag `job_engine` and `plugin::runner` use).
#[cfg(windows)]
pub(crate) const CREATE_NO_WINDOW: u32 = 0x0800_0000;

/// Apply the window-less creation flag to a Windows command.
///
/// Centralised so the four Windows spawn sites (`execute_host`,
/// `execute_mxc`, the `taskkill` in `terminate_process_tree`, and
/// `run_mxc_probe_command`) cannot drift; the tripwire test in this module
/// counts the call sites.
#[cfg(windows)]
pub(crate) fn hide_console_window(
    command: &mut tokio::process::Command,
) -> &mut tokio::process::Command {
    command.creation_flags(CREATE_NO_WINDOW)
}
