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
        // Only explicitly declared roots are routable. Without this,
        // a caller-supplied id would be joined under the host root and could
        // capture an unrelated directory.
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
        // In self mode the store is the primary write path;
        // the shadow becomes a best-effort backup captured after the store
        // succeeds. `Reject` keeps the git path (the hard-limit check lives in
        // stage_workspace), and git mode never opens a store.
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

    /// The git-path capture used by git mode, the `Opaque`/`Reject` policies of
    /// self mode, and the self-mode backup. `forced_slice_ref` pins the ref name
    /// so a self backup shares the store slice ref; in that mode the store is
    /// never touched again.
    #[allow(clippy::too_many_arguments)]
    pub(crate) async fn capture_git_path_for_root(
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
        // Every declared root uses the same safety-only exclusion
        // table; each root's own `.gitignore` owns build-output noise.
        let exclude_profile = ExcludeProfile::AllRoots;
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
                self.mirror_store_after_git_capture(StoreMirrorContext {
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
                    // Discovery still reports what staging found —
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
            self.mirror_store_after_git_capture(StoreMirrorContext {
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
                // Per-capture discovery list (internal wire only).
                nested_repos,
                predecessor,
            },
            tree,
            ref_target_commit: Some(commit),
        })
    }
}
