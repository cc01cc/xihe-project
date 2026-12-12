use super::*;

impl CheckpointService {
    /// Fail-closed startup validation for `self`: open the store, discover
    /// roots, verify every root's shadow exists, run preflight (including refs
    /// backfill + fsck + read-path readiness), and reject if anything is incomplete.
    /// This is deliberately synchronous and runs before the HTTP server starts.
    pub fn validate_self_startup(&self) -> Result<(), String> {
        let Some(store_root) = self.engine.store_root() else {
            return Err("STORE_NOT_INITIALIZED: self mode has no store root".into());
        };
        let store = Store::open(store_root)
            .map_err(|error| format!("STORE_IO: store open failed: {error}"))?;
        let slices = store_root.join("slices");
        let mut roots = Vec::new();
        if slices.is_dir() {
            for entry in std::fs::read_dir(&slices)
                .map_err(|error| format!("STORE_IO: slices scan failed: {error}"))?
            {
                let entry = entry.map_err(|error| format!("STORE_IO: slices entry: {error}"))?;
                if entry
                    .file_type()
                    .map_err(|error| format!("STORE_IO: slices type: {error}"))?
                    .is_dir()
                {
                    roots.push(entry.file_name().to_string_lossy().to_string());
                }
            }
        }
        // Git is the best-effort backup, not a gate. When the
        // binary is absent the shadow cross-check degrades with a visible WARN
        // instead of blocking self startup; store validation still runs.
        let git_available = self.engine.git_binary_available();
        if !git_available && !roots.is_empty() {
            tracing::warn!(
                roots = roots.len(),
                "self startup: git unavailable; shadow validation degraded (store is primary, backup will be skipped)"
            );
        }
        let mut shadows = std::collections::HashMap::new();
        for root in &roots {
            let work_tree = self
                .engine
                .work_tree_for_root(root)
                .map_err(|error| format!("SELF_PREFLIGHT_BLOCKED: root {root}: {error}"))?;
            if store.root().starts_with(&work_tree) {
                return Err(format!(
                    "SELF_PREFLIGHT_BLOCKED: store root {} is inside capture root {}",
                    store.root().display(),
                    work_tree.display()
                ));
            }
            if !git_available {
                continue;
            }
            let shadow = self
                .engine
                .shadow_git_dir(root)
                .map_err(|error| format!("SELF_SHADOW_MISSING: {root}: {error}"))?;
            if !shadow.is_dir() {
                return Err(format!(
                    "SELF_SHADOW_MISSING: shadow for root {root} is missing at {}",
                    shadow.display()
                ));
            }
            shadows.insert(root.clone(), shadow);
        }
        let report = run_preflight(
            &store,
            &PreflightOptions {
                roots: roots.clone(),
                shadow_git_dirs: shadows,
                enforce_read_paths: true,
                ..PreflightOptions::default()
            },
        )
        .map_err(|error| format!("SELF_PREFLIGHT_BLOCKED: preflight io: {error}"))?;
        if !report.ok || !report.store_ok || !report.fsck_clean || !report.blockers.is_empty() {
            return Err(format!(
                "SELF_PREFLIGHT_BLOCKED: ok={} store_ok={} fsck_clean={} blockers={:?}",
                report.ok, report.store_ok, report.fsck_clean, report.blockers
            ));
        }
        if report
            .roots
            .iter()
            .any(|root| !root.unmapped_slices.is_empty() || !root.symlink_blockers.is_empty())
        {
            return Err(format!(
                "SELF_PREFLIGHT_BLOCKED: root report incomplete: {report:?}"
            ));
        }
        Ok(())
    }

    /// Refresh the effective work tree from the
    /// validated ExecutionSpec/materialized instance path before an operation.
    pub fn set_work_tree(&self, workspace_id: &str, path: PathBuf) {
        self.engine.set_work_tree_override(workspace_id, path);
    }

    /// Register the ordered declared roots of one
    /// workspace `(root_id, host_path)`. This is what turns per-root capture from
    /// a naming convention into a routed operation: the engine learns both the
    /// shadow-repo key and the work tree of every root.
    pub fn set_declared_roots(&self, workspace_id: &str, roots: Vec<(String, String)>) {
        self.engine.set_declared_roots(workspace_id, roots);
    }

