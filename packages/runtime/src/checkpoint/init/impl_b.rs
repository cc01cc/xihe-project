use super::*;

impl ShadowGit {
    /// Stage the whole workspace into `index` and write its tree, applying the
    /// nested-repository policy: `Flatten` drops each nested repo's gitlink and
    /// stages its files as ordinary blobs (restorable per file), `Opaque` keeps
    /// the gitlinks, `Reject` fails with
    /// [`CheckpointError::NestedRepoLimit`]. Returns the tree hash and the opaque
    /// nested-repo paths (always empty under `Flatten`).
    ///
    /// Both capture and restore planning go through this so the "current" tree
    /// they compare is built identically.
    ///
    /// The third element is the discovery list (every gitlink candidate
    /// regardless of policy, depth-ascending) that feeds `nestedRepos` —
    /// internal wire only, never persisted.
    pub(crate) async fn stage_workspace(
        &self,
        shadow: &Path,
        work_tree: &Path,
        index: &Path,
        excludes: &Path,
        reference_tree: Option<&str>,
        exclude_profile: ExcludeProfile,
    ) -> Result<(String, Vec<String>, Vec<String>)> {
        self.stage_index(
            shadow,
            work_tree,
            index,
            excludes,
            reference_tree,
            exclude_profile,
        )
        .await?;
        let index_env = self.isolated_env(shadow, work_tree, Some(index));
        let detected = self.staged_gitlinks(&index_env).await?;
        // Discovery is a fact of staging, independent of the
        // policy below. Depth-ascending (parents before children), then
        // lexicographic so two siblings keep a stable order.
        let mut nested_repos = detected.clone();
        nested_repos.sort_by(|left, right| {
            (left.matches('/').count(), left.as_str())
                .cmp(&(right.matches('/').count(), right.as_str()))
        });
        let opaque = match self.nested_repo_policy {
            NestedRepoPolicy::Reject if !detected.is_empty() => {
                return Err(CheckpointError::NestedRepoLimit { paths: detected });
            }
            NestedRepoPolicy::Flatten => {
                let excluded = self.nested_declared_root_prefixes(work_tree);
                self.flatten_nested_repos(shadow, work_tree, index, excludes, &detected, &excluded)
                    .await?;
                Vec::new()
            }
            NestedRepoPolicy::Opaque | NestedRepoPolicy::Reject => detected,
        };
        let tree = self.write_tree(&index_env).await?;
        Ok((tree, opaque, nested_repos))
    }

    /// Read-only discovery for the on-demand endpoint. One **index-free**
    /// enumeration into a throwaway shadow (no object, index, tree or ref ever
    /// reaches the real shadow store) plus a single-level readdir for bare repos
    /// (gitlink-style discovery never lists them; one readdir per level, never a
    /// recursive walk), then five-kind classification. Nothing is staged, so the
    /// read cost does not scale with tree content and the result is always fresh.
    ///
    /// [`Self::probe_nested_paths`] applies the same `core.excludesFile` capture
    /// uses, so its results are undeclared candidates; declared roots that ARE
    /// repositories are appended from the hydrated declared set with
    /// `declared=true` so the read face can label — never re-offer — an already
    /// declared path (cache-staleness defence).
    pub async fn detect_nested_repos(&self, workspace_id: &str) -> Result<Vec<NestedRepoItem>> {
        validate_workspace_id(workspace_id)?;
        let work_tree = self.work_tree_for_root(workspace_id)?;
        if !work_tree.is_dir() {
            return Err(CheckpointError::WorkspaceMissing(normalize_path_for_git(
                &work_tree,
            )));
        }
        self.require_git().await?;

        let mut items: Vec<NestedRepoItem> = Vec::new();
        let mut seen: HashSet<String> = HashSet::new();

        // Primary scope: staging already excludes declared roots (capture parity).
        let primary_prefixes = self.nested_declared_root_prefixes(&work_tree);
        for path in self.probe_nested_paths(&work_tree).await? {
            if seen.insert(path.clone()) {
                items.push(NestedRepoItem::new(
                    path.clone(),
                    classify_nested_path(&work_tree, &path),
                    Self::is_declared_prefix(&primary_prefixes, &path),
                ));
            }
        }

        // Declared roots never surface from staging (the excludes file skipped
        // them); append the ones that are real repositories so the UI can label
        // `declared=true`. A declared plain directory (0639 allows those) has no
        // `.git` marker and is not a nested repo — skipped by design.
        for prefix in &primary_prefixes {
            if seen.contains(prefix) || !has_git_marker(&work_tree, prefix) {
                continue;
            }
            seen.insert(prefix.clone());
            items.push(NestedRepoItem::new(
                prefix.clone(),
                classify_nested_path(&work_tree, prefix),
                true,
            ));
        }

        // Recurse into every declared root so a
        // repository nested INSIDE an already declared one still surfaces (one more
        // index-free enumeration per root — bounded by the declared-root count).
        for (_, host_path) in self.declared_roots(workspace_id) {
            let Some(prefix) = Self::workspace_relative_path(&work_tree, &host_path) else {
                continue; // the captured root itself or a path outside the tree
            };
            let declared_tree = PathBuf::from(&host_path);
            if prefix.is_empty() || !declared_tree.is_dir() {
                continue;
            }
            let inner_prefixes = self.nested_declared_root_prefixes(&declared_tree);
            for inner in self.probe_nested_paths(&declared_tree).await? {
                let full = format!("{prefix}/{inner}");
                if seen.insert(full.clone()) {
                    items.push(NestedRepoItem::new(
                        full,
                        classify_nested_path(&declared_tree, &inner),
                        Self::is_declared_prefix(&inner_prefixes, &inner),
                    ));
                }
            }
            // A deeper declared root that is a repository is labelled, not re-offered.
            for deeper in &inner_prefixes {
                let full = format!("{prefix}/{deeper}");
                if seen.contains(&full) || !has_git_marker(&declared_tree, deeper) {
                    continue;
                }
                seen.insert(full.clone());
                items.push(NestedRepoItem::new(
                    full,
                    classify_nested_path(&declared_tree, deeper),
                    true,
                ));
            }
        }

        sort_items_depth_ascending(&mut items);
        Ok(items)
    }

