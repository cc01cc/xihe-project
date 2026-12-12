use super::*;

impl ShadowGit {
    /// Count and wrap a self store-write failure (visibility requirement).
    pub(crate) fn store_capture_failure(&self, detail: impl Into<String>) -> CheckpointError {
        let detail = detail.into();
        self.store_failures.fetch_add(1, Ordering::SeqCst);
        warn!(store_error = "self_capture_failed", detail = %detail, "checkpoint self store capture failed");
        CheckpointError::StoreCaptureFailed { detail }
    }

    /// Backfill git-only shadow slice refs into the store.
    ///
    /// Idempotent and interruptible: refs with a sidecar mapping are skipped,
    /// the first per-ref failure stops the run (the chain stays contiguous) and
    /// the command can be re-run until `failed == 0`. The shadow is only read
    /// (`GIT_OPTIONAL_LOCKS=0`), never rewritten.
    #[cfg(test)]
    pub async fn migrate_shadow_slices_to_store(
        &self,
        workspace_id: &str,
    ) -> Result<MigrationReport> {
        let store = match &self.store {
            Some(store) => store.clone(),
            None => {
                return Err(CheckpointError::StoreFailure {
                    reason: "STORE_NOT_INITIALIZED".into(),
                    detail: "migration requires a configured store (self/dual)".into(),
                });
            }
        };
        let shadow = self.shadow_git_dir(workspace_id)?;
        let work_tree = self.work_tree(workspace_id)?;
        let mut report = MigrationReport {
            root_id: workspace_id.to_owned(),
            ..MigrationReport::default()
        };
        if !shadow.is_dir() {
            return Ok(report);
        }
        self.require_git().await?;
        let env = self.isolated_env(&shadow, &work_tree, None);
        let mut rows = self.list_slices(&env).await?;
        rows.sort_by(|left, right| left.name.cmp(&right.name));
        report.total_refs = rows.len();

        // git oid map of the previous ref in the chain (None before the first),
        // so unchanged blobs reuse the store tail and only real changes are read.
        let mut previous_oids: Option<HashMap<String, String>> = None;
        for row in &rows {
            let existing = match refs::read_ref(&store, workspace_id, &row.name) {
                Ok(existing) => existing,
                Err(error) => {
                    report.failed += 1;
                    report
                        .errors
                        .push(format!("{}: sidecar read failed: {error}", row.name));
                    break;
                }
            };
            let tree_stdout = match self
                .run_git_checked(
                    &["ls-tree", "-r", "-l", "-z", &row.name],
                    &env,
                    None,
                    self.call_timeout,
                )
                .await
            {
                Ok(stdout) => stdout,
                Err(error) => {
                    report.failed += 1;
                    report
                        .errors
                        .push(format!("{}: ls-tree failed: {error}", row.name));
                    break;
                }
            };
            let (entries, nested_roots) = parse_git_tree_output(&tree_stdout);
            let current_oids: HashMap<String, String> = entries
                .iter()
                .map(|entry| (entry.path.clone(), entry.oid.clone()))
                .collect();

            if existing.is_some() {
                // Already migrated (or mapped by preflight backfill): keep the
                // chain context for the next unmigrated ref.
                report.skipped_existing += 1;
                previous_oids = Some(current_oids);
                continue;
            }

            let mut changed_blobs: HashMap<String, Vec<u8>> = HashMap::new();
            for entry in &entries {
                let unchanged = previous_oids
                    .as_ref()
                    .is_some_and(|previous| previous.get(&entry.path) == Some(&entry.oid));
                if unchanged {
                    continue;
                }
                match self.git_blob_bytes(&env, &entry.oid).await {
                    Ok(bytes) => {
                        changed_blobs.insert(entry.path.clone(), bytes);
                    }
                    Err(error) => {
                        report.failed += 1;
                        report.errors.push(format!(
                            "{}: cat-file failed for {}: {error}",
                            row.name, entry.path
                        ));
                        break;
                    }
                }
            }
            if report.failed > 0 {
                break;
            }

            let run_id = format!("migrated-{}", row.epoch_ms);
            let result = match capture_from_git_entries(
                &store,
                workspace_id,
                Some(&run_id),
                None,
                &entries,
                &changed_blobs,
                nested_roots,
            ) {
                Ok(result) => result,
                Err(error) => {
                    report.failed += 1;
                    report
                        .errors
                        .push(format!("{}: store capture failed: {error}", row.name));
                    break;
                }
            };
            let git_tree = match self
                .rev_parse(&env, &format!("{}^{{tree}}", row.name))
                .await
            {
                Ok(Some(tree)) => tree,
                Ok(None) => {
                    report.failed += 1;
                    report.errors.push(format!("{}: ref has no tree", row.name));
                    break;
                }
                Err(error) => {
                    report.failed += 1;
                    report
                        .errors
                        .push(format!("{}: rev-parse failed: {error}", row.name));
                    break;
                }
            };
            let record = RefRecord {
                v: 1,
                root_id: workspace_id.to_owned(),
                git_ref: row.name.clone(),
                git_tree,
                store_slice_id: result.slice_id.clone(),
                store_manifest_id: result.manifest_id.clone(),
                source: "migrated".into(),
                created_at_ms: SystemTime::now()
                    .duration_since(UNIX_EPOCH)
                    .map(|duration| duration.as_millis() as u64)
                    .unwrap_or(0),
            };
            if let Err(error) = refs::write_ref(&store, &record) {
                report.failed += 1;
                report
                    .errors
                    .push(format!("{}: sidecar write failed: {error}", row.name));
                break;
            }
            info!(
                root_id = workspace_id,
                slice_ref = %row.name,
                store_slice = %result.slice_id,
                run_id,
                "migrated shadow slice into checkpoint store"
            );
            report.migrated += 1;
            previous_oids = Some(current_oids);
        }
        Ok(report)
    }

    /// Raw blob bytes from the shadow (`git cat-file blob <oid>`).
    #[cfg(test)]
    pub(crate) async fn git_blob_bytes(
        &self,
        env: &[(String, String)],
        oid: &str,
    ) -> Result<Vec<u8>> {
        let output = self
            .run_git(&["cat-file", "blob", oid], env, None, self.call_timeout)
            .await?;
        if !output.status.success() {
            return Err(CheckpointError::GitCommand {
                command: format!("cat-file blob {oid}"),
                detail: String::from_utf8_lossy(&output.stderr).trim().to_owned(),
            });
        }
        Ok(output.stdout)
    }
}
