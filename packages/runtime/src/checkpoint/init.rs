//! Shadow repository bootstrap, exclude/staging writes and nested-repo handling.
//!
//! task-1263: moved verbatim out of `checkpoint.rs` (pure split, no behaviour change).

use super::*;

impl ShadowGit {
    pub(super) async fn run_probe(&self) -> GitCapability {
        let env = self.null_config_env();
        match self
            .run_git(&["--version"], &env, None, PROBE_TIMEOUT)
            .await
        {
            Ok(output) if output.status.success() => {
                let version_text = String::from_utf8_lossy(&output.stdout).trim().to_string();
                match parse_git_version(&version_text) {
                    Some(version) if version >= MIN_GIT_VERSION => GitCapability {
                        available: true,
                        version: Some(version_text),
                        detail: "host git is available".to_string(),
                    },
                    Some(version) => GitCapability {
                        available: false,
                        version: Some(version_text),
                        detail: format!(
                            "host git {}.{} is below the required {}.{}",
                            version.0, version.1, MIN_GIT_VERSION.0, MIN_GIT_VERSION.1
                        ),
                    },
                    None => GitCapability {
                        available: false,
                        version: Some(version_text.clone()),
                        detail: format!("could not parse `git --version` output {version_text:?}"),
                    },
                }
            }
            Ok(output) => GitCapability {
                available: false,
                version: None,
                detail: format!(
                    "`git --version` exited with {:?}: {}",
                    output.status.code(),
                    String::from_utf8_lossy(&output.stderr).trim()
                ),
            },
            Err(error) => GitCapability {
                available: false,
                version: None,
                detail: error.to_string(),
            },
        }
    }

    pub(super) async fn ensure_initialized(
        &self,
        shadow: &Path,
        work_tree: &Path,
        exclude_profile: ExcludeProfile,
    ) -> Result<()> {
        if shadow.join(BOOTSTRAP_MARKER).is_file() {
            return Ok(());
        }
        tokio::fs::create_dir_all(shadow.join("empty-hooks")).await?;
        let shadow_display = normalize_path_for_git(shadow);
        self.run_git_checked(
            &[
                "-c",
                "advice.defaultBranchName=false",
                "init",
                "--bare",
                &shadow_display,
            ],
            &self.null_config_env(),
            None,
            self.call_timeout,
        )
        .await?;

        let env = self.isolated_env(shadow, work_tree, None);
        let configs = [
            ("core.worktree", normalize_path_for_git(work_tree)),
            ("core.bare", "false".to_string()),
            ("core.autocrlf", "false".to_string()),
            ("core.filemode", "false".to_string()),
            ("core.symlinks", "true".to_string()),
            (
                "core.hooksPath",
                normalize_path_for_git(&shadow.join("empty-hooks")),
            ),
            ("gc.auto", "0".to_string()),
            ("commit.gpgsign", "false".to_string()),
            ("user.name", "xihe-checkpoint".to_string()),
            ("user.email", "checkpoint@xihe.local".to_string()),
            (
                "core.excludesFile",
                normalize_path_for_git(&shadow.join("exclude")),
            ),
            // PLAN-0358: persist untracked cache in the saved index so the next
            // capture can skip a full untracked rescan when the tree is quiet.
            ("core.untrackedCache", "true".to_string()),
        ];
        for (key, value) in configs {
            self.run_git_checked(&["config", key, &value], &env, None, self.call_timeout)
                .await?;
        }
        self.write_static_excludes(shadow, exclude_profile).await?;
        tokio::fs::write(shadow.join(BOOTSTRAP_MARKER), b"bootstrapped\n").await?;
        info!(shadow = %shadow.display(), "shadow git repository bootstrapped");
        Ok(())
    }

    async fn write_static_excludes(
        &self,
        shadow: &Path,
        exclude_profile: ExcludeProfile,
    ) -> Result<()> {
        let mut content = String::from(
            "# Xihe shadow checkpoint excludes (PLAN-0328 decision #14 + PLAN-0641 M5 B3)\n",
        );
        for pattern in exclude_profile.patterns() {
            content.push_str(pattern);
            content.push('\n');
        }
        tokio::fs::write(shadow.join("exclude"), content).await?;
        Ok(())
    }

