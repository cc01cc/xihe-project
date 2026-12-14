use super::*;

impl ShadowGit {
    pub(crate) async fn git_fed_capture(
        &self,
        context: &StoreMirrorContext<'_>,
    ) -> Result<CaptureResult> {
        let (entries, nested_roots) = self.git_fed_entries(context).await?;
        let changed = match context.changed_paths {
            Some(paths) => paths.clone(),
            None => {
                self.git_changed_paths(
                    context.env,
                    context.previous_tree,
                    context.git_tree,
                    &entries,
                )
                .await?
            }
        };
        let mut changed_blobs = HashMap::new();
        for entry in &entries {
            if changed.contains(&entry.path) {
                changed_blobs.insert(
                    entry.path.clone(),
                    self.read_git_blob(context.env, context.git_tree, &entry.path)
                        .await?,
                );
            }
        }
        let Some(store) = self.store.clone() else {
            return Err(CheckpointError::Io(std::io::Error::other(
                "store disappeared during git-fed capture",
            )));
        };
        let root_id = context.root_id.to_owned();
        let run_id = context.run_id.to_owned();
        let actor = context.actor.to_owned();
        tokio::task::spawn_blocking(move || {
            capture_from_git_entries(
                &store,
                &root_id,
                Some(&run_id),
                Some(&actor),
                &entries,
                &changed_blobs,
                nested_roots,
            )
        })
        .await
        .map_err(|error| {
            CheckpointError::Io(std::io::Error::other(format!(
                "git-fed store task failed: {error}"
            )))
        })?
        .map_err(|error| CheckpointError::Io(std::io::Error::other(error.to_string())))
    }

    /// Store mirror for the git-primary combinations of `self` mode: under the
    /// `Opaque`/`Reject` nested-repo policies the shadow capture stays the only
    /// path that can reproduce a gitlink or refuse a nested repository, so the
    /// store is written afterwards from the git slice. `self` is the primary
    /// path, so a store failure fails the capture instead of silently leaving
    /// git as the only copy.
    #[allow(clippy::needless_update)]
    pub(crate) async fn mirror_store_after_git_capture(
        &self,
        context: StoreMirrorContext<'_>,
    ) -> Result<()> {
        if self.checkpoint_storage != CheckpointStorageMode::Self_ {
            return Ok(());
        }
        let workspace_id = context.workspace_id;
        let root_id = context.root_id;
        let run_id = context.run_id;
        let actor = context.actor;
        let work_tree = context.work_tree;
        let git_ms = context.git_ms;
        let Some(store) = self.store.clone() else {
            self.store_failures.fetch_add(1, Ordering::SeqCst);
            warn!(
                workspace_id,
                root_id,
                run_id,
                store_error = "store_not_configured",
                "checkpoint store mirror failed"
            );
            return Err(CheckpointError::StoreCaptureFailed {
                detail: "self mode requires a configured checkpoint store".into(),
            });
        };
        let use_git_fed = self.nested_repo_policy == NestedRepoPolicy::Opaque;
        let started = Instant::now();
        let outcome: Result<CaptureResult> = if use_git_fed {
            self.git_fed_capture(&context).await
        } else {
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
            let root_id_owned = root_id.to_owned();
            let run_id_owned = run_id.to_owned();
            let actor_owned = actor.to_owned();
            let work_tree = work_tree.to_path_buf();
            let store_for_walk = store.clone();
            tokio::task::spawn_blocking(move || {
                capture_root_with_options(
                    &store_for_walk,
                    &work_tree,
                    &root_id_owned,
                    Some(&run_id_owned),
                    Some(&actor_owned),
                    &options,
                )
            })
            .await
            .map_err(|error| {
                CheckpointError::Io(std::io::Error::other(format!(
                    "store capture task failed: {error}"
                )))
            })
            .and_then(|result| {
                result
                    .map_err(|error| CheckpointError::Io(std::io::Error::other(error.to_string())))
            })
        };
        let store_ms = started.elapsed().as_millis() as u64;
        let result = match outcome {
            Ok(result) => result,
            Err(error) => {
                self.store_failures.fetch_add(1, Ordering::SeqCst);
                warn!(
                    workspace_id,
                    root_id,
                    run_id,
                    git_ms,
                    store_ms,
                    store_error = "capture_failed",
                    "checkpoint store mirror failed; self capture fails"
                );
                debug!(%error, "checkpoint store mirror error detail");
                return Err(CheckpointError::StoreCaptureFailed {
                    detail: error.to_string(),
                });
            }
        };
        info!(
            workspace_id,
            root_id,
            run_id,
            git_ms,
            store_ms,
            store_slice = %result.slice_id,
            store_entries = result.entry_count,
            blobs_new = result.blobs_new,
            blobs_dedup = result.blobs_dedup,
            phase_walk_ms = result.walk_ms,
            phase_blob_ms = result.blob_write_ms,
            phase_manifest_ms = result.manifest_ms,
            phase_slice_ms = result.slice_write_ms,
            phase_cache_read_ms = result.cache_read_ms,
            phase_cache_write_ms = result.cache_write_ms,
            phase_lock_ms = result.lock_ms,
            phase_entries_ms = result.entries_ms,
            phase_nested_scan_ms = result.nested_scan_ms,
            phase_tail_read_ms = result.tail_read_ms,
            cache_hits = result.cache_hits,
            hashed_files = result.hashed_files,
            store_error = "none",
            "checkpoint store mirror completed"
        );
        let record = PendingRecord {
            v: 1,
            root_id: root_id.to_owned(),
            run_id: run_id.to_owned(),
            git_ref: context.git_ref.map(str::to_owned),
            git_tree: context.git_tree.to_owned(),
            store_slice_id: result.slice_id.clone(),
            store_manifest_id: result.manifest_id.clone(),
            created_at_ms: SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .map(|duration| duration.as_millis() as u64)
                .unwrap_or(0),
        };
        if let Err(error) = audit::write_pending(&store, &record) {
            self.store_failures.fetch_add(1, Ordering::SeqCst);
            warn!(
                workspace_id,
                root_id,
                run_id,
                %error,
                "checkpoint store mirror pending audit record failed"
            );
        }
        if let Some(git_ref) = context.git_ref {
            let ref_record = RefRecord {
                v: 1,
                root_id: root_id.to_owned(),
                git_ref: git_ref.to_owned(),
                git_tree: context.git_tree.to_owned(),
                store_slice_id: result.slice_id.clone(),
                store_manifest_id: result.manifest_id.clone(),
                source: "capture".into(),
                created_at_ms: record.created_at_ms,
            };
            if let Err(error) = refs::write_ref(&store, &ref_record) {
                self.store_failures.fetch_add(1, Ordering::SeqCst);
                warn!(
                    workspace_id,
                    root_id,
                    run_id,
                    %error,
                    "checkpoint ref sidecar write failed; store slice is unmapped"
                );
                return Err(CheckpointError::StoreCaptureFailed {
                    detail: format!(
                        "store slice {} written but refs sidecar failed: {error}",
                        result.slice_id
                    ),
                });
            }
        }
        Ok(())
    }
}