    /// One throwaway-shadow, **index-free** enumeration scoped to `work_tree` —
    /// embedded-repository candidates plus the one-level bare readdir (one
    /// readdir per level; never a recursive walk).
    ///
    /// Why no staging: a cold `git add -A` on a fresh shadow hashes every blob —
    /// measured 45 s on the 1.6 GB acceptance tree and 110–115 s end-to-end across
    /// three roots, against a 15 s CP timeout. `git status --porcelain -uall`
    /// reports the same embedded-repository boundary as a `?? <dir>/` record
    /// **without hashing blobs or writing any object or index** (measured 120–907 ms
    /// on that tree, 0 objects, 80 KB shadow). It honours the same `core.excludesFile`
    /// (static + declared-root prefixes) and the work-tree `.gitignore`, so discovery
    /// keeps parity with capture; the one known divergence is a `.git` directory with
    /// no commit, where `add -A` fails outright (rc=128) and `status` still reports it.
    ///
    /// No cache is introduced: every request re-reads the tree, so there is no
    /// invalidation window (a persisted staging index keeps stale `160000` gitlinks
    /// after a nested `.git` is removed).
    pub(crate) async fn probe_nested_paths(&self, work_tree: &Path) -> Result<Vec<String>> {
        let scratch = tempfile::TempDir::new()?;
        let shadow = scratch.path().join(SHADOW_DIR_NAME).join("probe.git");
        let shadow_arg = normalize_path_for_git(&shadow);
        self.run_git_checked(
            &[
                "-c",
                "advice.defaultBranchName=false",
                "init",
                "--bare",
                &shadow_arg,
            ],
            &self.null_config_env(),
            None,
            self.call_timeout,
        )
        .await?;
        let token = format!(
            "nestedprobe-{}",
            SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .map(|elapsed| elapsed.as_millis())
                .unwrap_or_default()
        );
        let excludes = scratch_excludes_path(&shadow, &token);
        let _scratch = ScratchFiles::new(vec![excludes.clone()]);
        // Same exclusion table as `stage_index`: PrimaryRoot static/noise patterns
        // plus declared-root prefixes (declared repos are labelled, not re-offered).
        let declared = self.nested_declared_root_prefixes(work_tree);
        self.write_excludes_file(&excludes, &declared, ExcludeProfile::AllRoots)
            .await?;
        // No GIT_INDEX_FILE: git treats the index as empty, so every work-tree
        // entry is untracked and an embedded repository is a single `?? dir/`
        // record. GIT_OPTIONAL_LOCKS=0 (plus --no-optional-locks in run_git) keeps
        // this strictly read-only — no index file and no objects are written.
        let env = self.isolated_env(&shadow, work_tree, None);
        let work_tree_arg = format!("core.worktree={}", normalize_path_for_git(work_tree));
        let excludes_arg = format!("core.excludesFile={}", normalize_path_for_git(&excludes));
        let stdout = self
            .run_git_checked(
                &[
                    "-c",
                    &work_tree_arg,
                    "-c",
                    "core.bare=false",
                    "-c",
                    "core.autocrlf=false",
                    "-c",
                    "core.filemode=false",
                    "-c",
                    "core.symlinks=true",
                    "-c",
                    "gc.auto=0",
                    "-c",
                    &excludes_arg,
                    "status",
                    "--porcelain",
                    "-z",
                    "-uall",
                    "--ignored=no",
                ],
                &env,
                Some(work_tree),
                self.call_timeout,
            )
            .await?;
        let mut detected = parse_nested_dir_records(&stdout);

        if let Ok(entries) = std::fs::read_dir(work_tree) {
            for entry in entries.flatten() {
                let name = entry.file_name().to_string_lossy().into_owned();
                if name.starts_with('.') {
                    continue; // .git / .xihe-shadow are never discovery candidates
                }
                let file_type = match entry.file_type() {
                    Ok(file_type) => file_type,
                    Err(_) => continue,
                };
                if !file_type.is_dir() && !file_type.is_symlink() {
                    continue;
                }
                if detected.contains(&name) {
                    continue;
                }
                if classify_nested_path(work_tree, &name)
                    == crate::nested_repo_kind::NestedRepoKind::Bare
                {
                    detected.push(name);
                }
            }
        }
        Ok(detected)
    }
}
