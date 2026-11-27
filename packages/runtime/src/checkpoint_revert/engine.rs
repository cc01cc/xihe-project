// task-1331: moved verbatim out of checkpoint_revert.rs (pure split, no behaviour change).

use super::*;

impl ShadowGit {
    /// PLAN-0641 M3 (T4.1): undeclared nested repositories touched by a restore
    /// plan. For every affected path the nearest ancestor directory that carries
    /// a `.git` marker is collected (declared roots are skipped — they are not
    /// part of this root's slice); each repository then costs exactly two git
    /// processes (`status --porcelain` + `rev-parse HEAD^{tree}`). An empty
    /// ancestor set spends **zero** processes — the short circuit is surfaced as
    /// [`NestedRepoProbe::git_calls`] so a test can prove it.
    ///
    /// HEAD drift (scenario c) is a **pure-read prediction**: the flattened blob
    /// subtree stored in the target slice (`<commit>:<repo>`) is compared against
    /// the repository's current `HEAD^{tree}` — nothing is written or staged.
    pub async fn probe_nested_repos(
        &self,
        shadow: &Path,
        work_tree: &Path,
        slice_commit: &str,
        paths: &[String],
    ) -> Result<NestedRepoProbe> {
        let declared = self.nested_declared_root_prefixes(work_tree);
        let declared = |candidate: &str| {
            let lowered = candidate.to_ascii_lowercase();
            declared
                .iter()
                .any(|prefix| lowered == *prefix || lowered.starts_with(&format!("{prefix}/")))
        };

        // Nearest ancestor repository root per affected path (deduplicated).
        let mut repo_paths: Vec<String> = Vec::new();
        let mut seen: HashSet<String> = HashSet::new();
        for path in paths {
            let segments: Vec<&str> = path.split('/').filter(|s| !s.is_empty()).collect();
            for end in (1..segments.len()).rev() {
                let candidate = segments[..end].join("/");
                let absolute =
                    work_tree.join(candidate.replace('/', std::path::MAIN_SEPARATOR_STR));
                if !absolute.join(".git").exists() {
                    continue;
                }
                if declared(&candidate) {
                    break; // a declared root has its own chain — not this root's problem
                }
                if seen.insert(candidate.clone()) {
                    repo_paths.push(candidate);
                }
                break;
            }
        }

        let shadow_arg = shadow.to_string_lossy().replace('\\', "/");
        let mut probe = NestedRepoProbe::default();
        for repo in repo_paths {
            let absolute = work_tree.join(repo.replace('/', std::path::MAIN_SEPARATOR_STR));
            probe.git_calls += 2;
            let porcelain = self
                .run_git_checked(
                    &["status", "--porcelain"],
                    &self.null_config_env(),
                    Some(&absolute),
                    self.call_timeout,
                )
                .await
                .map_err(|error| RestoreError::Failed(format!("nested repo {repo}: {error}")))?;
            let dirty = !porcelain.is_empty();
            let mut head_moved = false;
            if !dirty {
                match self
                    .run_git_checked(
                        &["rev-parse", "HEAD^{tree}"],
                        &self.null_config_env(),
                        Some(&absolute),
                        self.call_timeout,
                    )
                    .await
                {
                    Ok(head_tree) => {
                        let head_tree = String::from_utf8_lossy(&head_tree).trim().to_string();
                        let target_tree = format!("{slice_commit}:{repo}");
                        match self
                            .run_git_checked(
                                &["--git-dir", shadow_arg.as_str(), "rev-parse", &target_tree],
                                &self.null_config_env(),
                                None,
                                self.call_timeout,
                            )
                            .await
                        {
                            Ok(target) => {
                                head_moved = String::from_utf8_lossy(&target).trim() != head_tree;
                            }
                            // No flattened subtree in the target slice: nothing to compare.
                            Err(_) => head_moved = false,
                        }
                    }
                    // A repository without commits cannot prove equivalence.
                    Err(_) => head_moved = true,
                }
            }
            let kind = crate::nested_repo_kind::classify(work_tree, &repo);
            probe.affected.push(NestedRepoAffected {
                repo_path: repo,
                kind: kind.as_wire(),
                dirty,
                head_moved,
            });
        }
        Ok(probe)
    }

    /// Read-only restore dry-run for one slice: every difference between the
    /// slice tree and the current workspace tree, with type changes flagged.
    pub async fn restore_preview(
        &self,
        workspace_id: &str,
        slice_ref: &str,
    ) -> Result<RestorePreview> {
        self.restore_preview_for_root(workspace_id, None, slice_ref)
            .await
    }

