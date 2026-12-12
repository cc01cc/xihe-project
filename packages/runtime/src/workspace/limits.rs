use super::*;

/// Sandbox container resource defaults (env-overridable).
pub const DEFAULT_SANDBOX_MEMORY_MB: u64 = 512;

pub const DEFAULT_SANDBOX_CPUS: u64 = 2;

pub const DEFAULT_SANDBOX_PIDS_LIMIT: u64 = 100;

/// Sanity bounds for env overrides: reject implausible values instead of
/// handing them to Docker (1 TiB / 256 CPUs / 1M pids).
pub(crate) const MAX_SANDBOX_MEMORY_MB: u64 = 1024 * 1024;

pub(crate) const MAX_SANDBOX_CPUS: u64 = 256;

pub(crate) const MAX_SANDBOX_PIDS_LIMIT: u64 = 1_000_000;

/// Sandbox container resource limits.
///
/// Deployment authority is the environment (`XIHE_SANDBOX_MEMORY_MB`,
/// `XIHE_SANDBOX_CPUS`, `XIHE_SANDBOX_PIDS_LIMIT`), resolved when a sandbox
/// container is created. Malformed or out-of-range values fall back to the
/// default for that field and log a warning; the effective values are logged
/// on every container create.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SandboxResourceLimits {
    pub memory_bytes: i64,
    pub memory_swap_bytes: i64,
    pub nano_cpus: i64,
    pub pids_limit: i64,
}

impl Default for SandboxResourceLimits {
    fn default() -> Self {
        let memory_bytes = (DEFAULT_SANDBOX_MEMORY_MB * 1024 * 1024) as i64;
        Self {
            memory_bytes,
            // Keep swap == memory: no extra swap beyond the memory limit.
            memory_swap_bytes: memory_bytes,
            nano_cpus: (DEFAULT_SANDBOX_CPUS * 1_000_000_000) as i64,
            pids_limit: DEFAULT_SANDBOX_PIDS_LIMIT as i64,
        }
    }
}

impl SandboxResourceLimits {
    /// Resolve limits from the process environment.
    pub fn from_env() -> Self {
        Self::from_lookup(|key| std::env::var(key).ok())
    }

    pub(crate) fn from_lookup(lookup: impl Fn(&str) -> Option<String>) -> Self {
        let mut limits = Self::default();

        if let Some(raw) = lookup("XIHE_SANDBOX_MEMORY_MB") {
            match parse_sandbox_env_u64(&raw, 1, MAX_SANDBOX_MEMORY_MB) {
                Some(mb) => {
                    limits.memory_bytes = (mb * 1024 * 1024) as i64;
                    limits.memory_swap_bytes = limits.memory_bytes;
                }
                None => warn!(
                    "invalid XIHE_SANDBOX_MEMORY_MB={raw:?}; using default {} MB",
                    DEFAULT_SANDBOX_MEMORY_MB
                ),
            }
        }
        if let Some(raw) = lookup("XIHE_SANDBOX_CPUS") {
            match parse_sandbox_env_u64(&raw, 1, MAX_SANDBOX_CPUS) {
                Some(cpus) => limits.nano_cpus = (cpus * 1_000_000_000) as i64,
                None => warn!(
                    "invalid XIHE_SANDBOX_CPUS={raw:?}; using default {}",
                    DEFAULT_SANDBOX_CPUS
                ),
            }
        }
        if let Some(raw) = lookup("XIHE_SANDBOX_PIDS_LIMIT") {
            match parse_sandbox_env_u64(&raw, 1, MAX_SANDBOX_PIDS_LIMIT) {
                Some(pids) => limits.pids_limit = pids as i64,
                None => warn!(
                    "invalid XIHE_SANDBOX_PIDS_LIMIT={raw:?}; using default {}",
                    DEFAULT_SANDBOX_PIDS_LIMIT
                ),
            }
        }
        limits
    }
}

pub(crate) fn parse_sandbox_env_u64(raw: &str, min: u64, max: u64) -> Option<u64> {
    raw.trim()
        .parse::<u64>()
        .ok()
        .filter(|value| (min..=max).contains(value))
}
