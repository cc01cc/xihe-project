use super::*;

impl ShadowGit {
    /// Paths (workspace-relative) the current excludes mark as ignored, via a
    /// single batched `git check-ignore` against the same excludesFile used by
    /// `add -A` (static + dynamic) plus any in-tree `.gitignore`.
    pub(crate) async fn ignored_paths(
        &self,
        env: &[(String, String)],
        excludes: &Path,
        work_tree: &Path,
        paths: &[String],
    ) -> Result<std::collections::HashSet<String>> {
        let mut payload = Vec::new();
        for path in paths {
            payload.extend_from_slice(path.as_bytes());
            payload.push(0);
        }
        let config = format!("core.excludesFile={}", normalize_path_for_git(excludes));
        let output = self
            .run_git_with_stdin(
                &["-c", &config, "check-ignore", "--no-index", "-z", "--stdin"],
                env,
                Some(work_tree),
                &payload,
                self.call_timeout,
            )
            .await?;
        // Exit code 1 means "nothing ignored" (not an error); 0 means matches.
        if !output.status.success() && output.status.code() != Some(1) {
            return Err(CheckpointError::GitCommand {
                command: "check-ignore".to_string(),
                detail: String::from_utf8_lossy(&output.stderr).trim().to_string(),
            });
        }
        let mut ignored = std::collections::HashSet::new();
        for raw in output.stdout.split(|byte| *byte == 0) {
            if raw.is_empty() {
                continue;
            }
            ignored.insert(String::from_utf8_lossy(raw).into_owned());
        }
        Ok(ignored)
    }
    pub(crate) async fn hash_object_file(
        &self,
        env: &[(String, String)],
        path: &Path,
    ) -> Result<String> {
        let normalized = normalize_path_for_git(path);
        let stdout = self
            .run_git_checked(
                &["hash-object", "-w", "--no-filters", &normalized],
                env,
                None,
                self.call_timeout,
            )
            .await?;
        Ok(String::from_utf8_lossy(&stdout).trim().to_string())
    }
    pub(crate) async fn hash_object_stdin(
        &self,
        env: &[(String, String)],
        content: &[u8],
    ) -> Result<String> {
        let output = self
            .run_git_with_stdin(
                &["hash-object", "-w", "--no-filters", "-t", "blob", "--stdin"],
                env,
                None,
                content,
                self.call_timeout,
            )
            .await?;
        if !output.status.success() {
            return Err(CheckpointError::GitCommand {
                command: "hash-object".to_string(),
                detail: String::from_utf8_lossy(&output.stderr).trim().to_string(),
            });
        }
        Ok(String::from_utf8_lossy(&output.stdout).trim().to_string())
    }
    pub(crate) async fn update_index_cacheinfo(
        &self,
        env: &[(String, String)],
        mode: &str,
        oid: &str,
        path: &str,
    ) -> Result<()> {
        self.run_git_checked(
            &["update-index", "--add", "--cacheinfo", mode, oid, path],
            env,
            None,
            self.call_timeout,
        )
        .await?;
        Ok(())
    }

    pub(crate) async fn write_tree(&self, env: &[(String, String)]) -> Result<String> {
        let stdout = self
            .run_git_checked(&["write-tree"], env, None, self.call_timeout)
            .await?;
        Ok(String::from_utf8_lossy(&stdout).trim().to_string())
    }
    pub(crate) async fn staged_gitlinks(&self, env: &[(String, String)]) -> Result<Vec<String>> {
        let stdout = self
            .run_git_checked(&["ls-files", "--stage", "-z"], env, None, self.call_timeout)
            .await?;
        Ok(parse_staged_gitlinks(&stdout))
    }

    pub(crate) async fn commit_tree(
        &self,
        env: &[(String, String)],
        tree: &str,
        parent: Option<&str>,
        message: &str,
    ) -> Result<String> {
        let mut args = vec!["commit-tree", tree];
        if let Some(parent) = parent {
            args.push("-p");
            args.push(parent);
        }
        args.push("-m");
        args.push(message);
        let stdout = self
            .run_git_checked(&args, env, None, self.call_timeout)
            .await?;
        Ok(String::from_utf8_lossy(&stdout).trim().to_string())
    }

    pub(crate) async fn update_ref(
        &self,
        env: &[(String, String)],
        name: &str,
        commit: &str,
    ) -> Result<()> {
        self.run_git_checked(&["update-ref", name, commit], env, None, self.call_timeout)
            .await?;
        Ok(())
    }

    pub(crate) async fn rev_parse(
        &self,
        env: &[(String, String)],
        reference: &str,
    ) -> Result<Option<String>> {
        let output = self
            .run_git(
                &["rev-parse", "--verify", "--quiet", reference],
                env,
                None,
                self.call_timeout,
            )
            .await?;
        if !output.status.success() {
            return Ok(None);
        }
        let value = String::from_utf8_lossy(&output.stdout).trim().to_string();
        Ok((!value.is_empty()).then_some(value))
    }

    /// Change set between two trees (`--no-renames`, so statuses stay M/A/D).
    pub(crate) async fn changed_files_for(
        &self,
        env: &[(String, String)],
        from_tree: &str,
        to_tree: &str,
    ) -> Result<Vec<ChangedFile>> {
        let stdout = self
            .run_git_checked(
                &[
                    "diff",
                    "--name-status",
                    "--no-renames",
                    "-z",
                    from_tree,
                    to_tree,
                ],
                env,
                None,
                self.call_timeout,
            )
            .await?;
        parse_name_status_z(&stdout)
    }