    /// PLAN-0639 M8: restore dry-run for a slice of one **declared root**.
    /// `root_id = None` (or the workspace id) keeps the primary-root behavior.
    pub async fn restore_preview_for_root(
        &self,
        workspace_id: &str,
        root_id: Option<&str>,
        slice_ref: &str,
    ) -> Result<RestorePreview> {
        let context = self
            .resolve_restore_context(workspace_id, root_id, slice_ref)
            .await?;
        let target = self.resolve_slice_target(&context, slice_ref).await?;
        let planned = self.plan_restore(&context, &target).await?;
        let affected_paths: Vec<String> = planned.iter().map(|entry| entry.path.clone()).collect();
        let probe = self
            .probe_nested_repos(
                &context.shadow,
                &context.work_tree,
                &target.commit,
                &affected_paths,
            )
            .await?;
        let entries: Vec<RestorePreviewEntry> = planned
            .iter()
            .map(|entry| RestorePreviewEntry {
                path: entry.path.clone(),
                action: entry.action,
                state: entry.state,
                reason: entry.reason.clone(),
            })
            .collect();
        let counts = preview_counts(&entries);
        debug!(
            workspace_id,
            slice_ref,
            restore = counts.restore,
            delete = counts.delete,
            type_conflict = counts.type_conflict,
            nested_repos = probe.affected.len(),
            "checkpoint restore preview computed"
        );
        Ok(RestorePreview {
            slice_ref: target.slice_ref,
            commit: target.commit,
            entries,
            counts,
            nested_repo_affected: probe.affected,
        })
    }

    /// Execute the restore of one slice, path by path.
    ///
    /// Every `type_conflict` entry must be acknowledged
    /// ([`RestoreError::TypeChangesUnacknowledged`] otherwise); a second
    /// concurrent restore fails fast with [`RestoreError::RestoreLocked`]. Per-path
    /// failures are returned inside the result; only engine-level failures are
    /// `Err`. After execution each touched path is re-checked against the slice and
    /// reported as `suspect` when it no longer matches (concurrent write).
    pub async fn restore_execute(
        &self,
        workspace_id: &str,
        slice_ref: &str,
        acknowledge_type_changes: &[String],
    ) -> Result<RestoreResult> {
        self.restore_execute_for_root(
            workspace_id,
            None,
            slice_ref,
            acknowledge_type_changes,
            false,
            &[],
        )
        .await
    }

