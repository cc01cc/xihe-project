//! Slice reads, retention GC, workspace locks and workspace cleanup.
//!
//! task-1263: moved verbatim out of `checkpoint.rs` (pure split, no behaviour change).

use super::*;

impl ShadowGit {
    /// Resolve a slice ref to its commit; `None` when the ref does not exist.
    pub async fn slice_commit(
        &self,
        workspace_id: &str,
        slice_ref: &str,
    ) -> Result<Option<String>> {
        let shadow = self.shadow_git_dir(workspace_id)?;
        let work_tree = self.work_tree(workspace_id)?;
        if !shadow.is_dir() {
            return Ok(None);
        }
        self.require_git().await?;
        if parse_slice_ref(slice_ref).is_none() {
            return Ok(None);
        }
        let env = self.isolated_env(&shadow, &work_tree, None);
        self.rev_parse(&env, slice_ref).await
    }

    /// The lexicographically newest slice ref (chain tail), if any.
    pub(crate) async fn slice_tail(&self, env: &[(String, String)]) -> Result<Option<SliceRef>> {
        let rows = self.list_slices(env).await?;
        Ok(rows
            .into_iter()
            .max_by(|left, right| left.name.cmp(&right.name)))
    }

    pub(super) async fn list_slices(&self, env: &[(String, String)]) -> Result<Vec<SliceRef>> {
        let stdout = self
            .run_git_checked(
                &["for-each-ref", "--format=%(refname)", SLICE_REF_PREFIX],
                env,
                None,
                self.call_timeout,
            )
            .await?;
        Ok(parse_slice_refs(&stdout))
    }

    pub(crate) async fn tree_of(&self, env: &[(String, String)], commit: &str) -> Result<String> {
        let expression = format!("{commit}^{{tree}}");
        self.rev_parse(env, &expression)
            .await?
            .ok_or_else(|| CheckpointError::GitCommand {
                command: "rev-parse".to_string(),
                detail: format!("slice commit {commit} has no resolvable tree"),
            })
    }

    /// Retention (decision #10, slice model): delete slices oldest-first beyond
    /// `max_slices` or older than `ttl_days`, then `reflog expire` + `gc --prune=now`.
    ///
    /// Slice age is parsed out of the ref leaf (`<epochMs>-<hash>`), so abnormal
    /// slices participate exactly like normal ones. Slices with identical
    /// timestamps are ordered by ref name so oldest-first deletion stays
    /// deterministic.
    pub async fn retention_gc(
        &self,
        workspace_id: &str,
        max_slices: usize,
        ttl_days: u64,
    ) -> Result<RetentionReport> {
        let shadow = self.shadow_git_dir(workspace_id)?;
        let work_tree = self.work_tree(workspace_id)?;
        let _guard = self.lock_workspace(workspace_id).await;
        self.require_git().await?;
        let mut report = RetentionReport::default();
        if !shadow.is_dir() {
            return Ok(report);
        }
        // A restore owns the workspace only for its execution; retention never
        // queues behind it (and never prunes the slice it is restoring from).
        let Some(_restore_guard) = self.try_lock_restore(workspace_id) else {
            debug!(
                workspace_id,
                "checkpoint retention skipped: a restore currently owns the workspace"
            );
            return Ok(report);
        };
        let env = self.isolated_env(&shadow, &work_tree, None);
        let mut slices = self.list_slices(&env).await?;
        slices.sort_by(|left, right| {
            left.epoch_ms
                .cmp(&right.epoch_ms)
                .then_with(|| left.name.cmp(&right.name))
        });

        let now = wall_clock_ms();
        let ttl_ms = i64::try_from(ttl_days.saturating_mul(86_400_000)).unwrap_or(i64::MAX);
        let expired_before = now.saturating_sub(ttl_ms);
        let excess = slices.len().saturating_sub(max_slices);
        for (index, row) in slices.iter().enumerate() {
            if index < excess || row.epoch_ms <= expired_before {
                report.deleted_slices.push(row.name.clone());
            } else {
                report.kept += 1;
            }
        }

        for name in &report.deleted_slices {
            self.run_git_checked(&["update-ref", "-d", name], &env, None, self.call_timeout)
                .await?;
        }
        if !report.deleted_slices.is_empty() {
            self.run_git_checked(
                &["reflog", "expire", "--expire=now", "--all"],
                &env,
                None,
                self.call_timeout,
            )
            .await?;
            self.run_git_checked(
                &["gc", "--prune=now", "--quiet"],
                &env,
                None,
                self.call_timeout,
            )
            .await?;
            report.gc_ran = true;
        }
        info!(
            workspace_id,
            deleted = report.deleted_slices.len(),
            kept = report.kept,
            "shadow checkpoint retention completed"
        );
        Ok(report)
    }

