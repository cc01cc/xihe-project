use super::*;

impl ShadowGit {
    /// Undeclared nested repositories touched by a restore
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

    /// Restore dry-run for a slice of one explicit declared root.
    pub async fn restore_preview_for_root(
        &self,
        workspace_id: &str,
        root_id: &str,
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

    /// Execute the restore of one slice of a **declared root**.
    ///
    /// The shadow repo and the work tree are both resolved from `root_id`, so a
    /// revert of root B never touches root A — the capture-side per-root routing
    /// is only honest if restore uses the same key.
    pub async fn restore_execute_for_root(
        &self,
        workspace_id: &str,
        root_id: &str,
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
        // The undeclared-nested-repo gate. Dirty repos block
        // unless forced; clean-but-drifted repos must all be acknowledged so a
        // partial confirmation can never slip through.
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
        // (Windows process-spawn dominated). Chunk keeps argv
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
}