    /// PLAN-0639 M8: execute the restore of one slice of a **declared root**.
    ///
    /// The shadow repo and the work tree are both resolved from `root_id`, so a
    /// revert of root B never touches root A — the capture-side per-root routing
    /// (M7) is only honest if restore uses the same key.
    pub async fn restore_execute_for_root(
        &self,
        workspace_id: &str,
        root_id: Option<&str>,
        slice_ref: &str,
        acknowledge_type_changes: &[String],
        force: bool,
        acknowledge_nested_repos: &[String],
    ) -> Result<RestoreResult> {
        let started = Instant::now();
        let context = self
            .resolve_restore_context(workspace_id, root_id, slice_ref)
            .await?;
        let target = self.resolve_slice_target(&context, slice_ref).await?;
        let _lock = self
            .try_lock_restore(workspace_id)
            .ok_or(RestoreError::RestoreLocked)?;
        let planned = self.plan_restore(&context, &target).await?;
        ensure_type_changes_acknowledged(&planned, acknowledge_type_changes)?;
        // PLAN-0641 M3 (T4.2): the undeclared-nested-repo gate. Dirty repos block
        // unless forced; clean-but-drifted repos must all be acknowledged so a
        // partial confirmation can never slip through (lead ruling (a)).
        let affected_paths: Vec<String> = planned.iter().map(|entry| entry.path.clone()).collect();
        let probe = self
            .probe_nested_repos(
                &context.shadow,
                &context.work_tree,
                &target.commit,
                &affected_paths,
            )
            .await?;
        let dirty: Vec<String> = probe
            .affected
            .iter()
            .filter(|repo| repo.dirty)
            .map(|repo| repo.repo_path.clone())
            .collect();
        if !dirty.is_empty() && !force {
            return Err(RestoreError::NestedRepoDirty { repos: dirty });
        }
        let unacknowledged: Vec<String> = probe
            .affected
            .iter()
            .filter(|repo| repo.head_moved)
            .map(|repo| repo.repo_path.clone())
            .filter(|repo| !acknowledge_nested_repos.iter().any(|acked| acked == repo))
            .collect();
        if !unacknowledged.is_empty() {
            return Err(RestoreError::NestedReposUnacknowledged {
                repos: unacknowledged,
            });
        }

        let scratch = ScratchIndex::create(&context.shadow);
        let mut results = Vec::with_capacity(planned.len());
        // Deletes run before restores: a slice file that is currently a directory
        // (acked type change) only materializes after the added children (which
        // sort after it) are removed and the empty directory is pruned.
        let mut delete_paths: Vec<&PlannedEntry> = Vec::new();
        let mut restore_paths: Vec<&PlannedEntry> = Vec::new();
        for entry in &planned {
            match entry.action {
                RestoreAction::Delete => delete_paths.push(entry),
                RestoreAction::Restore => restore_paths.push(entry),
            }
        }
        for entry in delete_paths {
            let outcome = match self.delete_path(&context, &entry.path).await {
                Ok(()) => RestoreItemResult {
                    path: entry.path.clone(),
                    action: entry.action,
                    outcome: RestoreItemOutcome::Deleted,
                    reason: None,
                },
                Err(detail) => RestoreItemResult {
                    path: entry.path.clone(),
                    action: entry.action,
                    outcome: RestoreItemOutcome::Failed,
                    reason: Some(detail),
                },
            };
            results.push(outcome);
        }
        // Batch restores: one `git checkout` per chunk instead of per path
        // (Windows process-spawn dominated; PLAN-0358 T1.2). Chunk keeps argv
        // under the Windows command-line limit; a failed chunk falls back to
        // per-path restore so partial success stays attributable.
        for chunk in restore_paths.chunks(RESTORE_CHECKOUT_CHUNK) {
            match self
                .restore_paths_batch(&context, &target.commit, chunk, &scratch.path)
                .await
            {
                Ok(()) => {
                    for entry in chunk {
                        results.push(RestoreItemResult {
                            path: entry.path.clone(),
                            action: entry.action,
                            outcome: RestoreItemOutcome::Restored,
                            reason: None,
                        });
                    }
                }
                Err(batch_detail) => {
                    warn!(
                        workspace_id,
                        slice_ref,
                        error = %batch_detail,
                        "batch restore checkout failed; falling back to per-path"
                    );
                    for entry in chunk {
                        let outcome = match self
                            .restore_path(&context, &target.commit, &entry.path, &scratch.path)
                            .await
                        {
                            Ok(()) => RestoreItemResult {
                                path: entry.path.clone(),
                                action: entry.action,
                                outcome: RestoreItemOutcome::Restored,
                                reason: None,
                            },
                            Err(detail) => RestoreItemResult {
                                path: entry.path.clone(),
                                action: entry.action,
                                outcome: RestoreItemOutcome::Failed,
                                reason: Some(detail),
                            },
                        };
                        results.push(outcome);
                    }
                }
            }
        }

        // Concurrent writes are allowed during restore (no write lock), so every
        // executed path is re-checked against the target slice and flagged.
        let suspects = match self.find_suspects(&context, &target, &results).await {
            Ok(suspects) => suspects,
            Err(error) => {
                warn!(
                    workspace_id,
                    slice_ref,
                    error = %error,
                    "restore suspect verification failed (per-path results are authoritative)"
                );
                Vec::new()
            }
        };
        let suspect_set: HashSet<&str> = suspects.iter().map(String::as_str).collect();
        for result in &mut results {
            if suspect_set.contains(result.path.as_str()) {
                result.outcome = RestoreItemOutcome::Suspect;
            }
        }
        let counts = result_counts(&results);
        info!(
            workspace_id,
            slice_ref,
            restored = counts.restored,
            deleted = counts.deleted,
            failed = counts.failed,
            suspects = suspects.len(),
            "checkpoint restore executed"
        );
        Ok(RestoreResult {
            slice_ref: target.slice_ref,
            commit: target.commit,
            entries: results,
            counts,
            duration_ms: u64::try_from(started.elapsed().as_millis()).unwrap_or(u64::MAX),
            suspects,
            nested_repo_affected: probe.affected,
        })
    }

