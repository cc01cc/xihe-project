/// Reserved capture id of the workspace materialization baseline (C0).
///
/// The id is a plain 2-character run id, so it passes [`validate_run_id`] without
/// a special case; C0 captures flow through the same engine path as Run
/// terminal captures (best-effort, never blocking materialization).
pub const C0_RUN_ID: &str = "c0";

/// `CHECKPOINT_UNAVAILABLE` reasons (frozen CP-facing codes).
pub const REASON_GIT_UNAVAILABLE: &str = "GIT_UNAVAILABLE";

pub const REASON_GIT_TOO_OLD: &str = "GIT_TOO_OLD";

pub const REASON_GIT_FAILED: &str = "GIT_FAILED";

pub const REASON_WORKSPACE_UNKNOWN: &str = "WORKSPACE_UNKNOWN";

/// Capture rejected because nested repositories are present and the opt-in
/// hard limit (default off) is enabled; the detail lists the offending paths.
pub const REASON_NESTED_REPO_LIMIT: &str = "NESTED_REPO_LIMIT";

/// Store and self-mode failure reasons. Unknown adapter reasons are carried
/// through as `Cow::Owned`; these are only the known tokens used by this crate.
pub const REASON_STORE_BUSY: &str = "STORE_BUSY";

pub const REASON_STORE_CORRUPT: &str = "STORE_CORRUPT";

pub const REASON_SELF_STORE_CORRUPT: &str = "SELF_STORE_CORRUPT";

pub const REASON_STORE_SLICE_UNMAPPED: &str = "STORE_SLICE_UNMAPPED";

pub const REASON_STORE_GC_DISABLED: &str = "STORE_GC_DISABLED";

pub const REASON_SELF_ACK_REQUIRED: &str = "SELF_ACK_REQUIRED";

pub const REASON_SELF_MODE_FORBIDDEN: &str = "SELF_MODE_FORBIDDEN";

pub const REASON_SELF_PREFLIGHT_BLOCKED: &str = "SELF_PREFLIGHT_BLOCKED";
