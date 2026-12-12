use super::*;

impl ShadowGit {
    /// Replay pending store-mirror audit records. This is a harness entry, not a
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
