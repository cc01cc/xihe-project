use super::*;

impl ShadowGit {
    /// Self-mode store-first capture. The store write is
    /// authoritative; the shadow backup runs afterwards and its failure is
    /// visible (WARN + `shadowBackupFailures`) but never blocks the result.
    #[allow(clippy::needless_update)]
    pub(crate) async fn capture_self_store_path(
        &self,
        workspace_id: &str,
        root_id: &str,
        run_id: &str,
        actor: &str,
        call_id: &str,
        abnormal: bool,
    ) -> Result<CaptureOutcome> {
        let state = if abnormal {
            "abnormal-captured"
        } else {
            "captured"
        };
        let work_tree = self.work_tree_for_root(root_id)?;
        let store = match &self.store {
            Some(store) => store.clone(),
            None => {
                return Err(
                    self.store_capture_failure("self mode requires a configured checkpoint store")
                );
            }
        };

        // Previous store tail: predecessor + changed-set baseline.
        let prev_tail = tail_slice(&store, root_id)
            .map_err(|error| self.store_capture_failure(format!("store tail read: {error}")))?;
        let prev_manifest =
            match &prev_tail {
                Some(tail) => Some(read_tail_manifest(&store, tail).map_err(|error| {
                    self.store_capture_failure(format!("tail manifest: {error}"))
                })?),
                None => None,
            };
        let tail_slice_id = prev_tail.as_ref().map(|tail| tail.id.clone());
        let sidecar = match &tail_slice_id {
            Some(tail_id) => refs::list_refs(&store, root_id).ok().and_then(|rows| {
                rows.into_iter()
                    .find(|(_, record)| record.store_slice_id == *tail_id)
            }),
            None => None,
        };
        let mut predecessor = sidecar.as_ref().map(|(_, record)| record.git_ref.clone());
        // Recovery path: a previous attempt wrote the pending audit record but
        // failed the refs sidecar; the no-change retry repairs it below.
        let pending_for_tail = if sidecar.is_none() {
            match &tail_slice_id {
                Some(tail_id) => audit::list_pending(&store, Some(root_id), None)
                    .ok()
                    .and_then(|rows| {
                        rows.into_iter()
                            .find(|(_, record)| record.store_slice_id == *tail_id)
                    }),
                None => None,
            }
        } else {
            None
        };

        let declared_roots = self
            .declared_roots(workspace_id)
            .into_iter()
            .map(|(root, _)| root)
            .collect();
        let options = CaptureOptions {
            declared_roots,
            exclude_opaque_nested: false,
            ..CaptureOptions::default()
        };
        let store_for_walk = store.clone();
        let walk_root = work_tree.to_path_buf();
        let walk_root_id = root_id.to_owned();
        let walk_run_id = run_id.to_owned();
        let walk_actor = actor.to_owned();
        let capture = tokio::task::spawn_blocking(move || {
            capture_root_with_options(
                &store_for_walk,
                &walk_root,
                &walk_root_id,
                Some(&walk_run_id),
                Some(&walk_actor),
                &options,
            )
        })
        .await
        .map_err(|error| self.store_capture_failure(format!("store capture task failed: {error}")))
        .and_then(|result| {
            result.map_err(|error| self.store_capture_failure(format!("store capture: {error}")))
        })?;

        if capture.no_change {
            // Repair a missing sidecar from the pending audit record so a
            // failed sidecar write can be retried (mirrors the git-fed mirror path).
            if sidecar.is_none()
                && let Some((_, pending)) = &pending_for_tail
                && let Some(git_ref) = pending.git_ref.clone()
            {
                let record = RefRecord {
                    v: 1,
                    root_id: root_id.to_owned(),
                    git_ref: git_ref.clone(),
                    git_tree: pending.git_tree.clone(),
                    store_slice_id: capture.slice_id.clone(),
                    store_manifest_id: capture.manifest_id.clone(),
                    source: "capture".into(),
                    created_at_ms: pending.created_at_ms,
                };
                if let Err(error) = refs::write_ref(&store, &record) {
                    return Err(self.store_capture_failure(format!(
                        "store slice {} written but refs sidecar repair failed: {error}",
                        capture.slice_id
                    )));
                }
                predecessor = Some(git_ref);
            }
            return Ok(CaptureOutcome {
                run_id: run_id.to_owned(),
                root_id: root_id.to_owned(),
                no_change: true,
                slice_ref: None,
                commit: None,
                captured_at: None,
                state: state.to_owned(),
                changed_files: Vec::new(),
                opaque_nested_repos: Vec::new(),
                // The self-store path has no gitlink staging in v1,
                // so discovery reports empty (the git path stays the fact source).
                nested_repos: Vec::new(),
                predecessor,
            });
        }

        // Canonical store slice ref: `<epoch>-<sha256(sliceId)[..40]>` keeps the
        // frozen `refs/xihe/slices/<epoch>-<40hex>` leaf contract so every git
        // and CP parser still accepts it, without depending on a git commit.
        let epoch_ms: i64 = capture
            .slice_id
            .split('-')
            .next()
            .and_then(|value| value.parse::<i64>().ok())
            .unwrap_or_else(wall_clock_ms);
        let hash_hex = crate::checkpoint_store::sha256_hex_bytes(capture.slice_id.as_bytes());
        let slice_ref = format!("{SLICE_REF_PREFIX}{epoch_ms}-{}", &hash_hex[..40]);
        let captured_at = rfc3339_ms(epoch_ms);

        // Changed set from the store manifest diff (no git diff involved).
        let new_manifest_bytes = std::fs::read(store.manifest_path(&capture.manifest_id))
            .map_err(|error| self.store_capture_failure(format!("manifest read: {error}")))?;
        let new_manifest = Manifest::parse_verified(&new_manifest_bytes, &capture.manifest_id)
            .map_err(|error| self.store_capture_failure(format!("manifest parse: {error}")))?;
        let changed_files = match &prev_manifest {
            Some(prev) => {
                let diff = prev.diff(&new_manifest);
                let mut rows: Vec<(&str, String)> = diff
                    .modified
                    .into_iter()
                    .map(|path| ("M", path))
                    .chain(diff.added.into_iter().map(|path| ("A", path)))
                    .chain(diff.removed.into_iter().map(|path| ("D", path)))
                    .collect();
                rows.sort_by(|left, right| left.1.cmp(&right.1));
                rows.into_iter()
                    .map(|(status, path)| ChangedFile {
                        status: status.to_owned(),
                        path,
                        old_path: None,
                    })
                    .collect()
            }
            None => Vec::new(),
        };

        // Pending audit record first: it is the preflight backfill source if
        // the sidecar write fails or the process dies before it.
        let created_at_ms = wall_clock_ms().max(0) as u64;
        let pending = PendingRecord {
            v: 1,
            root_id: root_id.to_owned(),
            run_id: run_id.to_owned(),
            git_ref: Some(slice_ref.clone()),
            git_tree: String::new(),
            store_slice_id: capture.slice_id.clone(),
            store_manifest_id: capture.manifest_id.clone(),
            created_at_ms,
        };
        if let Err(error) = audit::write_pending(&store, &pending) {
            self.store_failures.fetch_add(1, Ordering::SeqCst);
            warn!(
                workspace_id,
                root_id,
                run_id,
                %error,
                "checkpoint self capture pending audit record failed"
            );
        }

        // Best-effort shadow backup AFTER the authoritative store write.
        let backup = self
            .capture_git_path_for_root(
                workspace_id,
                root_id,
                run_id,
                actor,
                call_id,
                abnormal,
                Some(slice_ref.as_str()),
                Instant::now(),
            )
            .await;
        let (backup_commit, backup_tree) = match backup {
            Ok(git) => (git.ref_target_commit, Some(git.tree)),
            Err(error) => {
                self.shadow_backup_failures.fetch_add(1, Ordering::SeqCst);
                warn!(
                    workspace_id,
                    root_id,
                    run_id,
                    %error,
                    "checkpoint self capture: shadow backup skipped; store slice remains authoritative"
                );
                (None, None)
            }
        };

        // Sidecar mapping is required in self mode (hard fail, visible count).
        let ref_record = RefRecord {
            v: 1,
            root_id: root_id.to_owned(),
            git_ref: slice_ref.clone(),
            git_tree: backup_tree.unwrap_or_default(),
            store_slice_id: capture.slice_id.clone(),
            store_manifest_id: capture.manifest_id.clone(),
            source: "capture".into(),
            created_at_ms,
        };
        if let Err(error) = refs::write_ref(&store, &ref_record) {
            return Err(self.store_capture_failure(format!(
                "store slice {} written but refs sidecar failed: {error}",
                capture.slice_id
            )));
        }

        info!(
            workspace_id,
            root_id,
            run_id,
            slice_ref = %slice_ref,
            changed = changed_files.len(),
            state,
            store_slice = %capture.slice_id,
            store_entries = capture.entry_count,
            backup = backup_commit.is_some(),
            "checkpoint store slice captured (self primary path)"
        );
        Ok(CaptureOutcome {
            run_id: run_id.to_owned(),
            root_id: root_id.to_owned(),
            no_change: false,
            slice_ref: Some(slice_ref),
            commit: backup_commit,
            captured_at: Some(captured_at),
            state: state.to_owned(),
            changed_files,
            opaque_nested_repos: Vec::new(),
            // The self-store path has no gitlink staging in v1, so discovery is
            // empty here; the git path stays the fact source.
            nested_repos: Vec::new(),
            predecessor,
        })
    }
}