    /// Read-only porcelain status of the user repository (dual-diff "待提交" side).
    ///
    /// Never mutates the user repository: global/system config is nulled,
    /// `--no-optional-locks` / `GIT_OPTIONAL_LOCKS=0` suppress index refreshes and
    /// `core.hooksPath` points at the shadow's empty hooks directory, so no user or
    /// global hook can execute. A workspace without `.git` reports
    /// `is_repository: false` without spawning git; a missing workspace directory is
    /// an explicit [`CheckpointError::WorkspaceMissing`] (no silent degradation).
    pub async fn workspace_git_status(&self, workspace_id: &str) -> Result<WorkspaceGitStatus> {
        let work_tree = self.work_tree(workspace_id)?;
        if !work_tree.is_dir() {
            return Err(CheckpointError::WorkspaceMissing(normalize_path_for_git(
                &work_tree,
            )));
        }
        let Some(git_dir) = resolve_user_git_dir(&work_tree).await else {
            return Ok(WorkspaceGitStatus {
                is_repository: false,
                entries: Vec::new(),
            });
        };
        self.require_git().await?;
        let mut env = self.null_config_env();
        env.push(("GIT_DIR".to_string(), normalize_path_for_git(&git_dir)));
        env.push((
            "GIT_WORK_TREE".to_string(),
            normalize_path_for_git(&work_tree),
        ));
        env.push(("GIT_OPTIONAL_LOCKS".to_string(), "0".to_string()));
        env.push(("GIT_TERMINAL_PROMPT".to_string(), "0".to_string()));
        let hooks = self.shadow_git_dir(workspace_id)?.join("empty-hooks");
        let hooks_config = format!("core.hooksPath={}", normalize_path_for_git(&hooks));
        let stdout = self
            .run_git_checked(
                &[
                    "-c",
                    &hooks_config,
                    "status",
                    "--porcelain=v1",
                    "-z",
                    "--untracked-files=all",
                ],
                &env,
                None,
                self.call_timeout,
            )
            .await?;
        Ok(WorkspaceGitStatus {
            is_repository: true,
            entries: parse_porcelain_status_z(&stdout),
        })
    }

    /// Read-only unified diff of the user repository.
    ///
    /// Pathspecs are workspace-relative and validated by [`normalize_user_git_path`]
    /// (absolute/UNC/drive/`..`/NUL/empty rejected), then passed after `--`. The
    /// process cwd is the user work tree because git resolves pathspecs relative to
    /// cwd. Like `git-status` it runs with nulled global/system config, the user
    /// repo as `GIT_DIR`, no `GIT_INDEX_FILE`, and the shadow's `empty-hooks` as
    /// `core.hooksPath`; `--no-ext-diff --no-textconv` keep configured diff
    /// drivers/textconv from executing and `core.quotepath=false` keeps UTF-8 paths
    /// readable. A workspace without a `.git` marker reports `is_repository: false`
    /// without spawning git; a missing workspace directory stays an explicit
    /// [`CheckpointError::WorkspaceMissing`].
    pub async fn workspace_git_diff(
        &self,
        workspace_id: &str,
        paths: &[String],
    ) -> Result<WorkspaceGitDiff> {
        let paths = normalize_user_git_paths(paths)?;
        let work_tree = self.work_tree(workspace_id)?;
        if !work_tree.is_dir() {
            return Err(CheckpointError::WorkspaceMissing(normalize_path_for_git(
                &work_tree,
            )));
        }
        let Some(git_dir) = resolve_user_git_dir(&work_tree).await else {
            return Ok(WorkspaceGitDiff {
                is_repository: false,
                patch: String::new(),
                truncated: false,
                patch_bytes: 0,
            });
        };
        self.require_git().await?;
        let env = self.user_repo_read_envs(&git_dir, &work_tree);
        let hooks = self.shadow_git_dir(workspace_id)?.join("empty-hooks");
        let hooks_config = format!("core.hooksPath={}", normalize_path_for_git(&hooks));
        let quotepath_config = "core.quotepath=false".to_string();
        let mut args: Vec<&str> = vec![
            "-c",
            &hooks_config,
            "-c",
            &quotepath_config,
            "diff",
            "--no-ext-diff",
            "--no-textconv",
            "--no-color",
            "--patch",
            "--",
        ];
        args.extend(paths.iter().map(String::as_str));
        let stdout = self
            .run_git_checked(&args, &env, Some(work_tree.as_path()), self.call_timeout)
            .await?;
        Ok(bounded_git_diff_patch(stdout))
    }

    /// Shared read-only user-repository environment: nulled
    /// global/system config first, then the user repo as `GIT_DIR` / `GIT_WORK_TREE`
    /// with optional locks and terminal prompts disabled. Never sets
    /// `GIT_INDEX_FILE` and never points `GIT_DIR` at the shadow repository.
    pub(crate) fn user_repo_read_envs(
        &self,
        git_dir: &Path,
        work_tree: &Path,
    ) -> Vec<(String, String)> {
        let mut env = self.null_config_env();
        env.push(("GIT_DIR".to_string(), normalize_path_for_git(git_dir)));
        env.push((
            "GIT_WORK_TREE".to_string(),
            normalize_path_for_git(work_tree),
        ));
        env.push(("GIT_OPTIONAL_LOCKS".to_string(), "0".to_string()));
        env.push(("GIT_TERMINAL_PROMPT".to_string(), "0".to_string()));
        env
    }
}
