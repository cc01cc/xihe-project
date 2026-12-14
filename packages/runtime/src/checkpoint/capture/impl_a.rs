use super::*;

impl ShadowGit {
    /// Capture one explicitly selected declared root.
    ///
    /// `root_id` selects both the shadow repository
    /// (`<hostRoot>/.xihe-shadow/<rootId>.git`) and the work tree
    /// ([`Self::work_tree_for_root`]), so every declared root gets its own
    /// slice chain and is never inferred from a first/primary root.
    ///
    /// A single short-lived temp index (`GIT_INDEX_FILE`) stages the whole
    /// workspace with the usual exclusions (`add -A`), `write-tree` produces the
    /// tree hash, and — only when it differs from the chain tail — a root commit
    /// is written as `refs/xihe/slices/<epochMs>-<hash>`. A capture that detects
    /// no change writes no commit and no ref.
    ///
    /// Declared roots nested **inside** the captured root are excluded from this
    /// root's slice, because each of them is captured by its own shadow repo.
    /// Without that exclusion the parent's `add -A` would flatten the child's
    /// content, and the two chains would disagree about who owns those files.
    ///
    /// The git slice is authoritative here: a store failure only increments
    /// `store_failures` and logs. Under `Opaque` the store mirror keeps the
    /// gitlink and excludes nested contents from its entries while keeping the
    /// metadata.
    pub async fn capture(
        &self,
        workspace_id: &str,
        root_id: &str,
        run_id: &str,
        actor: &str,
        call_id: &str,
        abnormal: bool,
    ) -> Result<CaptureOutcome> {
        self.capture_for_root(workspace_id, root_id, run_id, actor, call_id, abnormal)
            .await
    }

    /// `ls-tree -r -l -z` for one tree: blob entries and nested commit roots,
    /// both sorted by path so callers get a deterministic order.
    pub(crate) async fn git_tree_snapshot(
        &self,
        env: &[(String, String)],
        tree: &str,
    ) -> Result<(Vec<GitTreeEntry>, Vec<String>)> {
        let output = self
            .run_git_checked(
                &["ls-tree", "-r", "-l", "-z", tree],
                env,
                None,
                self.call_timeout,
            )
            .await?;
        let (mut entries, mut nested_roots) = parse_git_tree_output(&output);
        entries.sort_by(|left, right| left.path.cmp(&right.path));
        nested_roots.sort();
        Ok((entries, nested_roots))
    }

    pub(crate) async fn git_tree_paths(
        &self,
        env: &[(String, String)],
        tree: &str,
        paths: &HashSet<String>,
    ) -> Result<HashMap<String, GitTreeEntry>> {
        let mut out = HashMap::new();
        for path in paths {
            let output = self
                .run_git_checked(
                    &["ls-tree", "-r", "-l", "-z", tree, "--", path.as_str()],
                    env,
                    None,
                    self.call_timeout,
                )
                .await?;
            let (entries, _) = parse_git_tree_output(&output);
            if let Some(entry) = entries.into_iter().next() {
                out.insert(entry.path.clone(), entry);
            }
        }
        Ok(out)
    }

    pub(crate) async fn git_fed_entries(
        &self,
        context: &StoreMirrorContext<'_>,
    ) -> Result<(Vec<GitTreeEntry>, Vec<String>)> {
        let cached = self
            .git_tree_cache
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .get(context.root_id)
            .cloned();
        if let Some(cached) = &cached
            && cached.tree == context.git_tree
        {
            return Ok((cached.entries.clone(), cached.nested_roots.clone()));
        }
        let can_increment = context
            .changed_paths
            .is_some_and(|paths| paths.len() <= 256)
            && context.previous_tree.is_some();
        if can_increment
            && let (Some(changed), Some(previous_tree), Some(cached)) =
                (context.changed_paths, context.previous_tree, &cached)
            && cached.tree == previous_tree
            && !changed.iter().any(|path| {
                cached
                    .nested_roots
                    .iter()
                    .any(|nested| path == nested || path.starts_with(&format!("{nested}/")))
            })
        {
            let mut entries: HashMap<String, GitTreeEntry> = cached
                .entries
                .iter()
                .cloned()
                .map(|entry| (entry.path.clone(), entry))
                .collect();
            let refreshed = self
                .git_tree_paths(context.env, context.git_tree, changed)
                .await?;
            for path in changed {
                if let Some(entry) = refreshed.get(path) {
                    entries.insert(path.clone(), entry.clone());
                } else {
                    entries.remove(path);
                }
            }
            let mut entries: Vec<GitTreeEntry> = entries.into_values().collect();
            entries.sort_by(|left, right| left.path.cmp(&right.path));
            let nested_roots = cached.nested_roots.clone();
            self.git_tree_cache
                .lock()
                .unwrap_or_else(PoisonError::into_inner)
                .insert(
                    context.root_id.to_owned(),
                    CachedGitTree {
                        tree: context.git_tree.to_owned(),
                        entries: entries.clone(),
                        nested_roots: nested_roots.clone(),
                    },
                );
            return Ok((entries, nested_roots));
        }
        let (entries, nested_roots) = self
            .git_tree_snapshot(context.env, context.git_tree)
            .await?;
        self.git_tree_cache
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .insert(
                context.root_id.to_owned(),
                CachedGitTree {
                    tree: context.git_tree.to_owned(),
                    entries: entries.clone(),
                    nested_roots: nested_roots.clone(),
                },
            );
        Ok((entries, nested_roots))
    }

    pub(crate) async fn git_changed_paths(
        &self,
        env: &[(String, String)],
        previous_tree: Option<&str>,
        tree: &str,
        entries: &[GitTreeEntry],
    ) -> Result<HashSet<String>> {
        let Some(previous_tree) = previous_tree else {
            return Ok(entries.iter().map(|entry| entry.path.clone()).collect());
        };
        if previous_tree == tree {
            return Ok(HashSet::new());
        }
        let output = self
            .run_git_checked(
                &[
                    "diff-tree",
                    "--no-commit-id",
                    "--name-only",
                    "-r",
                    "-z",
                    previous_tree,
                    tree,
                ],
                env,
                None,
                self.call_timeout,
            )
            .await?;
        Ok(output
            .split(|byte| *byte == 0)
            .filter(|path| !path.is_empty())
            .map(|path| String::from_utf8_lossy(path).replace('\\', "/"))
            .collect())
    }

    pub(crate) async fn read_git_blob(
        &self,
        env: &[(String, String)],
        tree: &str,
        path: &str,
    ) -> Result<Vec<u8>> {
        let spec = format!("{tree}:{path}");
        self.run_git_checked(
            &["cat-file", "blob", spec.as_str()],
            env,
            None,
            self.call_timeout,
        )
        .await
    }
}
