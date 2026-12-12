use super::*;

impl ShadowGit {
    /// Read-only newest-first commit window of the user repository.
    ///
    /// `limit` is validated to `1..=200` (the HTTP default is 20) and probed with
    /// `limit + 1`, so `truncated: true` means exactly "more commits matched than
    /// `limit`" — never "this is the whole repository history". `range` must be a
    /// two-dot `A..B` whose sides resolve to commits via
    /// `rev-parse --verify <rev>^{commit}`; a single rev, `--all` or `...` is a
    /// client error (400), not a 503. Records are NUL-separated (`-z` plus
    /// `%x00` field separators) because a commit message may legally contain
    /// `0x1e`/`0x1f`; `%s` flattens the subject to one line, and any control
    /// character left in `author`/`subject` is replaced with a space. Environment
    /// and `.git` handling are shared with [`Self::workspace_git_diff`]; an
    /// un-born `HEAD` (fresh `git init`) and a non-Git workspace return an empty
    /// window instead of a failure.
    pub async fn workspace_git_log(
        &self,
        workspace_id: &str,
        limit: usize,
        paths: &[String],
        range: Option<&str>,
    ) -> Result<WorkspaceGitLog> {
        validate_git_log_limit(limit)?;
        let paths = normalize_user_git_paths(paths)?;
        let range_sides = match range {
            Some(raw) => Some((raw, validate_git_log_range(raw)?)),
            None => None,
        };
        let work_tree = self.work_tree(workspace_id)?;
        if !work_tree.is_dir() {
            return Err(CheckpointError::WorkspaceMissing(normalize_path_for_git(
                &work_tree,
            )));
        }
        let Some(git_dir) = resolve_user_git_dir(&work_tree).await else {
            return Ok(WorkspaceGitLog {
                is_repository: false,
                entries: Vec::new(),
                truncated: false,
            });
        };
        self.require_git().await?;
        let env = self.user_repo_read_envs(&git_dir, &work_tree);
        if self.user_repo_head_commit(&env, &work_tree).await.is_none() {
            return Ok(WorkspaceGitLog {
                is_repository: true,
                entries: Vec::new(),
                truncated: false,
            });
        }
        if let Some((raw, (left, right))) = range_sides {
            for rev in [format!("{left}^{{commit}}"), format!("{right}^{{commit}}")] {
                match self
                    .run_git_checked(
                        &["rev-parse", "--verify", "--quiet", &rev],
                        &env,
                        Some(work_tree.as_path()),
                        self.call_timeout,
                    )
                    .await
                {
                    Ok(_) => {}
                    Err(CheckpointError::GitCommand { detail, .. }) => {
                        return Err(CheckpointError::InvalidIdentifier {
                            kind: "git log range",
                            value: raw.to_string(),
                            detail: format!("range must name two resolvable commits: {detail}"),
                        });
                    }
                    Err(other) => return Err(other),
                }
            }
        }
        let probe = limit + 1;
        let hooks = self.shadow_git_dir(workspace_id)?.join("empty-hooks");
        let mut args: Vec<String> = vec![
            "-c".to_string(),
            format!("core.hooksPath={}", normalize_path_for_git(&hooks)),
            "-c".to_string(),
            "log.showSignature=false".to_string(),
            "log".to_string(),
            "--no-color".to_string(),
            "-z".to_string(),
            "-n".to_string(),
            probe.to_string(),
            "--format=%H%x00%h%x00%an%x00%aI%x00%s".to_string(),
        ];
        if let Some((_, (left, right))) = range_sides {
            args.push(format!("{left}..{right}"));
        }
        args.push("--".to_string());
        args.extend(paths.iter().cloned());
        let arg_refs: Vec<&str> = args.iter().map(String::as_str).collect();
        let stdout = self
            .run_git_checked(
                &arg_refs,
                &env,
                Some(work_tree.as_path()),
                self.call_timeout,
            )
            .await?;
        let mut entries = parse_git_log_entries(&stdout)?;
        let truncated = entries.len() > limit;
        entries.truncate(limit);
        Ok(WorkspaceGitLog {
            is_repository: true,
            entries,
            truncated,
        })
    }

    /// `HEAD^{commit}` of the user repository, or `None` on an un-born branch
    /// (fresh `git init`), which `git log` would otherwise treat as exit 128.
    async fn user_repo_head_commit(
        &self,
        env: &[(String, String)],
        work_tree: &Path,
    ) -> Option<String> {
        let output = self
            .run_git_checked(
                &["rev-parse", "--verify", "--quiet", "HEAD^{commit}"],
                env,
                Some(work_tree),
                self.call_timeout,
            )
            .await
            .ok()?;
        Some(String::from_utf8_lossy(&output).trim().to_string())
    }