    /// Short capture lock: blocks concurrent captures of the same workspace for
    /// the duration of the scan + ref write, then releases.
    pub async fn lock_capture(&self, workspace_id: &str) -> LockGuard {
        let guard = self.workspace_lock(workspace_id).lock_owned().await;
        self.active_capture_locks.fetch_add(1, Ordering::SeqCst);
        LockGuard {
            _guard: guard,
            counter: self.active_capture_locks.clone(),
        }
    }

    /// Fail-fast restore lock: `None` means another restore currently owns the
    /// workspace (the caller reports `CHECKPOINT_RESTORE_LOCKED`; no queueing).
    pub fn try_lock_restore(&self, workspace_id: &str) -> Option<LockGuard> {
        let guard = self
            .workspace_lock(&restore_lock_key(workspace_id))
            .try_lock_owned()
            .ok()?;
        self.active_restore_locks.fetch_add(1, Ordering::SeqCst);
        Some(LockGuard {
            _guard: guard,
            counter: self.active_restore_locks.clone(),
        })
    }

    /// Fail-fast capture lock (used by cleanup): `None` means a capture
    /// currently owns the workspace.
    pub fn try_lock_capture(&self, workspace_id: &str) -> Option<LockGuard> {
        let guard = self.workspace_lock(workspace_id).try_lock_owned().ok()?;
        self.active_capture_locks.fetch_add(1, Ordering::SeqCst);
        Some(LockGuard {
            _guard: guard,
            counter: self.active_capture_locks.clone(),
        })
    }

    pub fn active_capture_locks(&self) -> usize {
        self.active_capture_locks.load(Ordering::SeqCst)
    }

    pub fn active_restore_locks(&self) -> usize {
        self.active_restore_locks.load(Ordering::SeqCst)
    }

    /// Explicit cleanup (frozen plan B): delete the whole shadow repository of
    /// one workspace. Serialized against capture and restore with fail-fast
    /// locks (a busy workspace is rejected, never queued). Idempotent: a missing
    /// shadow repo reports `removed=false`, and the next capture bootstraps a
    /// fresh repository through the normal path.
    pub async fn cleanup_workspace(&self, workspace_id: &str) -> Result<CleanupOutcome> {
        let shadow = self.shadow_git_dir(workspace_id)?;
        let Some(_capture_guard) = self.try_lock_capture(workspace_id) else {
            return Err(CheckpointError::CleanupBusy(workspace_id.to_string()));
        };
        let Some(_restore_guard) = self.try_lock_restore(workspace_id) else {
            return Err(CheckpointError::CleanupBusy(workspace_id.to_string()));
        };
        let removed = match tokio::fs::remove_dir_all(&shadow).await {
            Ok(()) => true,
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => false,
            Err(error) => return Err(CheckpointError::Io(error)),
        };
        info!(
            workspace_id,
            removed, "shadow checkpoint repository cleaned"
        );
        Ok(CleanupOutcome { removed })
    }

    /// Per-workspace serialization seam for engine operations that are not
    /// captures (retention sweep).
    pub(crate) async fn lock_workspace(
        &self,
        workspace_id: &str,
    ) -> tokio::sync::OwnedMutexGuard<()> {
        self.workspace_lock(workspace_id).lock_owned().await
    }

    fn workspace_lock(&self, workspace_id: &str) -> Arc<tokio::sync::Mutex<()>> {
        let mut locks = self.locks.lock().unwrap_or_else(PoisonError::into_inner);
        if locks.len() > LOCK_MAP_PRUNE_THRESHOLD {
            locks.retain(|_, value| Arc::strong_count(value) > 1);
        }
        locks
            .entry(workspace_id.to_string())
            .or_insert_with(|| Arc::new(tokio::sync::Mutex::new(())))
            .clone()
    }

    pub(super) async fn require_git(&self) -> Result<()> {
        let capability = self.probe().await;
        if capability.available {
            Ok(())
        } else {
            Err(CheckpointError::GitUnavailable(capability.detail))
        }
    }
}
