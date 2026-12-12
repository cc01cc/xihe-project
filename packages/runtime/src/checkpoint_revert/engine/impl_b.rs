use super::*;

impl ShadowGit {
    /// Read one file out of a slice of a **declared root**.
    pub async fn slice_blob_for_root(
        &self,
        workspace_id: &str,
        root_id: &str,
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
    /// `root_id` selects the declared root whose shadow repo and work tree this
    /// restore works on. The id must be non-blank and currently registered.
    pub(crate) async fn resolve_restore_context(
        &self,
        workspace_id: &str,
        root_id: &str,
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
        let root_id = root_id.trim();
        if root_id.is_empty()
            || validate_workspace_id(root_id).is_err()
            || !self.is_routable_root(workspace_id, root_id)
        {
            return Err(RestoreError::SliceNotFound(slice_ref.to_string()));
        }
        let work_tree = self
            .work_tree_for_root(root_id)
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
            .shadow_git_dir(root_id)
            .map_err(|error| RestoreError::Failed(error.to_string()))?;
        if !shadow.is_dir() {
            return Err(RestoreError::SliceNotFound(slice_ref.to_string()));
        }
        let env = self.isolated_env(&shadow, &work_tree, None);
        let exclude_profile = ExcludeProfile::AllRoots;
        Ok(RestoreContext {
            shadow,
            work_tree,
            env,
            exclude_profile,
        })
    }

    /// Resolve the target slice commit + tree; unknown or malformed refs are 404.
    pub(crate) async fn resolve_slice_target(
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
    pub(crate) async fn plan_restore(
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
        // Keep stat cache warm for the next capture/preview.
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
    pub(crate) async fn classify_entry(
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
    pub(crate) async fn restore_path(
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

    /// Batched restore: one `git checkout` for many literal paths.
    pub(crate) async fn restore_paths_batch(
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
    pub(crate) async fn delete_path(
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
    pub(crate) async fn find_suspects(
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
