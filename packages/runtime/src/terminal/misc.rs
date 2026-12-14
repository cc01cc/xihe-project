use super::*;

pub(crate) fn ensure_write_within_limit(len: usize) -> Result<(), TerminalError> {
    if len > TERMINAL_WRITE_LIMIT_BYTES {
        return Err(TerminalError::Io(format!(
            "terminal write is {len} bytes; limit is {TERMINAL_WRITE_LIMIT_BYTES}"
        )));
    }
    Ok(())
}

/// Capability projection: the PTY face is real only on `windows-mxc`
/// (MXC `IsolationSession` is a Windows-only backend; there is no build
/// feature to opt into — the SDK dependency is Windows-targeted). Identity
/// mapping is explicitly `none`; IsolationSession rejects every filesystem policy.
pub fn capability(execution_mode: &str) -> serde_json::Value {
    if execution_mode != "windows-mxc" {
        return serde_json::json!({
            "available": false,
            "reason": "terminal requires windows-mxc",
            "workspaceLimit": workspace_limit(),
        });
    }
    let sdk = crate::mxc_sdk::capability();
    serde_json::json!({
        "available": sdk.isolation_session,
        "backend": "isolation_session",
        "pty": "container::spawn_in_container_with_pty",
        "perRunLimit": 1,
        "workspaceLimit": workspace_limit(),
        "concurrentSandboxes": true,
        "identity": "independent-windows-agent-user",
        "identityMapping": "none",
        "filesystemPolicy": "none",
        "reason": if sdk.isolation_session {
            serde_json::Value::Null
        } else {
            serde_json::Value::String(
                "isolation_session backend is Windows-only; this build targets another platform"
                    .to_string(),
            )
        },
    })
}

#[cfg(windows)]
pub(crate) type SandboxTeardown = Box<dyn Fn(&str, bool) + Send + Sync>;

#[cfg(windows)]
pub(crate) struct SandboxCleanup {
    pub(crate) sandbox_id: String,
    pub(crate) started: bool,
    pub(crate) armed: bool,
    pub(crate) teardown: SandboxTeardown,
}

#[cfg(windows)]
impl SandboxCleanup {
    pub(crate) fn new(sandbox_id: String) -> Self {
        Self {
            sandbox_id,
            started: false,
            armed: true,
            teardown: Box::new(teardown_sandbox),
        }
    }

    pub(crate) fn disarm(&mut self) {
        self.armed = false;
    }
}

#[cfg(windows)]
pub(crate) fn teardown_sandbox(sandbox_id: &str, started: bool) {
    if started {
        let _ = crate::mxc_sdk::stop_isolation_session(sandbox_id);
    }
    let _ = crate::mxc_sdk::deprovision_isolation_session(sandbox_id);
}

#[cfg(windows)]
impl Drop for SandboxCleanup {
    fn drop(&mut self) {
        if !self.armed {
            return;
        }
        (self.teardown)(&self.sandbox_id, self.started);
    }
}

impl Drop for TerminalManager {
    fn drop(&mut self) {
        let report = self.shutdown_all();
        if !report.is_success() {
            tracing::error!(
                requested = report.requested,
                closed = report.closed.len(),
                failed = report.failed.len(),
                "terminal manager drop left sandboxes for entry-drop retry"
            );
        }
    }
}

pub(crate) fn map_sdk_error(error: MxcSdkError) -> TerminalError {
    match error.code {
        crate::mxc_sdk::SDK_UNAVAILABLE_CODE | crate::mxc_sdk::SDK_UNSUPPORTED_CODE => {
            TerminalError::Unsupported(error.message)
        }
        crate::mxc_sdk::SDK_TRANSIENT_CODE => TerminalError::Transient(error.message),
        _ => TerminalError::Io(error.message),
    }
}

#[cfg(windows)]
pub(crate) fn mxc_size(size: TerminalSize) -> mxc_sdk::v1::MxcPtySize {
    mxc_sdk::v1::MxcPtySize {
        rows: size.rows,
        cols: size.cols,
        pixel_width: size.pixel_width,
        pixel_height: size.pixel_height,
    }
}
