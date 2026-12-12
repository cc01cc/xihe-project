use super::*;

impl ShadowGit {
    pub(crate) async fn git_fed_capture(
        &self,
        context: &DualWriteContext<'_>,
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

    #[allow(clippy::needless_update)]
    pub(crate) async fn dual_write_store(
        &self,
        context: DualWriteContext<'_>,
    ) -> Result<Option<CaptureResult>> {
        let workspace_id = context.workspace_id;
        let root_id = context.root_id;
        let run_id = context.run_id;
        let actor = context.actor;
        let work_tree = context.work_tree;
        let git_ms = context.git_ms;
        let is_self = self.checkpoint_storage == CheckpointStorageMode::Self_;
        if !matches!(
            self.checkpoint_storage,
            CheckpointStorageMode::Dual | CheckpointStorageMode::Self_
        ) {
            return Ok(None);
        }
        let Some(store) = self.store.clone() else {
            self.store_failures.fetch_add(1, Ordering::SeqCst);
            warn!(
                workspace_id,
                root_id,
                run_id,
                store_error = "store_not_configured",
                "checkpoint dual-write skipped"
            );
            if is_self {
                return Err(CheckpointError::StoreCaptureFailed {
                    detail: "self mode requires a configured checkpoint store".into(),
                });
            }
            return Ok(None);
        };
        let store_for_check = store.clone();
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
        match outcome {
            Ok(result) => {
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
                    "checkpoint dual-write completed"
                );
                let record = DualPendingRecord {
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
                if let Err(error) = audit::write_pending(&store_for_check, &record) {
                    self.store_failures.fetch_add(1, Ordering::SeqCst);
                    warn!(
                        workspace_id,
                        root_id,
                        run_id,
                        %error,
                        "checkpoint dual-write pending audit record failed"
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
                    if let Err(error) = refs::write_ref(&store_for_check, &ref_record) {
                        self.store_failures.fetch_add(1, Ordering::SeqCst);
                        warn!(
                            workspace_id,
                            root_id,
                            run_id,
                            %error,
                            "checkpoint ref sidecar write failed; store slice is unmapped"
                        );
                        if is_self {
                            return Err(CheckpointError::StoreCaptureFailed {
                                detail: format!(
                                    "store slice {} written but refs sidecar failed: {error}",
                                    result.slice_id
                                ),
                            });
                        }
                    }
                }
                Ok(Some(result))
            }
            Err(error) => {
                self.store_failures.fetch_add(1, Ordering::SeqCst);
                warn!(
                    workspace_id,
                    root_id,
                    run_id,
                    git_ms,
                    store_ms,
                    store_error = "capture_failed",
                    "checkpoint dual-write failed; git slice remains authoritative"
                );
                debug!(%error, "checkpoint dual-write error detail");
                if is_self {
                    return Err(CheckpointError::StoreCaptureFailed {
                        detail: error.to_string(),
                    });
                }
                Ok(None)
            }
        }
    }

    #[allow(dead_code)]
    pub(crate) async fn check_store_git_consistency(
        &self,
        context: &DualWriteContext<'_>,
        store: &Store,
        result: &CaptureResult,
    ) {
        let workspace_id = context.workspace_id;
        let root_id = context.root_id;
        let run_id = context.run_id;
        let git_tree = context.git_tree;
        let env = context.env;
        let manifest_path = store.manifest_path(&result.manifest_id);
        let store_manifest = match std::fs::read(&manifest_path)
            .ok()
            .map(|bytes| Manifest::parse(&bytes))
        {
            Some(Ok(manifest)) => manifest,
            _ => {
                warn!(
                    workspace_id,
                    root_id,
                    run_id,
                    kind = "path_set",
                    path = "<manifest>",
                    expected = "readable store manifest",
                    actual = "unreadable",
                    "store-git-mismatch"
                );
                return;
            }
        };
        let output = match self
            .run_git_checked(
                &["ls-tree", "-r", "-l", "-z", git_tree],
                env,
                None,
                self.call_timeout,
            )
            .await
        {
            Ok(output) => output,
            Err(error) => {
                debug!(%error, "store-git consistency check skipped: ls-tree failed");
                return;
            }
        };
        let mut git_entries: HashMap<String, (String, u64)> = HashMap::new();
        for record in output.split(|byte| *byte == 0) {
            if record.is_empty() {
                continue;
            }
            let Some(tab) = record.iter().position(|byte| *byte == b'\t') else {
                continue;
            };
            let header = String::from_utf8_lossy(&record[..tab]);
            let path = String::from_utf8_lossy(&record[tab + 1..]).replace('\\', "/");
            let mut fields = header.split_whitespace();
            let mode = fields.next().unwrap_or_default();
            let kind = fields.next().unwrap_or_default();
            let _oid = fields.next();
            let size = fields.next().unwrap_or("-");
            if kind != "blob" {
                continue;
            }
            if result.nested_roots.contains(&path) {
                continue;
            }
            let Ok(size) = size.parse::<u64>() else {
                continue;
            };
            git_entries.insert(path, (mode.to_owned(), size));
        }

        if git_entries.len() != store_manifest.entries.len() {
            let path = git_entries
                .keys()
                .find(|path| {
                    !store_manifest
                        .entries
                        .iter()
                        .any(|entry| entry.path == **path)
                })
                .cloned()
                .unwrap_or_else(|| "<set>".to_owned());
            warn!(
                workspace_id,
                root_id,
                run_id,
                kind = "count",
                path = %path,
                expected = git_entries.len(),
                actual = store_manifest.entries.len(),
                "store-git-mismatch"
            );
        }

        for entry in &store_manifest.entries {
            let expected_mode = match entry.mode {
                FileMode::Regular => "100644",
                FileMode::Executable => "100755",
                FileMode::Symlink => "120000",
            };
            match git_entries.get(&entry.path) {
                Some((mode, size)) => {
                    if mode != expected_mode {
                        warn!(
                            workspace_id,
                            root_id,
                            run_id,
                            kind = "path_set",
                            path = %entry.path,
                            expected = expected_mode,
                            actual = %mode,
                            "store-git-mismatch"
                        );
                    }
                    if *size != entry.size {
                        warn!(
                            workspace_id,
                            root_id,
                            run_id,
                            kind = "size",
                            path = %entry.path,
                            expected = *size,
                            actual = entry.size,
                            "store-git-mismatch"
                        );
                    }
                }
                None => warn!(
                    workspace_id,
                    root_id,
                    run_id,
                    kind = "path_set",
                    path = %entry.path,
                    expected = "present in git tree",
                    actual = "missing",
                    "store-git-mismatch"
                ),
            }
        }
        for path in git_entries.keys() {
            if !store_manifest
                .entries
                .iter()
                .any(|entry| entry.path == *path)
            {
                warn!(
                    workspace_id,
                    root_id,
                    run_id,
                    kind = "path_set",
                    path = %path,
                    expected = "present in store manifest",
                    actual = "missing",
                    "store-git-mismatch"
                );
            }
        }
    }
}