    /// `branch` + short `HEAD` only; the dirty list stays out of this projection.
    pub async fn workspace_git_facts(&self, workspace_id: &str) -> Result<WorkspaceGitFacts> {
        let work_tree = self.work_tree(workspace_id)?;
        if !work_tree.is_dir() {
            return Err(CheckpointError::WorkspaceMissing(normalize_path_for_git(
                &work_tree,
            )));
        }
        let Some(git_dir) = resolve_user_git_dir(&work_tree).await else {
            return Ok(WorkspaceGitFacts {
                is_repository: false,
                branch: None,
                head: None,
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
        let branch_out = self
            .run_git_checked(
                &["-c", &hooks_config, "rev-parse", "--abbrev-ref", "HEAD"],
                &env,
                None,
                self.call_timeout,
            )
            .await?;
        let head_out = self
            .run_git_checked(
                &["-c", &hooks_config, "rev-parse", "--short", "HEAD"],
                &env,
                None,
                self.call_timeout,
            )
            .await?;
        let branch = String::from_utf8_lossy(&branch_out).trim().to_string();
        let head = String::from_utf8_lossy(&head_out).trim().to_string();
        Ok(WorkspaceGitFacts {
            is_repository: true,
            branch: if branch.is_empty() || branch == "HEAD" {
                None
            } else {
                Some(branch)
            },
            head: if head.is_empty() { None } else { Some(head) },
        })
    }

    /// Shared with the restore-side nested-repo probe (`checkpoint_revert`).
    pub(crate) fn null_config_env(&self) -> Vec<(String, String)> {
        let mut env = platform_env();
        env.push(("GIT_CONFIG_GLOBAL".to_string(), null_device().to_string()));
        env.push(("GIT_CONFIG_SYSTEM".to_string(), null_device().to_string()));
        env
    }

    pub(crate) fn isolated_env(
        &self,
        shadow: &Path,
        work_tree: &Path,
        index: Option<&Path>,
    ) -> Vec<(String, String)> {
        let mut env = self.null_config_env();
        env.push(("GIT_DIR".to_string(), absolute_for_git(shadow)));
        env.push(("GIT_WORK_TREE".to_string(), absolute_for_git(work_tree)));
        env.push(("GIT_ATTR_NOSYSTEM".to_string(), "1".to_string()));
        env.push(("GIT_OPTIONAL_LOCKS".to_string(), "0".to_string()));
        env.push(("GIT_TERMINAL_PROMPT".to_string(), "0".to_string()));
        if let Some(index) = index {
            env.push(("GIT_INDEX_FILE".to_string(), absolute_for_git(index)));
        }
        env
    }
    pub(crate) async fn run_git(
        &self,
        args: &[&str],
        envs: &[(String, String)],
        cwd: Option<&Path>,
        timeout: Duration,
    ) -> Result<GitOutput> {
        let mut command = Command::new(&self.git_binary);
        command.arg("--no-optional-locks");
        command.args(args);
        command.env_clear();
        for (key, value) in envs {
            command.env(key, value);
        }
        if let Some(dir) = cwd {
            command.current_dir(dir);
        }
        command.stdin(Stdio::null());
        command.stdout(Stdio::piped());
        command.stderr(Stdio::piped());
        command.kill_on_drop(true);
        #[cfg(windows)]
        {
            // No console window for host Git (same flag as
            // `process_guard::hide_console_window`).
            command.creation_flags(0x0800_0000);
        }
        let child = command.spawn().map_err(|error| {
            CheckpointError::GitUnavailable(format!(
                "failed to spawn git ({}): {error}",
                self.git_binary
            ))
        })?;
        let output = match tokio::time::timeout(timeout, child.wait_with_output()).await {
            Ok(result) => result?,
            Err(_) => {
                return Err(CheckpointError::GitCommand {
                    command: args.join(" "),
                    detail: format!("timed out after {timeout:?}"),
                });
            }
        };
        Ok(GitOutput {
            status: output.status,
            stdout: output.stdout,
            stderr: output.stderr,
        })
    }

    /// Run git with a byte payload piped to stdin (`hash-object`
    /// for symlink targets and `check-ignore` for batched ignore checks). The
    /// payload is written on a separate task so a full stdout pipe cannot
    /// deadlock the writer.
    pub(crate) async fn run_git_with_stdin(
        &self,
        args: &[&str],
        envs: &[(String, String)],
        cwd: Option<&Path>,
        stdin_bytes: &[u8],
        timeout: Duration,
    ) -> Result<GitOutput> {
        use tokio::io::AsyncWriteExt;

        let mut command = Command::new(&self.git_binary);
        command.arg("--no-optional-locks");
        command.args(args);
        command.env_clear();
        for (key, value) in envs {
            command.env(key, value);
        }
        if let Some(dir) = cwd {
            command.current_dir(dir);
        }
        command.stdin(Stdio::piped());
        command.stdout(Stdio::piped());
        command.stderr(Stdio::piped());
        command.kill_on_drop(true);
        #[cfg(windows)]
        {
            // No console window for host Git (same flag as
            // `process_guard::hide_console_window`).
            command.creation_flags(0x0800_0000);
        }
        let mut child = command.spawn().map_err(|error| {
            CheckpointError::GitUnavailable(format!(
                "failed to spawn git ({}): {error}",
                self.git_binary
            ))
        })?;
        if let Some(mut stdin) = child.stdin.take() {
            let payload = stdin_bytes.to_vec();
            tokio::spawn(async move {
                let _ = stdin.write_all(&payload).await;
                let _ = stdin.shutdown().await;
            });
        }
        let output = match tokio::time::timeout(timeout, child.wait_with_output()).await {
            Ok(result) => result?,
            Err(_) => {
                return Err(CheckpointError::GitCommand {
                    command: args.join(" "),
                    detail: format!("timed out after {timeout:?}"),
                });
            }
        };
        Ok(GitOutput {
            status: output.status,
            stdout: output.stdout,
            stderr: output.stderr,
        })
    }

    pub(crate) async fn run_git_checked(
        &self,
        args: &[&str],
        envs: &[(String, String)],
        cwd: Option<&Path>,
        timeout: Duration,
    ) -> Result<Vec<u8>> {
        let output = self.run_git(args, envs, cwd, timeout).await?;
        if !output.status.success() {
            return Err(CheckpointError::GitCommand {
                command: args.join(" "),
                detail: format!(
                    "exit code {:?}: {}",
                    output.status.code(),
                    String::from_utf8_lossy(&output.stderr).trim()
                ),
            });
        }
        if !output.stderr.is_empty() {
            debug!(
                command = %args.join(" "),
                stderr = %String::from_utf8_lossy(&output.stderr).trim(),
                "git stderr"
            );
        }
        Ok(output.stdout)
    }
}