    /// Read one blob out of a slice tree (slice detail endpoint).
    ///
    /// The path must be workspace-relative and normal, and must name a regular
    /// file in the slice tree; blobs above `max_bytes` are rejected before any
    /// content is read.
    pub async fn slice_blob(
        &self,
        workspace_id: &str,
        slice_ref: &str,
        path: &str,
        max_bytes: u64,
    ) -> Result<SliceBlob> {
        self.slice_blob_for_root(workspace_id, None, slice_ref, path, max_bytes)
            .await
    }

    /// PLAN-0639 M8: read one file out of a slice of a **declared root**.
    pub async fn slice_blob_for_root(
        &self,
        workspace_id: &str,
        root_id: Option<&str>,
        slice_ref: &str,
        path: &str,
        max_bytes: u64,
    ) -> Result<SliceBlob> {
        validate_relative_path(path).map_err(|detail| RestoreError::InvalidRequest { detail })?;
        let context = self
            .resolve_restore_context(workspace_id, root_id, slice_ref)
            .await?;
        let target = self.resolve_slice_target(&context, slice_ref).await?;
        let spec = literal_pathspec(path);
        let listing = self
            .run_git_checked(
                &["ls-tree", "-l", "-z", &target.commit, "--", spec.as_str()],
                &context.env,
                None,
                self.call_timeout,
            )
            .await
            .map_err(restore_git_failure)?;
        let entry = parse_tree_entry(&listing, path)?;
        if entry.size > max_bytes {
            return Err(RestoreError::BlobTooLarge {
                path: path.to_string(),
                size: entry.size,
                max: max_bytes,
            });
        }
        let content = self
            .run_git_checked(
                &["cat-file", "blob", &entry.oid],
                &context.env,
                None,
                self.call_timeout,
            )
            .await
            .map_err(restore_git_failure)?;
        Ok(SliceBlob {
            path: path.to_string(),
            content,
        })
    }

    /// Git availability, workspace directory and shadow resolution shared by every
    /// restore read (the slice ref is resolved by the caller against `context.env`).
    ///
    /// PLAN-0639 M8: `root_id` selects the **declared root** whose shadow repo and
    /// work tree this restore works on. `None` (or the workspace id itself, the
    /// primary-root invariant) keeps the pre-M8 resolution byte-for-byte.
    pub(super) async fn resolve_restore_context(
        &self,
        workspace_id: &str,
        root_id: Option<&str>,
        slice_ref: &str,
    ) -> Result<RestoreContext> {
        let capability = self.probe().await;
        if !capability.available {
            return Err(RestoreError::Unavailable {
                reason: git_unavailable_reason(&capability.version),
                detail: capability.detail,
            });
        }
        if validate_workspace_id(workspace_id).is_err() {
            return Err(RestoreError::SliceNotFound(slice_ref.to_string()));
        }
        let root = match root_id.map(str::trim).filter(|value| !value.is_empty()) {
            Some(root) if root != workspace_id => {
                if validate_workspace_id(root).is_err()
                    || !self.is_routable_root(workspace_id, root)
                {
                    // Unknown/undeclared root: fail closed as "no such slice" instead
                    // of joining an unregistered directory under the host root.
                    return Err(RestoreError::SliceNotFound(slice_ref.to_string()));
                }
                Some(root)
            }
            // Primary root: no per-root routing, exactly the pre-M8 path.
            _ => None,
        };
        let work_tree = match root {
            Some(root) => self.work_tree_for_root(root),
            None => self.work_tree(workspace_id),
        }
        .map_err(|error| RestoreError::Failed(error.to_string()))?;
        if !work_tree.is_dir() {
            return Err(RestoreError::Unavailable {
                reason: RESTORE_REASON_WORKSPACE_UNKNOWN,
                detail: format!(
                    "workspace directory does not exist: {}",
                    normalize_for_message(&work_tree)
                ),
            });
        }
        let shadow = self
            .shadow_git_dir(root.unwrap_or(workspace_id))
            .map_err(|error| RestoreError::Failed(error.to_string()))?;
        if !shadow.is_dir() {
            return Err(RestoreError::SliceNotFound(slice_ref.to_string()));
        }
        let env = self.isolated_env(&shadow, &work_tree, None);
        let exclude_profile = ExcludeProfile::for_root(workspace_id, root.unwrap_or(workspace_id));
        Ok(RestoreContext {
            shadow,
            work_tree,
            env,
            exclude_profile,
        })
    }

