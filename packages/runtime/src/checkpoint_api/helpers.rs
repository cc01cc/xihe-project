use super::*;

/// Replay-cache key for one `(workspace, root, run)` capture.
/// Root ids are workspace-id shaped (no `/`), so the composite stays unambiguous.
pub(crate) fn capture_key(workspace_id: &str, root_id: &str, run_id: &str) -> String {
    format!("{workspace_id}/{root_id}/{run_id}")
}

/// `GIT_TOO_OLD` when a version string was reported but rejected (below 2.20 or
/// unparseable), `GIT_UNAVAILABLE` when the binary itself could not be probed.
pub(crate) fn unavailable_reason(version: &Option<String>) -> &'static str {
    if version.is_some() {
        REASON_GIT_TOO_OLD
    } else {
        REASON_GIT_UNAVAILABLE
    }
}

pub(crate) fn engine_reason(error: &CheckpointError) -> Cow<'static, str> {
    match error {
        CheckpointError::WorkspaceMissing(_) => Cow::Borrowed(REASON_WORKSPACE_UNKNOWN),
        CheckpointError::GitUnavailable(_) => Cow::Borrowed(REASON_GIT_UNAVAILABLE),
        CheckpointError::StoreFailure { reason, .. } => Cow::Owned(reason.clone()),
        CheckpointError::StoreCaptureFailed { .. } => Cow::Borrowed(REASON_SELF_STORE_CORRUPT),
        _ => Cow::Borrowed(REASON_GIT_FAILED),
    }
}

pub(crate) fn capture_failure(error: CheckpointError) -> CaptureFailure {
    let detail = error.to_string();
    match error {
        CheckpointError::InvalidIdentifier { .. } => CaptureFailure::Validation { detail },
        CheckpointError::WorkspaceMissing(_) => CaptureFailure::Unavailable {
            reason: Cow::Borrowed(REASON_WORKSPACE_UNKNOWN),
            detail,
        },
        CheckpointError::GitUnavailable(_) => CaptureFailure::Unavailable {
            reason: Cow::Borrowed(REASON_GIT_UNAVAILABLE),
            detail,
        },
        CheckpointError::NestedRepoLimit { .. } => CaptureFailure::Unavailable {
            reason: Cow::Borrowed(REASON_NESTED_REPO_LIMIT),
            detail,
        },
        CheckpointError::StoreFailure { reason, .. } => CaptureFailure::Unavailable {
            reason: Cow::Owned(reason),
            detail,
        },
        _ => CaptureFailure::Unavailable {
            reason: Cow::Borrowed(REASON_GIT_FAILED),
            detail,
        },
    }
}

pub(crate) fn now_ms() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|duration| duration.as_millis() as u64)
        .unwrap_or(0)
}
