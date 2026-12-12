use super::*;

impl CheckpointService {
    /// Diagnostics projection used by `GET /internal/v1/runtime/diagnostics`.
    pub async fn diagnostics(&self) -> CheckpointDiagnostics {
        let capability = self.engine.probe().await;
        let mut fsck = FsckDiagnostics::default();
        let mut unmapped_slices = 0usize;
        let mut incomplete_restore = IncompleteRestoreDiagnostics::default();
        if let Some(store_root) = self.engine.store_root()
            && let Ok(store) = Store::open(store_root)
        {
            if let Ok(report) = fsck_store(&store, false) {
                fsck = FsckDiagnostics {
                    ok: report.is_clean(),
                    findings: report.findings.len(),
                    repaired: report
                        .findings
                        .iter()
                        .filter(|finding| finding.repaired)
                        .count(),
                    last_run_at_ms: now_ms(),
                };
            }
            let slices = store.root().join("slices");
            if let Ok(entries) = std::fs::read_dir(&slices) {
                for entry in entries.flatten() {
                    if !entry.file_type().map(|kind| kind.is_dir()).unwrap_or(false) {
                        continue;
                    }
                    let root = entry.file_name().to_string_lossy().to_string();
                    if let Ok(list) = list_slices(&store, &root) {
                        unmapped_slices += list.unmapped_slices.len();
                    }
                }
            }
        }
        if let Ok(entries) = std::fs::read_dir(self.engine.host_root()) {
            for entry in entries.flatten() {
                let name = entry.file_name().to_string_lossy().to_string();
                if name.starts_with('.')
                    || !entry.file_type().map(|kind| kind.is_dir()).unwrap_or(false)
                {
                    continue;
                }
                if let Ok(status) = restore_status(&entry.path())
                    && status.incomplete
                {
                    incomplete_restore.incomplete = true;
                    incomplete_restore.restore_id = status
                        .marker
                        .as_ref()
                        .map(|marker| marker.restore_id.clone());
                    incomplete_restore.trash_entries = status.trash_entries.len();
                }
            }
        }
        let last_gc = self
            .last_gc
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .clone();
        CheckpointDiagnostics {
            git_version: capability.version,
            capable: capability.available,
            shadow_root: self
                .engine
                .host_root()
                .join(SHADOW_DIR_NAME)
                .to_string_lossy()
                .replace('\\', "/"),
            active_capture_locks: self.engine.active_capture_locks(),
            active_restore_locks: self.engine.active_restore_locks(),
            nested_repo_policy: self.engine.nested_repo_policy().as_str(),
            checkpoint_storage: self.engine.checkpoint_storage().as_str(),
            store_failures: self.engine.store_failures(),
            shadow_backup_failures: self.engine.shadow_backup_failures(),
            store_root: self
                .engine
                .store_root()
                .map(|root| root.to_string_lossy().replace('\\', "/")),
            fsck,
            incomplete_restore,
            unmapped_slices,
            last_gc,
        }
    }

    /// Explicit self-mode GC: store blob/cache sweep, no git spawn.
    pub(crate) fn store_gc_sweep(&self, workspace_id: &str) -> Result<GcOutcome, GcFailure> {
        use crate::checkpoint_store::gc::{GcError, GcOptions, gc as store_gc};

        let Some(store_root) = self.engine.store_root() else {
            return Err(GcFailure::Unavailable {
                reason: Cow::Borrowed("STORE_NOT_INITIALIZED"),
                detail: "self GC has no configured store root".into(),
            });
        };
        let store = Store::open(store_root).map_err(|error| GcFailure::Unavailable {
            reason: Cow::Borrowed("STORE_IO"),
            detail: error.to_string(),
        })?;
        let sweep = store_gc(
            &store,
            &GcOptions {
                repair: true,
                ..GcOptions::default()
            },
        )
        .map_err(|error| {
            let (reason, detail) = match &error {
                GcError::Busy => (Cow::Borrowed(REASON_STORE_BUSY), error.to_string()),
                GcError::ReferenceCorrupt(_) => {
                    (Cow::Borrowed("GC_REFERENCE_CORRUPT"), error.to_string())
                }
                GcError::Io(_) => (Cow::Borrowed("GC_IO"), error.to_string()),
                GcError::Store(_) => (Cow::Borrowed("GC_STORE"), error.to_string()),
                GcError::InjectedCrash => (Cow::Borrowed("GC_CRASH_INJECTED"), error.to_string()),
            };
            GcFailure::Unavailable {
                reason,
                detail: detail.to_string(),
            }
        })?;
        let kept = list_slices(&store, workspace_id)
            .map(|list| list.slices.len())
            .unwrap_or(0);
        let diagnostics = LastGcDiagnostics {
            at_ms: now_ms(),
            dry_run: sweep.dry_run,
            candidates: sweep.candidates,
            candidate_bytes: sweep.candidate_bytes,
            deleted: sweep.deleted,
            bytes_freed: sweep.bytes_freed,
            journal: sweep.journal_path,
        };
        *self.last_gc.lock().unwrap_or_else(PoisonError::into_inner) = Some(diagnostics);
        info!(
            store_root = %store.root().display(),
            candidates = sweep.candidates,
            blobs_deleted = sweep.deleted,
            kept_slices = kept,
            "checkpoint self GC store sweep completed (no git spawn)"
        );
        Ok(GcOutcome {
            counts: GcCounts { deleted: 0, kept },
        })
    }
    pub(crate) async fn best_effort_gc(&self, workspace_id: &str) {
        // Self mode: the store is authoritative; skip git retention entirely
        // (explicit GC runs the store sweep above).
        if self.engine.checkpoint_storage() == CheckpointStorageMode::Self_ {
            return;
        }
        match self
            .engine
            .retention_gc(workspace_id, self.max_slices, self.ttl_days)
            .await
        {
            Ok(report) => {
                if !report.deleted_slices.is_empty() {
                    info!(
                        workspace_id,
                        deleted = report.deleted_slices.len(),
                        "post-capture checkpoint retention removed slices"
                    );
                }
            }
            Err(error) => {
                warn!(
                    workspace_id,
                    error = %error,
                    "post-capture checkpoint retention failed (ignored; the capture result is authoritative)"
                );
            }
        }
    }
}
