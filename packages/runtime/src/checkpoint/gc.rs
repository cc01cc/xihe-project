//! Slice reads, retention GC, workspace locks and workspace cleanup.
//!
//! task-1263: moved verbatim out of `checkpoint.rs` (pure split, no behaviour change).

use super::*;
use crate::checkpoint_store::store::root_id_dir;
use std::fs;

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

    /// Explicit cleanup (frozen plan B): delete every declared root's shadow
    /// repository plus its store sidecars (`slices`, `index/refs`,
    /// `index/stat`). Manifests and blobs stay for the existing store GC.
    ///
    /// All locks are acquired before the first deletion, ordered by root id:
    /// one workspace restore lock, then each root's capture lock, then the
    /// store's cross-process per-root lease. Any busy lock rejects the whole
    /// request (`CHECKPOINT_BUSY`) instead of deleting a subset. A missing
    /// artifact is idempotent, and the next capture bootstraps a fresh shadow.
    pub async fn cleanup_workspace(
        &self,
        workspace_id: &str,
        root_ids: &[String],
    ) -> Result<CleanupOutcome> {
        validate_workspace_id(workspace_id)?;
        let mut roots: Vec<String> = if root_ids.is_empty() {
            vec![workspace_id.to_string()]
        } else {
            root_ids
                .iter()
                .filter(|root| !root.trim().is_empty())
                .cloned()
                .collect()
        };
        if roots.is_empty() {
            roots.push(workspace_id.to_string());
        }
        roots.sort_unstable();
        roots.dedup();
        for root in &roots {
            validate_workspace_id(root)?;
        }

        let Some(_restore_guard) = self.try_lock_restore(workspace_id) else {
            return Err(CheckpointError::CleanupBusy(workspace_id.to_string()));
        };
        let mut capture_guards = Vec::with_capacity(roots.len());
        for root in &roots {
            let Some(guard) = self.try_lock_capture(root) else {
                return Err(CheckpointError::CleanupBusy(root.clone()));
            };
            capture_guards.push(guard);
        }
        let mut store_locks = Vec::new();
        if let Some(store) = self.store.as_ref() {
            for root in &roots {
                match store.lock_root(root) {
                    Ok(lock) => store_locks.push(lock),
                    Err(StoreError::Busy { .. }) => {
                        return Err(CheckpointError::CleanupBusy(root.clone()));
                    }
                    Err(error) => {
                        return Err(CheckpointError::StoreFailure {
                            reason: "STORE_CLEANUP_LOCK".to_string(),
                            detail: error.to_string(),
                        });
                    }
                }
            }
        }

        let mut removed = false;
        let mut bytes_freed = 0u64;
        for root in &roots {
            let mut paths = vec![self.shadow_git_dir(root)?];
            if let Some(store) = self.store.as_ref() {
                let root_dir = root_id_dir(root);
                paths.push(store.root().join("slices").join(&root_dir));
                paths.push(store.root().join("index").join("refs").join(&root_dir));
                paths.push(
                    store
                        .root()
                        .join("index")
                        .join("stat")
                        .join(format!("{root_dir}.json")),
                );
            }
            for path in paths {
                let (found, bytes) = remove_path_with_bytes(&path)?;
                removed |= found;
                bytes_freed = bytes_freed.saturating_add(bytes);
            }
        }
        info!(
            workspace_id,
            roots = roots.len(),
            removed,
            bytes_freed,
            "shadow/store checkpoint artifacts cleaned"
        );
        Ok(CleanupOutcome {
            removed,
            bytes_freed,
        })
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

/// Recursively count bytes without following symlinks.
fn path_bytes(path: &Path) -> u64 {
    let metadata = match fs::symlink_metadata(path) {
        Ok(metadata) => metadata,
        Err(_) => return 0,
    };
    if metadata.file_type().is_dir() {
        let mut total = 0u64;
        if let Ok(entries) = fs::read_dir(path) {
            for entry in entries.flatten() {
                total = total.saturating_add(path_bytes(&entry.path()));
            }
        }
        total
    } else {
        metadata.len()
    }
}

/// Remove one file/directory tree (never following symlinks), returning whether
/// it existed and how many bytes it occupied.
fn remove_path_with_bytes(path: &Path) -> Result<(bool, u64)> {
    let metadata = match fs::symlink_metadata(path) {
        Ok(metadata) => metadata,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok((false, 0)),
        Err(error) => return Err(CheckpointError::Io(error)),
    };
    let bytes = path_bytes(path);
    if metadata.file_type().is_dir() {
        fs::remove_dir_all(path)?;
    } else {
        fs::remove_file(path)?;
    }
    Ok((true, bytes))
}
