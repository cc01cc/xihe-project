//! Per-root capture paths and the shadow-to-store migration tool.
//!
//! task-1263: moved verbatim out of `checkpoint.rs` (pure split, no behaviour change).

use super::*;

impl ShadowGit {
    pub async fn capture_for_root(
        &self,
        workspace_id: &str,
        root_id: &str,
        run_id: &str,
        actor: &str,
        call_id: &str,
        abnormal: bool,
    ) -> Result<CaptureOutcome> {
        let capture_started = Instant::now();
        validate_run_id(run_id)?;
        validate_workspace_id(root_id)?;
        // PLAN-0639 M8: only the primary root and registered declared roots are
        // routable. Without this, a caller-supplied id would be joined under the host
        // root and could capture an unrelated directory.
        if !self.is_routable_root(workspace_id, root_id) {
            return Err(CheckpointError::InvalidIdentifier {
                kind: "rootId",
                value: root_id.to_string(),
                detail: format!("root id {root_id:?} is not a declared root of {workspace_id:?}"),
            });
        }
        let work_tree = self.work_tree_for_root(root_id)?;
        let _guard = self.lock_capture(root_id).await;
        if !work_tree.is_dir() {
            return Err(CheckpointError::WorkspaceMissing(normalize_path_for_git(
                &work_tree,
            )));
        }
        // P3 T2.5 (D53-37): in self mode the store is the primary write path;
        // the shadow becomes a best-effort backup captured after the store
        // succeeds. `Reject` keeps the legacy git path (the hard-limit check
        // lives in stage_workspace), and git/dual modes are unchanged.
        if self.checkpoint_storage == CheckpointStorageMode::Self_
            && self.nested_repo_policy == NestedRepoPolicy::Flatten
        {
            return self
                .capture_self_store_path(workspace_id, root_id, run_id, actor, call_id, abnormal)
                .await;
        }
        self.capture_git_path_for_root(
            workspace_id,
            root_id,
            run_id,
            actor,
            call_id,
            abnormal,
            None,
            capture_started,
        )
        .await
        .map(|git| git.outcome)
    }

