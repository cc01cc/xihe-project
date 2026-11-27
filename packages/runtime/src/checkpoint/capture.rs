//! Slice capture: git-fed capture, dual-write into the store, dual-pending audit.
//!
//! task-1263: moved verbatim out of `checkpoint.rs` (pure split, no behaviour change).

use super::*;

impl ShadowGit {
    /// Capture the workspace as one checkpoint slice.
    ///
    /// A single short-lived temp index (`GIT_INDEX_FILE`) stages the whole
    /// workspace with the usual exclusions (`add -A`), `write-tree` produces the
    /// tree hash, and — only when it differs from the chain tail — a root commit
    /// is written as `refs/xihe/slices/<epochMs>-<hash>`. A capture that detects
    /// no change writes no commit and no ref.
    ///
    /// PLAN-0639 M7 (VM11): this is the **primary-root** form; it delegates to
    /// [`Self::capture_for_root`] with `root_id = workspace_id`, which is
    /// byte-for-byte the pre-M7 behavior (primary-root invariant
    /// `root[0].id == workspaceId`).
    pub async fn capture(
        &self,
        workspace_id: &str,
        run_id: &str,
        actor: &str,
        call_id: &str,
        abnormal: bool,
    ) -> Result<CaptureOutcome> {
        self.capture_for_root(workspace_id, workspace_id, run_id, actor, call_id, abnormal)
            .await
    }

