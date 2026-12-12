use super::*;

/// Resolve the containment requested by the job adapter. The SDK presence is a
/// build feature, so this is a compile-time fact rather than a probe heuristic.
pub fn resolve_containment(plan: &MxcSdkPlan) -> Result<ContainmentSelection, MxcSdkError> {
    match plan.containment {
        MxcContainment::ProcessContainer => Ok(ContainmentSelection::ProcessContainer),
        MxcContainment::IsolationSession => {
            #[cfg(all(windows, feature = "mxc-sdk-isolation-session"))]
            {
                Ok(ContainmentSelection::IsolationSession)
            }
            #[cfg(not(all(windows, feature = "mxc-sdk-isolation-session")))]
            {
                Err(MxcSdkError::unavailable(
                    "isolation_session requires the mxc-sdk-isolation-session Cargo feature",
                ))
            }
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ContainmentSelection {
    ProcessContainer,
    IsolationSession,
}

/// A running process exposed through the SDK PTY surface.
pub struct MxcTerminal {
    #[cfg(windows)]
    pub(crate) inner: Arc<Mutex<mxc_sdk::v1::MxcPtyProcess>>,
    #[cfg(windows)]
    pub(crate) writer: Arc<Mutex<Box<dyn Write + Send>>>,
    #[cfg(windows)]
    pub(crate) output: Arc<(Mutex<TerminalOutputState>, std::sync::Condvar)>,
    #[cfg(windows)]
    pub(crate) size: Arc<Mutex<mxc_sdk::v1::MxcPtySize>>,
}

#[cfg(windows)]
#[derive(Default)]
pub(crate) struct TerminalOutputState {
    pub(crate) bytes: Vec<u8>,
    pub(crate) eof: bool,
    pub(crate) error: Option<String>,
    pub(crate) dropped_bytes: u64,
}

/// Bounded pending PTY output. Older bytes are dropped (and reported) rather
/// than letting an unread terminal grow without limit.
pub const TERMINAL_PENDING_CAP_BYTES: usize = 1024 * 1024;

#[cfg(windows)]
pub(crate) const PTY_KILL_REAP_TIMEOUT_MS: u64 = 5_000;

#[cfg(windows)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum PtyExitState {
    Running,
    Exited(i32),
    TimedOut,
}

#[cfg(windows)]
pub(crate) fn pty_exit_state(
    process: &mxc_sdk::v1::MxcPtyProcess,
) -> Result<PtyExitState, MxcSdkError> {
    match process.try_wait() {
        Ok(Some(code)) => Ok(PtyExitState::Exited(code)),
        Ok(None) => Ok(PtyExitState::Running),
        Err(error) if error.kind() == std::io::ErrorKind::TimedOut => Ok(PtyExitState::TimedOut),
        Err(error) => Err(MxcSdkError::transient(format!("PTY try_wait: {error}"))),
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MxcTerminalOutput {
    pub data: Vec<u8>,
    pub eof: bool,
    pub dropped_bytes: u64,
    pub pending_bytes: usize,
}
