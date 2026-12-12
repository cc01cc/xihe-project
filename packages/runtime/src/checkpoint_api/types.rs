use super::*;

/// `POST .../checkpoints/gc` 200 body.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct GcOutcome {
    pub counts: GcCounts,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct GcCounts {
    /// Slices removed by this sweep.
    pub deleted: usize,
    /// Slices kept by this sweep.
    pub kept: usize,
}

/// Diagnostics projection (no secrets; `gitVersion` may be absent).
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CheckpointDiagnostics {
    pub git_version: Option<String>,
    pub capable: bool,
    pub shadow_root: String,
    /// Number of capture locks currently held (short capture operations only).
    pub active_capture_locks: usize,
    /// Number of restore locks currently held (second concurrent restore is
    /// rejected while this is non-zero).
    pub active_restore_locks: usize,
    /// Nested-repository policy token (`opaque` | `reject`).
    pub nested_repo_policy: &'static str,
    /// `git` (default), `dual`, or explicit-only `self`.
    pub checkpoint_storage: &'static str,
    /// Number of store-mirror write attempts that failed since process start.
    pub store_failures: u64,
    /// Best-effort shadow backup failures after a successful self
    /// capture (store stayed authoritative; never silent).
    pub shadow_backup_failures: u64,
    /// Configured store root; absent for `git` mode.
    pub store_root: Option<String>,
    /// Last store fsck summary (non-mutating check).
    pub fsck: FsckDiagnostics,
    /// Incomplete restore marker/trash summary.
    pub incomplete_restore: IncompleteRestoreDiagnostics,
    /// Slices without an `index/refs` mapping.
    pub unmapped_slices: usize,
    /// Last GC attempt (retention or store GC).
    pub last_gc: Option<LastGcDiagnostics>,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct FsckDiagnostics {
    pub ok: bool,
    pub findings: usize,
    pub repaired: usize,
    pub last_run_at_ms: u64,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct IncompleteRestoreDiagnostics {
    pub incomplete: bool,
    pub restore_id: Option<String>,
    pub trash_entries: usize,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct LastGcDiagnostics {
    pub at_ms: u64,
    pub dry_run: bool,
    pub candidates: usize,
    pub candidate_bytes: u64,
    pub deleted: usize,
    pub bytes_freed: u64,
    pub journal: Option<String>,
}

/// `capture` failure mapped to the frozen HTTP statuses (400/503).
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CaptureFailure {
    /// 400: workspace or run identifier fails the frozen validation contract.
    Validation { detail: String },
    /// 503: git probe or workspace failure; `reason` is the frozen code.
    Unavailable {
        reason: Cow<'static, str>,
        detail: String,
    },
}

/// `gc` failure (400/409/503).
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum GcFailure {
    Validation {
        detail: String,
    },
    /// 409: GC is disabled at runtime (`XIHE_CHECKPOINT_GC=off`).
    Disabled {
        detail: String,
    },
    Unavailable {
        reason: Cow<'static, str>,
        detail: String,
    },
}

/// `cleanup` failure (400/409/503).
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CleanupFailure {
    /// 400: workspace identifier fails the frozen validation contract.
    Validation { detail: String },
    /// 409: a capture or restore currently owns the workspace (no queueing).
    Busy,
    /// 503: git probe or workspace failure; `reason` is the frozen code.
    Unavailable {
        reason: Cow<'static, str>,
        detail: String,
    },
}

/// Host-side Run-checkpoint service: single owner of the engine and the
/// in-memory same-run capture idempotency records.
///
/// `captures` is an in-memory map keyed `workspaceId/runId`: within one Runtime
/// process a replayed capture returns the identical body (verified against the
/// still-existing slice ref). After a restart the map is empty; replaying a run
/// whose workspace did not change since its slice reports `noChange` (the chain
/// tail already carries that tree) instead of minting a duplicate slice, while a
/// workspace that changed again produces a new slice. The CP row remains the
/// durable projection.
pub struct CheckpointService {
    pub(crate) engine: ShadowGit,
    pub(crate) captures: StdMutex<HashMap<String, CaptureOutcome>>,
    pub(crate) max_slices: usize,
    pub(crate) ttl_days: u64,
    pub(crate) auto_gc: bool,
    pub(crate) gc_enabled: bool,
    pub(crate) last_gc: StdMutex<Option<LastGcDiagnostics>>,
}