    /// Resolve the target slice commit + tree; unknown or malformed refs are 404.
    pub(super) async fn resolve_slice_target(
        &self,
        context: &RestoreContext,
        slice_ref: &str,
    ) -> Result<SliceTarget> {
        if parse_slice_ref(slice_ref).is_none() {
            return Err(RestoreError::SliceNotFound(slice_ref.to_string()));
        }
        let commit = self
            .rev_parse(&context.env, slice_ref)
            .await
            .map_err(restore_git_failure)?
            .ok_or_else(|| RestoreError::SliceNotFound(slice_ref.to_string()))?;
        let tree = self
            .rev_parse(&context.env, &format!("{commit}^{{tree}}"))
            .await
            .map_err(restore_git_failure)?
            .ok_or_else(|| RestoreError::SliceNotFound(slice_ref.to_string()))?;
        Ok(SliceTarget {
            slice_ref: slice_ref.to_string(),
            commit,
            tree,
        })
    }
    /// Batched plan: stage the current workspace into a temp index with the usual
    /// exclusions, then diff the target slice tree against that current tree.
    async fn plan_restore(
        &self,
        context: &RestoreContext,
        target: &SliceTarget,
    ) -> Result<Vec<PlannedEntry>> {
        let token = format!(
            "plan.{}.{}",
            std::process::id(),
            SCRATCH_COUNTER.fetch_add(1, Ordering::Relaxed)
        );
        let index = scratch_index_path(&context.shadow, &token);
        let excludes = scratch_excludes_path(&context.shadow, &token);
        let _scratch = ScratchFiles::new(vec![index.clone(), excludes.clone()]);
        // Seed the temp index from the chain tail so the current tree is exactly
        // what a capture would write now (dynamic size cap and exclusions only
        // judge genuinely new paths; already-indexed paths stay included).
        let reference_tree = match self
            .slice_tail(&context.env)
            .await
            .map_err(restore_git_failure)?
        {
            Some(row) => Some(
                self.tree_of(&context.env, &row.commit)
                    .await
                    .map_err(restore_git_failure)?,
            ),
            None => None,
        };
        let (current_tree, _opaque, _nested_repos) = self
            .stage_workspace(
                &context.shadow,
                &context.work_tree,
                &index,
                &excludes,
                reference_tree.as_deref(),
                context.exclude_profile,
            )
            .await
            .map_err(restore_git_failure)?;
        let index_env = self.isolated_env(&context.shadow, &context.work_tree, Some(&index));
        // Keep stat cache warm for the next capture/preview (PLAN-0358).
        if let Err(error) = self.save_last_index(&context.shadow, &index).await {
            warn!(
                error = %error,
                "failed to persist last-index after restore plan (non-fatal)"
            );
        }
        let changed = self
            .changed_files_for(&index_env, &target.tree, &current_tree)
            .await
            .map_err(restore_git_failure)?;

        let mut planned = Vec::with_capacity(changed.len());
        for file in changed {
            let class = file.status.chars().next().unwrap_or('?');
            let action = if class == 'A' {
                RestoreAction::Delete
            } else {
                RestoreAction::Restore
            };
            let (state, reason) = self
                .classify_entry(&context.work_tree, action, class, &file.path)
                .await;
            planned.push(PlannedEntry {
                path: file.path,
                action,
                state,
                reason,
            });
        }
        Ok(planned)
    }

    /// Classify one diff entry: `T` is a git-level type change, and a file that
    /// now sits where the slice has a directory (or a file blocking a slice
    /// directory) is a file ↔ directory type change.
    async fn classify_entry(
        &self,
        work_tree: &Path,
        action: RestoreAction,
        class: char,
        path: &str,
    ) -> (RestoreEntryState, Option<String>) {
        if class == 'T' {
            return (
                RestoreEntryState::TypeConflict,
                Some(TYPE_CHANGE_REASON.to_string()),
            );
        }
        if action == RestoreAction::Restore {
            if let Ok(metadata) = tokio::fs::symlink_metadata(worktree_path(work_tree, path)).await
                && metadata.is_dir()
            {
                return (
                    RestoreEntryState::TypeConflict,
                    Some(TYPE_CHANGE_REASON.to_string()),
                );
            }
            if ancestor_is_not_a_directory(work_tree, path).await {
                return (
                    RestoreEntryState::TypeConflict,
                    Some(TYPE_CHANGE_REASON.to_string()),
                );
            }
        }
        (RestoreEntryState::Execute, None)
    }