    /// Drops the declared-root registration of a destroyed/unmaterialized workspace.
    pub fn clear_declared_roots(&self, workspace_id: &str) {
        self.engine.clear_declared_roots(workspace_id);
    }

    /// The declared roots currently registered for one workspace.
    pub fn declared_roots(&self, workspace_id: &str) -> Vec<(String, String)> {
        self.engine.declared_roots(workspace_id)
    }

    /// Drops a stale work-tree override for a destroyed/unmaterialized workspace.
    pub fn clear_work_tree(&self, workspace_id: &str) {
        self.engine.clear_work_tree_override(workspace_id);
    }

    /// Capture one explicitly selected declared root.
    ///
    /// Idempotent per `(workspace, root, run)` within this process: a replay whose
    /// slice ref still resolves returns the recorded outcome unchanged.
    pub async fn capture(
        &self,
        workspace_id: &str,
        root_id: &str,
        run_id: &str,
        actor: &str,
        call_id: &str,
        abnormal: bool,
    ) -> Result<CaptureOutcome, CaptureFailure> {
        self.capture_for_root(workspace_id, root_id, run_id, actor, call_id, abnormal)
            .await
    }

    /// Capture **one declared root** into its own slice chain.
    ///
    /// The replay cache is keyed by `(workspace, root, run)` so two roots of the
    /// same workspace can be captured for the same run without one replaying the
    /// other's outcome.
    pub async fn capture_for_root(
        &self,
        workspace_id: &str,
        root_id: &str,
        run_id: &str,
        actor: &str,
        call_id: &str,
        abnormal: bool,
    ) -> Result<CaptureOutcome, CaptureFailure> {
        validate_workspace_id(workspace_id).map_err(|error| CaptureFailure::Validation {
            detail: error.to_string(),
        })?;
        validate_workspace_id(root_id).map_err(|error| CaptureFailure::Validation {
            detail: error.to_string(),
        })?;
        validate_run_id(run_id).map_err(|error| CaptureFailure::Validation {
            detail: error.to_string(),
        })?;
        // The self primary path (Flatten default) must not gate on git
        // capability; every other combination keeps the probe.
        let needs_git_gate = self.engine.checkpoint_storage() != CheckpointStorageMode::Self_
            || self.engine.nested_repo_policy() != NestedRepoPolicy::Flatten;
        if needs_git_gate {
            let capability = self.engine.probe().await;
            if !capability.available {
                return Err(CaptureFailure::Unavailable {
                    reason: unavailable_reason(&capability.version).into(),
                    detail: capability.detail,
                });
            }
        }
        let key = capture_key(workspace_id, root_id, run_id);
        let existing = self
            .captures
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .get(&key)
            .cloned();
        if let Some(record) = existing
            && let Some(slice_ref) = record.slice_ref.as_deref()
        {
            // Self/store mode never reclaims slices behind the cache (cleanup
            // clears this map), so the cached record is authoritative without
            // asking git.
            if self.engine.checkpoint_storage() == CheckpointStorageMode::Self_
                && self.engine.nested_repo_policy() == NestedRepoPolicy::Flatten
            {
                return Ok(record);
            }
            match self.engine.slice_commit(root_id, slice_ref).await {
                Ok(Some(_)) => return Ok(record),
                Ok(None) => {
                    // The slice was reclaimed (retention) or the shadow repo was
                    // rebuilt; fall through and capture again.
                    self.captures
                        .lock()
                        .unwrap_or_else(PoisonError::into_inner)
                        .remove(&key);
                }
                Err(error) => return Err(capture_failure(error)),
            }
        }
        let outcome = self
            .engine
            .capture_for_root(workspace_id, root_id, run_id, actor, call_id, abnormal)
            .await
            .map_err(capture_failure)?;
        if outcome.slice_ref.is_some() {
            info!(
                workspace_id,
                root_id,
                run_id,
                slice_ref = outcome.slice_ref.as_deref().unwrap_or(""),
                changed = outcome.changed_files.len(),
                state = %outcome.state,
                "run checkpoint slice captured"
            );
            self.captures
                .lock()
                .unwrap_or_else(PoisonError::into_inner)
                .insert(key, outcome.clone());
            if self.auto_gc {
                self.best_effort_gc(workspace_id).await;
            }
        } else {
            info!(
                workspace_id,
                root_id,
                run_id,
                predecessor = outcome.predecessor.as_deref().unwrap_or("none"),
                "run checkpoint capture found no change"
            );
        }
        Ok(outcome)
    }