    pub(crate) async fn write_excludes_file(
        &self,
        path: &Path,
        dynamic: &[String],
        exclude_profile: ExcludeProfile,
    ) -> Result<()> {
        let mut content = String::from("# Xihe shadow checkpoint excludes (static + dynamic)\n");
        for pattern in exclude_profile.patterns() {
            content.push_str(pattern);
            content.push('\n');
        }
        for relative in dynamic {
            content.push_str(&gitignore_literal(relative));
            content.push('\n');
        }
        tokio::fs::write(path, content).await?;
        Ok(())
    }

    pub(crate) async fn collect_oversized_untracked(
        &self,
        shadow: &Path,
        work_tree: &Path,
        reference_index: Option<&Path>,
    ) -> Result<Vec<String>> {
        let env = self.isolated_env(shadow, work_tree, reference_index);
        let excludes = format!(
            "core.excludesFile={}",
            normalize_path_for_git(&shadow.join("exclude"))
        );
        let stdout = self
            .run_git_checked(
                &[
                    "-c",
                    excludes.as_str(),
                    "ls-files",
                    "--others",
                    "--exclude-standard",
                    "-z",
                ],
                &env,
                Some(work_tree),
                self.call_timeout,
            )
            .await?;
        let mut oversized = Vec::new();
        for raw in stdout.split(|byte| *byte == 0) {
            if raw.is_empty() {
                continue;
            }
            let relative = String::from_utf8_lossy(raw).into_owned();
            if relative.ends_with('/') {
                continue;
            }
            let absolute = work_tree.join(relative.replace('/', std::path::MAIN_SEPARATOR_STR));
            let Ok(metadata) = std::fs::symlink_metadata(&absolute) else {
                continue;
            };
            if metadata.is_file() && metadata.len() > self.max_untracked_file_bytes {
                if oversized.len() >= MAX_DYNAMIC_EXCLUDES {
                    warn!(
                        work_tree = %work_tree.display(),
                        cap = MAX_DYNAMIC_EXCLUDES,
                        "oversized untracked file cap reached; remaining oversized files stay included"
                    );
                    break;
                }
                oversized.push(relative);
            }
        }
        Ok(oversized)
    }

    /// Stage the whole workspace into `index` with the static + dynamic excludes
    /// (`git add -A`); the caller owns the temp index lifetime.
    ///
    /// When `reference_tree` is given (the chain tail), the index is seeded from
    /// that tree first, so `git ls-files --others` — and therefore the dynamic
    /// size cap — only sees genuinely new paths.
    pub(crate) async fn stage_index(
        &self,
        shadow: &Path,
        work_tree: &Path,
        index: &Path,
        excludes: &Path,
        reference_tree: Option<&str>,
        exclude_profile: ExcludeProfile,
    ) -> Result<()> {
        let env = self.isolated_env(shadow, work_tree, Some(index));
        // Prefer the persisted last-index (valid stat + untracked cache) over a
        // bare `read-tree` (zeroed stats → full re-hash on `add -A`). PLAN-0358.
        let last_index = shadow.join(LAST_INDEX_NAME);
        if last_index.is_file() {
            tokio::fs::copy(&last_index, index).await?;
        } else if let Some(tree) = reference_tree {
            self.run_git_checked(&["read-tree", tree], &env, None, self.call_timeout)
                .await?;
        }
        let dynamic = self
            .collect_oversized_untracked(shadow, work_tree, Some(index))
            .await?;
        // PLAN-0639 M7 (VM13 / D39-5b①): a declared root nested inside this one is
        // captured by its own shadow repo, so it must not enter this root's tree.
        // The exclusion is expressed through the same `core.excludesFile` that
        // `add -A` already honours, which keeps one exclusion implementation.
        let mut excludes_entries = dynamic;
        excludes_entries.extend(self.nested_declared_root_prefixes(work_tree));
        self.write_excludes_file(excludes, &excludes_entries, exclude_profile)
            .await?;
        let config = format!("core.excludesFile={}", normalize_path_for_git(excludes));
        self.run_git_checked(
            &["-c", &config, "add", "-A"],
            &env,
            Some(work_tree),
            self.call_timeout,
        )
        .await?;
        Ok(())
    }

    /// Persist the scratch index as the next capture's stat-cache seed.
    pub(crate) async fn save_last_index(&self, shadow: &Path, index: &Path) -> Result<()> {
        if !index.is_file() {
            return Ok(());
        }
        let last_index = shadow.join(LAST_INDEX_NAME);
        tokio::fs::copy(index, &last_index).await?;
        Ok(())
    }

