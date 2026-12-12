use super::*;

impl ShadowGit {
    pub(crate) async fn run_probe(&self) -> GitCapability {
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

    pub(crate) async fn ensure_initialized(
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
            // Persist untracked cache in the saved index so the next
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

    pub(crate) async fn write_static_excludes(
        &self,
        shadow: &Path,
        exclude_profile: ExcludeProfile,
    ) -> Result<()> {
        let mut content = String::from("# Xihe shadow checkpoint excludes\n");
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
        // bare `read-tree` (zeroed stats → full re-hash on `add -A`).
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
        // A declared root nested inside this one is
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
}