    /// On-demand nested-repo discovery: delegates to the engine's read-only probe
    /// (throwaway shadow + `git status` + bare readdir + five-kind classification).
    /// The TTL cache lives CP-side; this facade stays stateless so a cold probe is
    /// always fresh.
    pub async fn detect_nested_repos(
        &self,
        workspace_id: &str,
    ) -> crate::checkpoint::Result<Vec<crate::nested_repo_kind::NestedRepoItem>> {
        self.engine.detect_nested_repos(workspace_id).await
    }

    /// Classify-only mode for the warm path: explicit paths, no staging.
    pub fn classify_nested_repos(
        &self,
        workspace_id: &str,
        paths: &[String],
    ) -> crate::checkpoint::Result<Vec<crate::nested_repo_kind::NestedRepoItem>> {
        self.engine.classify_nested_repos(workspace_id, paths)
    }

    /// Retention sweep (slice model). Counts slices; abnormal
    /// slices participate exactly like normal ones.
    pub async fn gc(&self, workspace_id: &str) -> Result<GcOutcome, GcFailure> {
        validate_workspace_id(workspace_id).map_err(|error| GcFailure::Validation {
            detail: error.to_string(),
        })?;
        if !self.gc_enabled {
            return Err(GcFailure::Disabled {
                detail: "checkpoint GC is disabled by XIHE_CHECKPOINT_GC=off".into(),
            });
        }
        // Self mode sweeps the store (blob + stale stat-cache) and never spawns
        // git. Store GC never deletes slices, so the counts keep their slice
        // meaning; blob sweep numbers live in `lastGc`.
        if self.engine.checkpoint_storage() == CheckpointStorageMode::Self_ {
            return self.store_gc_sweep(workspace_id);
        }
        let report = self
            .engine
            .retention_gc(workspace_id, self.max_slices, self.ttl_days)
            .await
            .map_err(|error| GcFailure::Unavailable {
                reason: engine_reason(&error),
                detail: error.to_string(),
            })?;
        let diagnostics = LastGcDiagnostics {
            at_ms: now_ms(),
            dry_run: false,
            candidates: report.kept,
            candidate_bytes: 0,
            deleted: report.deleted_slices.len(),
            bytes_freed: 0,
            journal: None,
        };
        *self.last_gc.lock().unwrap_or_else(PoisonError::into_inner) = Some(diagnostics);
        Ok(GcOutcome {
            counts: GcCounts {
                deleted: report.deleted_slices.len(),
                kept: report.kept,
            },
        })
    }

    /// Explicit cleanup: remove every declared
    /// root's shadow repository and store sidecars for one workspace. A capture
    /// or restore in progress rejects the cleanup (409 busy, no queueing).
    /// CP-side projection invalidation, the user confirmation flow and the UI
    /// entry live outside Runtime.
    pub async fn cleanup(
        &self,
        workspace_id: &str,
        root_ids: &[String],
    ) -> Result<CleanupOutcome, CleanupFailure> {
        validate_workspace_id(workspace_id).map_err(|error| CleanupFailure::Validation {
            detail: error.to_string(),
        })?;
        let outcome = self
            .engine
            .cleanup_workspace(workspace_id, root_ids)
            .await
            .map_err(|error| match error {
                CheckpointError::InvalidIdentifier { .. } => CleanupFailure::Validation {
                    detail: error.to_string(),
                },
                CheckpointError::CleanupBusy(_) => CleanupFailure::Busy,
                other => CleanupFailure::Unavailable {
                    reason: engine_reason(&other),
                    detail: other.to_string(),
                },
            })?;
        // The workspace's slices are gone: drop the in-memory idempotency records.
        let prefix = format!("{workspace_id}/");
        self.captures
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .retain(|key, _| !key.starts_with(&prefix));
        Ok(outcome)
    }
}
