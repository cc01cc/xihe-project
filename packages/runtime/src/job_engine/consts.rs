use super::*;

pub(crate) const CANCEL_POLL_INTERVAL: Duration = Duration::from_millis(25);

pub(crate) const CLEANUP_NOT_STARTED: &str = "not_started";

/// Bounded retry schedule for transient process-creation failures: at most two
/// retries, 100 ms then 300 ms. There is deliberately no unbounded loop.
pub(crate) const SPAWN_RETRY_DELAYS_MS: [u64; 2] = [100, 300];

/// Win32 codes that mean "the host is momentarily out of memory / resources"
/// rather than "this launch is invalid":
/// `8` = `ERROR_NOT_ENOUGH_MEMORY`, `14` = `ERROR_OUTOFMEMORY`,
/// `232` = `ERROR_NO_DATA` (the `0x800700E8` code seen from CreateProcess under
/// load) and `1450` = `ERROR_NO_SYSTEM_RESOURCES`.
pub(crate) const TRANSIENT_SPAWN_ERROR_CODES: [i32; 4] = [8, 14, 232, 1450];
