use super::*;

impl ShadowGit {
    /// Count and wrap a self store-write failure (visibility requirement).
    pub(crate) fn store_capture_failure(&self, detail: impl Into<String>) -> CheckpointError {
        let detail = detail.into();
        self.store_failures.fetch_add(1, Ordering::SeqCst);
        warn!(store_error = "self_capture_failed", detail = %detail, "checkpoint self store capture failed");
        CheckpointError::StoreCaptureFailed { detail }
    }
}