    /// Restore one path from the target slice commit with the scratch index.
    async fn restore_path(
        &self,
        context: &RestoreContext,
        commit: &str,
        path: &str,
        index: &Path,
    ) -> std::result::Result<(), String> {
        validate_relative_path(path)?;
        let env = self.isolated_env(&context.shadow, &context.work_tree, Some(index));
        let spec = literal_pathspec(path);
        let args = ["checkout", commit, "--", spec.as_str()];
        self.run_git_checked(&args, &env, Some(&context.work_tree), self.call_timeout)
            .await
            .map_err(|error| error.to_string())?;
        Ok(())
    }

    /// Batched restore: one `git checkout` for many literal paths (PLAN-0358).
    async fn restore_paths_batch(
        &self,
        context: &RestoreContext,
        commit: &str,
        entries: &[&PlannedEntry],
        index: &Path,
    ) -> std::result::Result<(), String> {
        if entries.is_empty() {
            return Ok(());
        }
        let mut specs = Vec::with_capacity(entries.len());
        for entry in entries {
            validate_relative_path(&entry.path)?;
            specs.push(literal_pathspec(&entry.path));
        }
        let env = self.isolated_env(&context.shadow, &context.work_tree, Some(index));
        let mut args = vec!["checkout".to_string(), commit.to_string(), "--".to_string()];
        args.extend(specs);
        let arg_refs: Vec<&str> = args.iter().map(String::as_str).collect();
        self.run_git_checked(&arg_refs, &env, Some(&context.work_tree), self.call_timeout)
            .await
            .map_err(|error| error.to_string())?;
        Ok(())
    }

    /// Delete one workspace path (fs unlink) and prune directories it left empty.
    async fn delete_path(
        &self,
        context: &RestoreContext,
        path: &str,
    ) -> std::result::Result<(), String> {
        let absolute = join_worktree_path(&context.work_tree, path)?;
        tokio::fs::remove_file(&absolute)
            .await
            .map_err(|error| format!("failed to delete {path}: {error}"))?;
        prune_empty_dirs(&context.work_tree, path).await;
        Ok(())
    }

    /// Re-check every executed path against the target slice.
    ///
    /// Restored paths are compared to the slice tree through a scratch index
    /// (`read-tree <sliceTree>` + chunked `diff --name-only`); deleted paths are
    /// checked for absence, because untracked files never show up in a git diff.
    pub(super) async fn find_suspects(
        &self,
        context: &RestoreContext,
        target: &SliceTarget,
        results: &[RestoreItemResult],
    ) -> Result<Vec<String>> {
        let mut restored_paths = Vec::new();
        let mut deleted_paths = Vec::new();
        for result in results {
            if !matches!(
                result.outcome,
                RestoreItemOutcome::Restored | RestoreItemOutcome::Deleted
            ) {
                continue;
            }
            match result.action {
                RestoreAction::Restore => restored_paths.push(result.path.clone()),
                RestoreAction::Delete => deleted_paths.push(result.path.clone()),
            }
        }
        let mut suspects = Vec::new();
        if !restored_paths.is_empty() {
            let scratch = ScratchIndex::create(&context.shadow);
            let env = self.isolated_env(&context.shadow, &context.work_tree, Some(&scratch.path));
            self.run_git_checked(&["read-tree", &target.tree], &env, None, self.call_timeout)
                .await
                .map_err(restore_git_failure)?;
            for chunk in restored_paths.chunks(PATHSPEC_CHUNK) {
                let specs: Vec<String> = chunk.iter().map(|path| literal_pathspec(path)).collect();
                let mut args: Vec<&str> = vec!["diff", "--no-renames", "--name-only", "-z", "--"];
                args.extend(specs.iter().map(String::as_str));
                let stdout = self
                    .run_git_checked(&args, &env, Some(&context.work_tree), self.call_timeout)
                    .await
                    .map_err(restore_git_failure)?;
                for raw in stdout.split(|byte| *byte == 0) {
                    if !raw.is_empty() {
                        suspects.push(String::from_utf8_lossy(raw).into_owned());
                    }
                }
            }
        }
        for path in deleted_paths {
            if tokio::fs::symlink_metadata(worktree_path(&context.work_tree, &path))
                .await
                .is_ok()
            {
                suspects.push(path);
            }
        }
        suspects.sort();
        suspects.dedup();
        Ok(suspects)
    }
}
