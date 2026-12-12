use super::*;

impl ShadowGit {
    /// Classify-only mode for the warm path: classify explicit
    /// workspace-relative paths — the capture-time `nestedRepos` list — without
    /// staging anything. CP uses this to warm its TTL cache after a capture at
    /// the cost of one `stat` per path.
    pub fn classify_nested_repos(
        &self,
        workspace_id: &str,
        paths: &[String],
    ) -> Result<Vec<NestedRepoItem>> {
        validate_workspace_id(workspace_id)?;
        let work_tree = self.work_tree_for_root(workspace_id)?;
        if !work_tree.is_dir() {
            return Err(CheckpointError::WorkspaceMissing(normalize_path_for_git(
                &work_tree,
            )));
        }
        let declared_prefixes = self.nested_declared_root_prefixes(&work_tree);
        let mut items: Vec<NestedRepoItem> = paths
            .iter()
            .filter(|path| !path.is_empty())
            .map(|path| {
                NestedRepoItem::new(
                    path.clone(),
                    classify_nested_path(&work_tree, path),
                    Self::is_declared_prefix(&declared_prefixes, path),
                )
            })
            .collect();
        sort_items_depth_ascending(&mut items);
        Ok(items)
    }

    /// Whether `path` (workspace-relative POSIX) sits inside a declared root.
    /// [`Self::nested_declared_root_prefixes`] returns lowercase prefixes, so the
    /// candidate is lowercased too (Windows FS case-tolerance, same as capture's
    /// flatten-time comparison intent).
    pub(crate) fn is_declared_prefix(declared_prefixes: &[String], path: &str) -> bool {
        let lowered = path.to_ascii_lowercase();
        declared_prefixes
            .iter()
            .any(|prefix| lowered == *prefix || lowered.starts_with(&format!("{prefix}/")))
    }

    /// Workspace-relative POSIX prefix of a declared root's host
    /// path, or [`None`] when it IS the captured root or sits outside the tree.
    /// Windows paths are normalised before the case-insensitive comparison.
    pub(crate) fn workspace_relative_path(base: &Path, candidate_host: &str) -> Option<String> {
        let normalized_base = normalize_path_for_git(base).replace('\\', "/");
        let normalized_base = normalized_base.trim_end_matches('/').to_ascii_lowercase();
        let normalized_candidate = candidate_host.replace('\\', "/");
        let candidate_lower = normalized_candidate.to_ascii_lowercase();
        if normalized_base.is_empty() || candidate_lower == normalized_base {
            return None;
        }
        if !candidate_lower.starts_with(&format!("{normalized_base}/")) {
            return None;
        }
        Some(normalized_candidate[normalized_base.len() + 1..].to_string())
    }

    /// Flatten each detected nested repository into the parent
    /// index as ordinary blobs so its contents are captured and restorable per
    /// file. The repo-root gitlink is dropped and every file below is staged by
    /// path with the same exclusion semantics as the workspace (static + dynamic
    /// excludes and the workspace `.gitignore`), while any `.git` entry is skipped
    /// and never enters the shadow object store. Returns the flattened repo roots.
    pub(crate) async fn flatten_nested_repos(
        &self,
        shadow: &Path,
        work_tree: &Path,
        index: &Path,
        excludes: &Path,
        nested_roots: &[String],
        excluded_prefixes: &[String],
    ) -> Result<Vec<String>> {
        if nested_roots.is_empty() {
            return Ok(Vec::new());
        }
        let env = self.isolated_env(shadow, work_tree, Some(index));
        let mut flattened = Vec::new();
        for root in nested_roots {
            // A nested repo that is itself a declared root is
            // captured by its own shadow repo; flattening it here would make the
            // parent chain own the child's files (and fight the child's chain).
            if excluded_prefixes
                .iter()
                .any(|prefix| root == prefix || root.starts_with(&format!("{prefix}/")))
            {
                continue;
            }
            let absolute_root = work_tree.join(root.replace('/', std::path::MAIN_SEPARATOR_STR));
            // Drop the opaque gitlink for the repo root before staging its files.
            self.run_git_checked(
                &["update-index", "--force-remove", "--", root],
                &env,
                None,
                self.call_timeout,
            )
            .await?;

            let mut relative_files = Vec::new();
            let outcome = walk_workspace(&absolute_root).map_err(|error| {
                std::io::Error::other(format!("nested repository walk failed: {error}"))
            })?;
            for issue in &outcome.issues {
                warn!(
                    root = %root,
                    path = ?issue.path,
                    kind = ?issue.kind,
                    message = %issue.message,
                    "nested walker reported an issue"
                );
            }
            relative_files.extend(outcome.entries.iter().map(|entry| entry.path.clone()));
            if relative_files.is_empty() {
                continue;
            }
            let repo_relative: Vec<String> = relative_files
                .iter()
                .map(|relative| format!("{root}/{relative}"))
                .collect();
            let ignored = self
                .ignored_paths(&env, excludes, work_tree, &repo_relative)
                .await?;

            for entry in &outcome.entries {
                let repo_path = format!("{root}/{}", entry.path);
                if ignored.contains(&repo_path) {
                    continue;
                }
                match entry.kind {
                    WalkEntryKind::Symlink => {
                        let Some(target) = entry.symlink_target.as_deref() else {
                            warn!(path = %repo_path, "nested symlink has no target; skipped");
                            continue;
                        };
                        let oid = self.hash_object_stdin(&env, target.as_bytes()).await?;
                        self.update_index_cacheinfo(&env, "120000", &oid, &repo_path)
                            .await?;
                    }
                    WalkEntryKind::File => {
                        if entry.size > self.max_untracked_file_bytes {
                            warn!(
                                path = %repo_path,
                                bytes = entry.size,
                                cap = self.max_untracked_file_bytes,
                                "oversized nested-repo file skipped by the size cap"
                            );
                            continue;
                        }
                        let mode = match entry.mode {
                            FileMode::Executable => "100755",
                            FileMode::Regular | FileMode::Symlink => "100644",
                        };
                        let oid = self.hash_object_file(&env, &entry.absolute_path).await?;
                        self.update_index_cacheinfo(&env, mode, &oid, &repo_path)
                            .await?;
                    }
                }
            }
            flattened.push(root.clone());
        }
        Ok(flattened)
    }
}
