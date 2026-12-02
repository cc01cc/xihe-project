//! Non-Windows counterpart of the Windows-only MXC probe.
//!
//! Keep `probe.rs` Windows-only: it imports Win32-only process helpers. The
//! rest of the Runtime still compiles on non-Windows hosts, where MXC is
//! explicitly unavailable rather than silently falling back to host execution.

use super::*;

pub(super) async fn probe_mxc() -> Result<BackendCapabilitySnapshot> {
    Ok(BackendCapabilitySnapshot::unavailable(
        "windows-mxc",
        "builtin",
        "experimental",
        "windows-mxc",
        "UNSUPPORTED_PLATFORM",
        Some(diagnostics(None)),
    ))
}