    /// The legacy git-path capture (git/dual modes and self-mode backup).
    /// `forced_slice_ref` pins the ref name so a self backup shares the store
    /// slice ref; in that mode the store is never touched again.
    #[allow(clippy::too_many_arguments)]
    async fn capture_git_path_for_root(
        &self,
        workspace_id: &str,
        root_id: &str,
        run_id: &str,
        actor: &str,
        call_id: &str,
        abnormal: bool,
        forced_slice_ref: Option<&str>,
        capture_started: Instant,
    ) -> Result<GitPathCapture> {
        let shadow = self.shadow_git_dir(root_id)?;
        let work_tree = self.work_tree_for_root(root_id)?;
        self.require_git().await?;
        if !work_tree.is_dir() {
            return Err(CheckpointError::WorkspaceMissing(normalize_path_for_git(
                &work_tree,
            )));
        }
        // PLAN-0641 M5 T6.1/T6.2 (B3=(a)): the exclusion table follows the root class —
        // the primary root keeps the frozen noise table, a declared root only the safety class.
        let exclude_profile = ExcludeProfile::for_root(workspace_id, root_id);
        self.ensure_initialized(&shadow, &work_tree, exclude_profile)
            .await?;

        let excluded_prefixes = self.nested_declared_root_prefixes(&work_tree);
        let index = scratch_index_path(&shadow, run_id);
        let excludes = scratch_excludes_path(&shadow, run_id);
        let _scratch = ScratchFiles::new(vec![index.clone(), excludes.clone()]);
        let env = self.isolated_env(&shadow, &work_tree, None);
        let state = if abnormal {
            "abnormal-captured"
        } else {
            "captured"
        };
        let tail = self.slice_tail(&env).await?;
        let (tail_tree, predecessor) = match &tail {
            Some(row) => (
                Some(self.tree_of(&env, &row.commit).await?),
                Some(row.name.clone()),
            ),
            None => (None, None),
        };
        // The temp index starts from the chain tail so the size cap and the
        // exclusion rules only judge genuinely new (untracked) paths: paths the
        // previous slice already indexed stay included even when they grew.
        let (tree, opaque_nested_repos, nested_repos) = self
            .stage_workspace(
                &shadow,
                &work_tree,
                &index,
                &excludes,
                tail_tree.as_deref(),
                exclude_profile,
            )
            .await?;
        self.save_last_index(&shadow, &index).await?;

        if tail_tree.as_deref() == Some(tree.as_str()) {
            // A forced (self-backup) ref must still be published for this
            // capture even though the staged tree equals the shadow tail.
            let ref_target_commit = if let Some(forced) = forced_slice_ref
                && let Some(row) = &tail
            {
                self.update_ref(&env, forced, &row.commit).await?;
                Some(row.commit.clone())
            } else {
                None
            };
            debug!(
                workspace_id,
                root_id,
                run_id,
                predecessor = predecessor.as_deref().unwrap_or("none"),
                excluded_roots = excluded_prefixes.len(),
                "shadow checkpoint capture found no change; no slice written"
            );
            let git_ms = capture_started.elapsed().as_millis() as u64;
            if forced_slice_ref.is_none() {
                self.dual_write_store(DualWriteContext {
                    workspace_id,
                    root_id,
                    run_id,
                    actor,
                    work_tree: &work_tree,
                    git_tree: &tree,
                    previous_tree: tail_tree.as_deref(),
                    changed_paths: None,
                    git_ref: predecessor.as_deref(),
                    env: &env,
                    git_ms,
                })
                .await?;
            }
            return Ok(GitPathCapture {
                outcome: CaptureOutcome {
                    run_id: run_id.to_string(),
                    root_id: root_id.to_string(),
                    no_change: true,
                    slice_ref: None,
                    commit: None,
                    captured_at: None,
                    state: state.to_string(),
                    changed_files: Vec::new(),
                    opaque_nested_repos: Vec::new(),
                    // PLAN-0641 T2.1: discovery still reports what staging found —
                    // a no-change run must warm the same cache as a changed one.
                    nested_repos,
                    predecessor,
                },
                tree,
                ref_target_commit,
            });
        }

        let epoch_ms = wall_clock_ms();
        let message = slice_message(run_id, actor, call_id);
        let commit = self.commit_tree(&env, &tree, None, &message).await?;
        let slice_ref = match forced_slice_ref {
            Some(forced) => forced.to_owned(),
            None => format!("{SLICE_REF_PREFIX}{epoch_ms}-{commit}"),
        };
        self.update_ref(&env, &slice_ref, &commit).await?;
        let changed_files = match &tail_tree {
            Some(tail_tree) => self.changed_files_for(&env, tail_tree, &tree).await?,
            None => Vec::new(),
        };
        info!(
            workspace_id,
            root_id,
            run_id,
            slice_ref = %slice_ref,
            changed = changed_files.len(),
            excluded_roots = excluded_prefixes.len(),
            state,
            "shadow checkpoint slice captured"
        );
        let git_ms = capture_started.elapsed().as_millis() as u64;
        let changed_paths: Option<HashSet<String>> = tail_tree
            .as_ref()
            .map(|_| changed_files.iter().map(|file| file.path.clone()).collect());
        if forced_slice_ref.is_none() {
            self.dual_write_store(DualWriteContext {
                workspace_id,
                root_id,
                run_id,
                actor,
                work_tree: &work_tree,
                git_tree: &tree,
                previous_tree: tail_tree.as_deref(),
                changed_paths: changed_paths.as_ref(),
                git_ref: Some(slice_ref.as_str()),
                env: &env,
                git_ms,
            })
            .await?;
        }
        Ok(GitPathCapture {
            outcome: CaptureOutcome {
                run_id: run_id.to_string(),
                root_id: root_id.to_string(),
                no_change: false,
                slice_ref: Some(slice_ref),
                commit: Some(commit.clone()),
                captured_at: Some(rfc3339_ms(epoch_ms)),
                state: state.to_string(),
                changed_files,
                opaque_nested_repos,
                // PLAN-0641 T2.1: per-capture discovery list (internal wire, F1).
                nested_repos,
                predecessor,
            },
            tree,
            ref_target_commit: Some(commit),
        })
    }