    /// PLAN-0639 M7 (VM11): capture **one declared root** of a workspace.
    ///
    /// `root_id` selects both the shadow repository
    /// (`<hostRoot>/.xihe-shadow/<rootId>.git`) and the work tree
    /// ([`Self::work_tree_for_root`]), so a declared non-primary root gets its own
    /// slice chain instead of silently re-capturing the primary root.
    ///
    /// VM13 (D39-5b①): declared roots nested **inside** the captured root are
    /// excluded from this root's slice, because each of them is captured by its own
    /// shadow repo. Without it the parent's `add -A` would flatten/overwrite the
    /// child's content, and the two chains would disagree about who owns those
    /// files.
    /// P1 shadow write: git is authoritative, store failure only increments
    /// `store_failures` and logs. `Opaque` dual mirrors git's gitlink by
    /// excluding nested contents from store entries while keeping metadata.
    async fn git_tree_snapshot(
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

    async fn git_tree_paths(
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

    async fn git_fed_entries(
        &self,
        context: &DualWriteContext<'_>,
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

    async fn git_changed_paths(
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

    async fn read_git_blob(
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

    async fn git_fed_capture(&self, context: &DualWriteContext<'_>) -> Result<CaptureResult> {
        let (entries, nested_roots) = self.git_fed_entries(context).await?;
        let changed = match context.changed_paths {
            Some(paths) => paths.clone(),
            None => {
                self.git_changed_paths(
                    context.env,
                    context.previous_tree,
                    context.git_tree,
                    &entries,
                )
                .await?
            }
        };
        let mut changed_blobs = HashMap::new();
        for entry in &entries {
            if changed.contains(&entry.path) {
                changed_blobs.insert(
                    entry.path.clone(),
                    self.read_git_blob(context.env, context.git_tree, &entry.path)
                        .await?,
                );
            }
        }
        let Some(store) = self.store.clone() else {
            return Err(CheckpointError::Io(std::io::Error::other(
                "store disappeared during git-fed capture",
            )));
        };
        let root_id = context.root_id.to_owned();
        let run_id = context.run_id.to_owned();
        let actor = context.actor.to_owned();
        tokio::task::spawn_blocking(move || {
            capture_from_git_entries(
                &store,
                &root_id,
                Some(&run_id),
                Some(&actor),
                &entries,
                &changed_blobs,
                nested_roots,
            )
        })
        .await
        .map_err(|error| {
            CheckpointError::Io(std::io::Error::other(format!(
                "git-fed store task failed: {error}"
            )))
        })?
        .map_err(|error| CheckpointError::Io(std::io::Error::other(error.to_string())))
    }

    #[allow(clippy::needless_update)]
    pub(super) async fn dual_write_store(
        &self,
        context: DualWriteContext<'_>,
    ) -> Result<Option<CaptureResult>> {
        let workspace_id = context.workspace_id;
        let root_id = context.root_id;
        let run_id = context.run_id;
        let actor = context.actor;
        let work_tree = context.work_tree;
        let git_ms = context.git_ms;
        let is_self = self.checkpoint_storage == CheckpointStorageMode::Self_;
        if !matches!(
            self.checkpoint_storage,
            CheckpointStorageMode::Dual | CheckpointStorageMode::Self_
        ) {
            return Ok(None);
        }
        let Some(store) = self.store.clone() else {
            self.store_failures.fetch_add(1, Ordering::SeqCst);
            warn!(
                workspace_id,
                root_id,
                run_id,
                store_error = "store_not_configured",
                "checkpoint dual-write skipped"
            );
            if is_self {
                return Err(CheckpointError::StoreCaptureFailed {
                    detail: "self mode requires a configured checkpoint store".into(),
                });
            }
            return Ok(None);
        };
        let store_for_check = store.clone();
        let use_git_fed = self.nested_repo_policy == NestedRepoPolicy::Opaque;
        let started = Instant::now();
        let outcome: Result<CaptureResult> = if use_git_fed {
            self.git_fed_capture(&context).await
        } else {
            let declared_roots = self
                .declared_roots(workspace_id)
                .into_iter()
                .map(|(root, _)| root)
                .collect();
            let options = CaptureOptions {
                declared_roots,
                exclude_opaque_nested: false,
                ..CaptureOptions::default()
            };
            let root_id_owned = root_id.to_owned();
            let run_id_owned = run_id.to_owned();
            let actor_owned = actor.to_owned();
            let work_tree = work_tree.to_path_buf();
            let store_for_walk = store.clone();
            tokio::task::spawn_blocking(move || {
                capture_root_with_options(
                    &store_for_walk,
                    &work_tree,
                    &root_id_owned,
                    Some(&run_id_owned),
                    Some(&actor_owned),
                    &options,
                )
            })
            .await
            .map_err(|error| {
                CheckpointError::Io(std::io::Error::other(format!(
                    "store capture task failed: {error}"
                )))
            })
            .and_then(|result| {
                result
                    .map_err(|error| CheckpointError::Io(std::io::Error::other(error.to_string())))
            })
        };
        let store_ms = started.elapsed().as_millis() as u64;
        match outcome {
            Ok(result) => {
                info!(
                    workspace_id,
                    root_id,
                    run_id,
                    git_ms,
                    store_ms,
                    store_slice = %result.slice_id,
                    store_entries = result.entry_count,
                    blobs_new = result.blobs_new,
                    blobs_dedup = result.blobs_dedup,
                    phase_walk_ms = result.walk_ms,
                    phase_blob_ms = result.blob_write_ms,
                    phase_manifest_ms = result.manifest_ms,
                    phase_slice_ms = result.slice_write_ms,
                    phase_cache_read_ms = result.cache_read_ms,
                    phase_cache_write_ms = result.cache_write_ms,
                    phase_lock_ms = result.lock_ms,
                    phase_entries_ms = result.entries_ms,
                    phase_nested_scan_ms = result.nested_scan_ms,
                    phase_tail_read_ms = result.tail_read_ms,
                    cache_hits = result.cache_hits,
                    hashed_files = result.hashed_files,
                    store_error = "none",
                    "checkpoint dual-write completed"
                );
                let record = DualPendingRecord {
                    v: 1,
                    root_id: root_id.to_owned(),
                    run_id: run_id.to_owned(),
                    git_ref: context.git_ref.map(str::to_owned),
                    git_tree: context.git_tree.to_owned(),
                    store_slice_id: result.slice_id.clone(),
                    store_manifest_id: result.manifest_id.clone(),
                    created_at_ms: SystemTime::now()
                        .duration_since(UNIX_EPOCH)
                        .map(|duration| duration.as_millis() as u64)
                        .unwrap_or(0),
                };
                if let Err(error) = audit::write_pending(&store_for_check, &record) {
                    self.store_failures.fetch_add(1, Ordering::SeqCst);
                    warn!(
                        workspace_id,
                        root_id,
                        run_id,
                        %error,
                        "checkpoint dual-write pending audit record failed"
                    );
                }
                if let Some(git_ref) = context.git_ref {
                    let ref_record = RefRecord {
                        v: 1,
                        root_id: root_id.to_owned(),
                        git_ref: git_ref.to_owned(),
                        git_tree: context.git_tree.to_owned(),
                        store_slice_id: result.slice_id.clone(),
                        store_manifest_id: result.manifest_id.clone(),
                        source: "capture".into(),
                        created_at_ms: record.created_at_ms,
                    };
                    if let Err(error) = refs::write_ref(&store_for_check, &ref_record) {
                        self.store_failures.fetch_add(1, Ordering::SeqCst);
                        warn!(
                            workspace_id,
                            root_id,
                            run_id,
                            %error,
                            "checkpoint ref sidecar write failed; store slice is unmapped"
                        );
                        if is_self {
                            return Err(CheckpointError::StoreCaptureFailed {
                                detail: format!(
                                    "store slice {} written but refs sidecar failed: {error}",
                                    result.slice_id
                                ),
                            });
                        }
                    }
                }
                Ok(Some(result))
            }
            Err(error) => {
                self.store_failures.fetch_add(1, Ordering::SeqCst);
                warn!(
                    workspace_id,
                    root_id,
                    run_id,
                    git_ms,
                    store_ms,
                    store_error = "capture_failed",
                    "checkpoint dual-write failed; git slice remains authoritative"
                );
                debug!(%error, "checkpoint dual-write error detail");
                if is_self {
                    return Err(CheckpointError::StoreCaptureFailed {
                        detail: error.to_string(),
                    });
                }
                Ok(None)
            }
        }
    }

    #[allow(dead_code)]
    async fn check_store_git_consistency(
        &self,
        context: &DualWriteContext<'_>,
        store: &Store,
        result: &CaptureResult,
    ) {
        let workspace_id = context.workspace_id;
        let root_id = context.root_id;
        let run_id = context.run_id;
        let git_tree = context.git_tree;
        let env = context.env;
        let manifest_path = store.manifest_path(&result.manifest_id);
        let store_manifest = match std::fs::read(&manifest_path)
            .ok()
            .map(|bytes| Manifest::parse(&bytes))
        {
            Some(Ok(manifest)) => manifest,
            _ => {
                warn!(
                    workspace_id,
                    root_id,
                    run_id,
                    kind = "path_set",
                    path = "<manifest>",
                    expected = "readable store manifest",
                    actual = "unreadable",
                    "store-git-mismatch"
                );
                return;
            }
        };
        let output = match self
            .run_git_checked(
                &["ls-tree", "-r", "-l", "-z", git_tree],
                env,
                None,
                self.call_timeout,
            )
            .await
        {
            Ok(output) => output,
            Err(error) => {
                debug!(%error, "store-git consistency check skipped: ls-tree failed");
                return;
            }
        };
        let mut git_entries: HashMap<String, (String, u64)> = HashMap::new();
        for record in output.split(|byte| *byte == 0) {
            if record.is_empty() {
                continue;
            }
            let Some(tab) = record.iter().position(|byte| *byte == b'\t') else {
                continue;
            };
            let header = String::from_utf8_lossy(&record[..tab]);
            let path = String::from_utf8_lossy(&record[tab + 1..]).replace('\\', "/");
            let mut fields = header.split_whitespace();
            let mode = fields.next().unwrap_or_default();
            let kind = fields.next().unwrap_or_default();
            let _oid = fields.next();
            let size = fields.next().unwrap_or("-");
            if kind != "blob" {
                continue;
            }
            if result.nested_roots.contains(&path) {
                continue;
            }
            let Ok(size) = size.parse::<u64>() else {
                continue;
            };
            git_entries.insert(path, (mode.to_owned(), size));
        }

        if git_entries.len() != store_manifest.entries.len() {
            let path = git_entries
                .keys()
                .find(|path| {
                    !store_manifest
                        .entries
                        .iter()
                        .any(|entry| entry.path == **path)
                })
                .cloned()
                .unwrap_or_else(|| "<set>".to_owned());
            warn!(
                workspace_id,
                root_id,
                run_id,
                kind = "count",
                path = %path,
                expected = git_entries.len(),
                actual = store_manifest.entries.len(),
                "store-git-mismatch"
            );
        }

        for entry in &store_manifest.entries {
            let expected_mode = match entry.mode {
                FileMode::Regular => "100644",
                FileMode::Executable => "100755",
                FileMode::Symlink => "120000",
            };
            match git_entries.get(&entry.path) {
                Some((mode, size)) => {
                    if mode != expected_mode {
                        warn!(
                            workspace_id,
                            root_id,
                            run_id,
                            kind = "path_set",
                            path = %entry.path,
                            expected = expected_mode,
                            actual = %mode,
                            "store-git-mismatch"
                        );
                    }
                    if *size != entry.size {
                        warn!(
                            workspace_id,
                            root_id,
                            run_id,
                            kind = "size",
                            path = %entry.path,
                            expected = *size,
                            actual = entry.size,
                            "store-git-mismatch"
                        );
                    }
                }
                None => warn!(
                    workspace_id,
                    root_id,
                    run_id,
                    kind = "path_set",
                    path = %entry.path,
                    expected = "present in git tree",
                    actual = "missing",
                    "store-git-mismatch"
                ),
            }
        }
        for path in git_entries.keys() {
            if !store_manifest
                .entries
                .iter()
                .any(|entry| entry.path == *path)
            {
                warn!(
                    workspace_id,
                    root_id,
                    run_id,
                    kind = "path_set",
                    path = %path,
                    expected = "present in store manifest",
                    actual = "missing",
                    "store-git-mismatch"
                );
            }
        }
    }

    /// Replay pending dual-write audit records. This is a harness entry, not a
    /// product CLI: capture never performs this synchronous comparison.
    #[cfg(test)]
    pub async fn audit_dual_pending(
        &self,
        root_filter: Option<&str>,
        run_filter: Option<&str>,
    ) -> Result<AuditReport> {
        let Some(store) = self.store.clone() else {
            return Err(CheckpointError::Io(std::io::Error::other(
                "audit requires a configured checkpoint store",
            )));
        };
        let pending =
            audit::list_pending(&store, root_filter, run_filter).map_err(CheckpointError::Io)?;
        let mut report = AuditReport::default();
        for (_path, record) in pending {
            report.audited += 1;
            let shadow = self.shadow_git_dir(&record.root_id)?;
            let work_tree = self.work_tree_for_root(&record.root_id)?;
            let env = self.isolated_env(&shadow, &work_tree, None);
            let (git_entries, _) = self.git_tree_snapshot(&env, &record.git_tree).await?;
            let manifest_bytes = std::fs::read(store.manifest_path(&record.store_manifest_id))
                .map_err(CheckpointError::Io)?;
            let manifest = Manifest::parse(&manifest_bytes).map_err(|error| {
                CheckpointError::Io(std::io::Error::other(format!(
                    "audit manifest parse failed: {error}"
                )))
            })?;
            let mut expected = BTreeMap::new();
            for entry in git_entries {
                expected.insert(entry.path, (entry.mode.as_str(), entry.size));
            }
            let mut actual = BTreeMap::new();
            for entry in &manifest.entries {
                actual.insert(entry.path.clone(), (entry.mode.as_str(), entry.size));
            }
            let mut findings = Vec::new();
            if expected.len() != actual.len() {
                findings.push(AuditFinding {
                    kind: "count",
                    path: String::new(),
                    expected: expected.len().to_string(),
                    actual: actual.len().to_string(),
                });
            }
            for path in expected.keys().chain(actual.keys()) {
                match (expected.get(path), actual.get(path)) {
                    (Some(expected), Some(actual)) if expected != actual => {
                        findings.push(AuditFinding {
                            kind: "size",
                            path: path.clone(),
                            expected: format!("{}:{}", expected.0, expected.1),
                            actual: format!("{}:{}", actual.0, actual.1),
                        });
                    }
                    (None, Some(actual)) => findings.push(AuditFinding {
                        kind: "path_set",
                        path: path.clone(),
                        expected: "absent".to_string(),
                        actual: format!("{}:{}", actual.0, actual.1),
                    }),
                    (Some(expected), None) => findings.push(AuditFinding {
                        kind: "path_set",
                        path: path.clone(),
                        expected: format!("{}:{}", expected.0, expected.1),
                        actual: "absent".to_string(),
                    }),
                    _ => {}
                }
            }
            findings.sort_by(|left, right| {
                left.path
                    .cmp(&right.path)
                    .then_with(|| left.kind.cmp(right.kind))
            });
            findings.dedup();
            if findings.is_empty() {
                audit::move_to_done(&store, &record).map_err(CheckpointError::Io)?;
                report.passed += 1;
            } else {
                audit::write_failure(&store, &record, &findings).map_err(CheckpointError::Io)?;
                report.failed += 1;
                report.findings.extend(findings);
            }
        }
        Ok(report)
    }
}