    /// Stage the whole workspace into `index` and write its tree, applying the
    /// nested-repository policy (PLAN-0361): `Flatten` drops each nested repo's
    /// gitlink and stages its files as ordinary blobs (restorable per file),
    /// `Opaque` keeps the legacy gitlinks, `Reject` fails with
    /// [`CheckpointError::NestedRepoLimit`]. Returns the tree hash and the opaque
    /// nested-repo paths (always empty under `Flatten`).
    ///
    /// Both capture and restore planning go through this so the "current" tree
    /// they compare is built identically.
    ///
    /// PLAN-0641 T2.1: the third element is the discovery list (every gitlink
    /// candidate regardless of policy, depth-ascending) that feeds `nestedRepos`
    /// — internal wire only, never persisted (contract-draft F1 / D41-24).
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
        // PLAN-0641 T2.1: discovery is a fact of staging, independent of the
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

    /// PLAN-0641 T2.3 (contract F3) + task-9: read-only discovery for the
    /// on-demand endpoint. One **index-free** enumeration into a throwaway shadow
    /// (no object, index, tree or ref ever reaches the real shadow store) plus a
    /// single-level readdir for bare repos (gitlink-style discovery never lists
    /// them; design §6.1「一次 readdir 启发式」—— never a recursive walk, D41-7),
    /// then five-kind classification. Nothing is staged, so the read cost does not
    /// scale with tree content and the result is always fresh.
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

        // PLAN-0641 M2 T3.5 (B10 / D41-25): recurse into every declared root so a
        // repository nested INSIDE an already declared one still surfaces (one more
        // index-free enumeration per root — bounded by the declared-root count).
        for (_, host_path) in self.declared_roots(workspace_id) {
            let Some(prefix) = Self::workspace_relative_path(&work_tree, &host_path) else {
                continue; // the primary root itself or a path outside the tree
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

    /// PLAN-0641 T2.3/M2 T3.5 + task-9: one throwaway-shadow, **index-free**
    /// enumeration scoped to `work_tree` — embedded-repository candidates plus the
    /// one-level bare readdir (design §6.1「一次 readdir 启发式」, D41-7: never a
    /// recursive walk).
    ///
    /// Why no staging: the old probe seeded a fresh shadow with no `last-index`, so
    /// every request ran a cold `git add -A` — measured 45 s on the 1.6 GB
    /// acceptance tree and 110–115 s end-to-end across three roots, against a 15 s
    /// CP timeout. `git status --porcelain -uall` reports the same
    /// embedded-repository boundary as a `?? <dir>/` record **without hashing
    /// blobs or writing any object or index** (measured 120–907 ms on that tree,
    /// 0 objects, 80 KB shadow). It honours the same `core.excludesFile` (static +
    /// declared-root prefixes) and the work-tree `.gitignore`, so discovery parity
    /// with capture is preserved: a 19-case equivalence matrix matched 18/19, the
    /// sole difference being a `.git` directory with no commit, where `add -A`
    /// fails outright (rc=128) and `status` still reports it.
    ///
    /// No cache is introduced: every request re-reads the tree, so there is no
    /// invalidation window (a persisted staging index demonstrably keeps stale
    /// `160000` gitlinks after a nested `.git` is removed).
    async fn probe_nested_paths(&self, work_tree: &Path) -> Result<Vec<String>> {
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
        self.write_excludes_file(&excludes, &declared, ExcludeProfile::PrimaryRoot)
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

    /// T2.3 classify-only mode (contract F1 warm path, §3.1): classify explicit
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
    fn is_declared_prefix(declared_prefixes: &[String], path: &str) -> bool {
        let lowered = path.to_ascii_lowercase();
        declared_prefixes
            .iter()
            .any(|prefix| lowered == *prefix || lowered.starts_with(&format!("{prefix}/")))
    }

    /// PLAN-0641 M2 T3.5: workspace-relative POSIX prefix of a declared root's host
    /// path, or [`None`] when it IS the primary root or sits outside the tree.
    /// Windows paths are normalised before the case-insensitive comparison.
    fn workspace_relative_path(base: &Path, candidate_host: &str) -> Option<String> {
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

    /// L1 (PLAN-0361): flatten each detected nested repository into the parent
    /// index as ordinary blobs so its contents are captured and restorable per
    /// file. The repo-root gitlink is dropped and every file below is staged by
    /// path with the same exclusion semantics as the workspace (static + dynamic
    /// excludes and the workspace `.gitignore`), while any `.git` entry is skipped
    /// and never enters the shadow object store. Returns the flattened repo roots.
    async fn flatten_nested_repos(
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
            // PLAN-0639 M7 (VM13): a nested repo that is itself a declared root is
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
