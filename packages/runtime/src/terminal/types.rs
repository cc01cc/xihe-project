use super::*;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TerminalSize {
    pub rows: u16,
    pub cols: u16,
    pub pixel_width: u16,
    pub pixel_height: u16,
}

impl Default for TerminalSize {
    fn default() -> Self {
        Self {
            rows: DEFAULT_TERMINAL_ROWS,
            cols: DEFAULT_TERMINAL_COLS,
            pixel_width: 0,
            pixel_height: 0,
        }
    }
}

impl TerminalSize {
    pub fn validate(self) -> Result<Self, TerminalError> {
        if self.rows == 0 || self.cols == 0 {
            return Err(TerminalError::InvalidSize);
        }
        Ok(self)
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum TerminalError {
    Unsupported(String),
    NotFound,
    RunMismatch,
    Closing,
    CapacityExceeded { limit: usize },
    RunAlreadyHasSandbox,
    InvalidSize,
    Transient(String),
    Io(String),
}

impl TerminalError {
    pub fn code(&self) -> &'static str {
        match self {
            Self::Unsupported(_) => "UNSUPPORTED",
            Self::NotFound => "TERMINAL_NOT_FOUND",
            Self::RunMismatch => "TERMINAL_RUN_MISMATCH",
            Self::Closing => "TERMINAL_CLOSING",
            Self::CapacityExceeded { .. } => "TERMINAL_CAPACITY_EXCEEDED",
            Self::RunAlreadyHasSandbox => "TERMINAL_RUN_LIMIT_EXCEEDED",
            Self::InvalidSize => "TERMINAL_INVALID_SIZE",
            Self::Transient(_) => "TERMINAL_TRANSIENT",
            Self::Io(_) => "TERMINAL_IO_ERROR",
        }
    }

    pub fn message(&self) -> String {
        match self {
            Self::Unsupported(message) | Self::Transient(message) | Self::Io(message) => {
                message.clone()
            }
            Self::NotFound => "terminal not found".to_string(),
            Self::RunMismatch => "terminal is owned by a different run".to_string(),
            Self::Closing => "terminal teardown is already in progress".to_string(),
            Self::CapacityExceeded { limit } => {
                format!("terminal capacity exceeded (limit {limit})")
            }
            Self::RunAlreadyHasSandbox => "this run already owns a state-aware sandbox".to_string(),
            Self::InvalidSize => "terminal rows and cols must be non-zero".to_string(),
        }
    }
}

pub(crate) struct ReservationRecord {
    pub(crate) workspace_id: String,
    pub(crate) run_id: String,
}

#[derive(Default)]
pub(crate) struct TerminalState {
    pub(crate) entries: HashMap<String, Arc<TerminalEntry>>,
    pub(crate) reservations: HashMap<String, ReservationRecord>,
    pub(crate) closing: HashSet<String>,
    pub(crate) closed_runs: HashSet<(String, String)>,
}

pub(crate) struct TerminalReservation<'a> {
    pub(crate) state: &'a Mutex<TerminalState>,
    pub(crate) id: String,
}

impl Drop for TerminalReservation<'_> {
    fn drop(&mut self) {
        if let Ok(mut state) = self.state.lock() {
            state.reservations.remove(&self.id);
        }
    }
}

impl std::fmt::Display for TerminalError {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(formatter, "{}: {}", self.code(), self.message())
    }
}

impl std::error::Error for TerminalError {}