    /// P3 T2.5: self-mode store-first capture. The store write is
    /// authoritative; the shadow backup runs afterwards and its failure is
    /// visible (WARN + `shadowBackupFailures`) but never blocks the result.
    #[allow(clippy::needless_update)]
    async fn capture_self_store_path(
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
            // failed sidecar write can be retried (mirrors the dual path).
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
                // PLAN-0641 T2.1: the self-store path has no gitlink staging in v1,
                // so discovery reports empty (F1 stays the git-path fact source).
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
        let pending = DualPendingRecord {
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
            // PLAN-0641 T2.1: self-store path has no gitlink staging in v1 (F1 = git path).
            nested_repos: Vec::new(),
            predecessor,
        })
    }

    /// Count and wrap a self store-write failure (visibility requirement).
    fn store_capture_failure(&self, detail: impl Into<String>) -> CheckpointError {
        let detail = detail.into();
        self.store_failures.fetch_add(1, Ordering::SeqCst);
        warn!(store_error = "self_capture_failed", detail = %detail, "checkpoint self store capture failed");
        CheckpointError::StoreCaptureFailed { detail }
    }

    /// T3.1 migration tool: backfill legacy shadow slice refs into the store.
    ///
    /// Idempotent and interruptible: refs with a sidecar mapping are skipped,
    /// the first per-ref failure stops the run (the chain stays contiguous) and
    /// the command can be re-run until `failed == 0`. The shadow is only read
    /// (`GIT_OPTIONAL_LOCKS=0`), never rewritten.
    #[cfg(test)]
    pub async fn migrate_shadow_slices_to_store(
        &self,
        workspace_id: &str,
    ) -> Result<MigrationReport> {
        let store = match &self.store {
            Some(store) => store.clone(),
            None => {
                return Err(CheckpointError::StoreFailure {
                    reason: "STORE_NOT_INITIALIZED".into(),
                    detail: "migration requires a configured store (self/dual)".into(),
                });
            }
        };
        let shadow = self.shadow_git_dir(workspace_id)?;
        let work_tree = self.work_tree(workspace_id)?;
        let mut report = MigrationReport {
            root_id: workspace_id.to_owned(),
            ..MigrationReport::default()
        };
        if !shadow.is_dir() {
            return Ok(report);
        }
        self.require_git().await?;
        let env = self.isolated_env(&shadow, &work_tree, None);
        let mut rows = self.list_slices(&env).await?;
        rows.sort_by(|left, right| left.name.cmp(&right.name));
        report.total_refs = rows.len();

        // git oid map of the previous ref in the chain (None before the first),
        // so unchanged blobs reuse the store tail and only real changes are read.
        let mut previous_oids: Option<HashMap<String, String>> = None;
        for row in &rows {
            let existing = match refs::read_ref(&store, workspace_id, &row.name) {
                Ok(existing) => existing,
                Err(error) => {
                    report.failed += 1;
                    report
                        .errors
                        .push(format!("{}: sidecar read failed: {error}", row.name));
                    break;
                }
            };
            let tree_stdout = match self
                .run_git_checked(
                    &["ls-tree", "-r", "-l", "-z", &row.name],
                    &env,
                    None,
                    self.call_timeout,
                )
                .await
            {
                Ok(stdout) => stdout,
                Err(error) => {
                    report.failed += 1;
                    report
                        .errors
                        .push(format!("{}: ls-tree failed: {error}", row.name));
                    break;
                }
            };
            let (entries, nested_roots) = parse_git_tree_output(&tree_stdout);
            let current_oids: HashMap<String, String> = entries
                .iter()
                .map(|entry| (entry.path.clone(), entry.oid.clone()))
                .collect();

            if existing.is_some() {
                // Already migrated (or mapped by preflight backfill): keep the
                // chain context for the next unmigrated ref.
                report.skipped_existing += 1;
                previous_oids = Some(current_oids);
                continue;
            }

            let mut changed_blobs: HashMap<String, Vec<u8>> = HashMap::new();
            for entry in &entries {
                let unchanged = previous_oids
                    .as_ref()
                    .is_some_and(|previous| previous.get(&entry.path) == Some(&entry.oid));
                if unchanged {
                    continue;
                }
                match self.git_blob_bytes(&env, &entry.oid).await {
                    Ok(bytes) => {
                        changed_blobs.insert(entry.path.clone(), bytes);
                    }
                    Err(error) => {
                        report.failed += 1;
                        report.errors.push(format!(
                            "{}: cat-file failed for {}: {error}",
                            row.name, entry.path
                        ));
                        break;
                    }
                }
            }
            if report.failed > 0 {
                break;
            }

            let run_id = format!("migrated-{}", row.epoch_ms);
            let result = match capture_from_git_entries(
                &store,
                workspace_id,
                Some(&run_id),
                None,
                &entries,
                &changed_blobs,
                nested_roots,
            ) {
                Ok(result) => result,
                Err(error) => {
                    report.failed += 1;
                    report
                        .errors
                        .push(format!("{}: store capture failed: {error}", row.name));
                    break;
                }
            };
            let git_tree = match self
                .rev_parse(&env, &format!("{}^{{tree}}", row.name))
                .await
            {
                Ok(Some(tree)) => tree,
                Ok(None) => {
                    report.failed += 1;
                    report.errors.push(format!("{}: ref has no tree", row.name));
                    break;
                }
                Err(error) => {
                    report.failed += 1;
                    report
                        .errors
                        .push(format!("{}: rev-parse failed: {error}", row.name));
                    break;
                }
            };
            let record = RefRecord {
                v: 1,
                root_id: workspace_id.to_owned(),
                git_ref: row.name.clone(),
                git_tree,
                store_slice_id: result.slice_id.clone(),
                store_manifest_id: result.manifest_id.clone(),
                source: "migrated".into(),
                created_at_ms: SystemTime::now()
                    .duration_since(UNIX_EPOCH)
                    .map(|duration| duration.as_millis() as u64)
                    .unwrap_or(0),
            };
            if let Err(error) = refs::write_ref(&store, &record) {
                report.failed += 1;
                report
                    .errors
                    .push(format!("{}: sidecar write failed: {error}", row.name));
                break;
            }
            info!(
                root_id = workspace_id,
                slice_ref = %row.name,
                store_slice = %result.slice_id,
                run_id,
                "migrated shadow slice into checkpoint store"
            );
            report.migrated += 1;
            previous_oids = Some(current_oids);
        }
        Ok(report)
    }

    /// Raw blob bytes from the shadow (`git cat-file blob <oid>`).
    #[cfg(test)]
    async fn git_blob_bytes(&self, env: &[(String, String)], oid: &str) -> Result<Vec<u8>> {
        let output = self
            .run_git(&["cat-file", "blob", oid], env, None, self.call_timeout)
            .await?;
        if !output.status.success() {
            return Err(CheckpointError::GitCommand {
                command: format!("cat-file blob {oid}"),
                detail: String::from_utf8_lossy(&output.stderr).trim().to_owned(),
            });
        }
        Ok(output.stdout)
    }
}
