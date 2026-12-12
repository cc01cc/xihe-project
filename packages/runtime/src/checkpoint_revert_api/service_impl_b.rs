use super::*;

impl CheckpointService {
    pub(crate) fn self_restore_preview(
        &self,
        workspace_id: &str,
        root_id: &str,
        slice_ref: &str,
        path_prefix: Option<&str>,
        paths: &[String],
    ) -> Result<RestorePreviewOutcome, RestoreFailure> {
        let store = self.self_store()?;
        let record = self.self_ref(&store, workspace_id, root_id, slice_ref)?;
        let work_tree = self.self_work_tree(&record)?;
        let options = FullRestoreOptions {
            path_prefix: path_prefix.map(str::to_owned),
            paths: paths.to_vec(),
            ..FullRestoreOptions::default()
        };
        let preview = restore_full::preview_full(
            &store,
            &record.root_id,
            &record.store_slice_id,
            &work_tree,
            &options,
        )
        .map_err(Self::self_full_restore_failure)?;
        let mut entries = Vec::new();
        let mut counts = RestorePreviewCounts::default();
        for entry in &preview.entries {
            let action = match entry.action {
                restore_full::FullRestoreAction::Restore => RestoreAction::Restore,
                restore_full::FullRestoreAction::Delete => RestoreAction::Delete,
            };
            let state = match entry.state {
                FullRestoreState::Execute => RestoreEntryState::Execute,
                FullRestoreState::SkippedModified | FullRestoreState::AlreadyAbsent => {
                    RestoreEntryState::Noop
                }
            };
            match action {
                RestoreAction::Restore => counts.restore += 1,
                RestoreAction::Delete => counts.delete += 1,
            }
            entries.push(RestorePreviewEntry {
                path: entry.path.clone(),
                action: action.as_str().to_string(),
                state: match state {
                    RestoreEntryState::Execute => "execute",
                    RestoreEntryState::Noop => "noop",
                    RestoreEntryState::TypeConflict => "type_conflict",
                }
                .to_string(),
                reason: entry.detail.clone(),
            });
        }
        let truncated = entries.len() > MAX_PREVIEW_ENTRIES;
        entries.truncate(MAX_PREVIEW_ENTRIES);
        Ok(RestorePreviewOutcome {
            slice_ref: slice_ref.to_owned(),
            counts,
            entries,
            truncated,
            // Self/store previews never probe user repos; nested-repo gates are git-path-only.
            nested_repo_affected: Vec::new(),
        })
    }

    pub(crate) fn self_restore_execute(
        &self,
        workspace_id: &str,
        root_id: &str,
        slice_ref: &str,
        _acknowledge_type_changes: &[String],
        path_prefix: Option<&str>,
        paths: &[String],
    ) -> Result<RestoreExecuteOutcome, RestoreFailure> {
        let store = self.self_store()?;
        let record = self.self_ref(&store, workspace_id, root_id, slice_ref)?;
        let work_tree = self.self_work_tree(&record)?;
        let options = FullRestoreOptions {
            path_prefix: path_prefix.map(str::to_owned),
            paths: paths.to_vec(),
            ..FullRestoreOptions::default()
        };
        let preview = restore_full::preview_full(
            &store,
            &record.root_id,
            &record.store_slice_id,
            &work_tree,
            &options,
        )
        .map_err(Self::self_full_restore_failure)?;
        let stats = if !paths.is_empty() {
            restore_full::restore_paths(
                &store,
                &record.root_id,
                &record.store_slice_id,
                &work_tree,
                paths,
                &options,
            )
        } else if let Some(prefix) = path_prefix {
            restore_full::restore_path(
                &store,
                &record.root_id,
                &record.store_slice_id,
                &work_tree,
                prefix,
                &options,
            )
        } else {
            restore_full::restore_full(
                &store,
                &record.root_id,
                &record.store_slice_id,
                &work_tree,
                &options,
            )
        }
        .map_err(Self::self_full_restore_failure)?;
        let mut entries = Vec::new();
        let mut suspects = Vec::new();
        for entry in preview.entries {
            let action = match entry.action {
                restore_full::FullRestoreAction::Restore => RestoreAction::Restore,
                restore_full::FullRestoreAction::Delete => RestoreAction::Delete,
            };
            let (outcome, reason) = match entry.state {
                FullRestoreState::Execute => match action {
                    RestoreAction::Restore => (RestoreItemOutcome::Restored, None),
                    RestoreAction::Delete => (RestoreItemOutcome::Deleted, None),
                },
                FullRestoreState::SkippedModified => {
                    suspects.push(entry.path.clone());
                    (RestoreItemOutcome::Suspect, entry.detail.clone())
                }
                FullRestoreState::AlreadyAbsent => {
                    (RestoreItemOutcome::Failed, entry.detail.clone())
                }
            };
            entries.push(RestoreItemResult {
                path: entry.path,
                action,
                outcome,
                reason,
            });
        }
        let result = RestoreResult {
            slice_ref: slice_ref.to_owned(),
            commit: record.git_tree.clone(),
            entries,
            counts: RestoreResultCounts {
                restored: stats.restored,
                deleted: stats.deleted,
                failed: stats.skipped_already_absent,
            },
            duration_ms: stats.duration_ms,
            suspects,
            nested_repo_affected: Vec::new(),
        };
        Ok(project_execute(result))
    }

    pub(crate) fn self_slice_blob(
        &self,
        workspace_id: &str,
        root_id: &str,
        slice_ref: &str,
        path: &str,
    ) -> Result<BlobOutcome, BlobFailure> {
        let store = self
            .self_store()
            .map_err(|failure| BlobFailure::Unavailable {
                reason: "STORE_NOT_INITIALIZED".into(),
                detail: format!("{failure:?}"),
            })?;
        let record = self
            .self_ref(&store, workspace_id, root_id, slice_ref)
            .map_err(|failure| BlobFailure::Unavailable {
                reason: "STORE_SLICE_UNMAPPED".into(),
                detail: format!("{failure:?}"),
            })?;
        let manifest_bytes = std::fs::read(store.manifest_path(&record.store_manifest_id))
            .map_err(|error| BlobFailure::NotFound {
                detail: error.to_string(),
            })?;
        let manifest = Manifest::parse_verified(&manifest_bytes, &record.store_manifest_id)
            .map_err(|error| BlobFailure::NotFound {
                detail: error.to_string(),
            })?;
        let entry = manifest
            .entries
            .iter()
            .find(|entry| entry.path == path)
            .ok_or_else(|| BlobFailure::NotFound {
                detail: format!("path {path} is not present in the slice tree"),
            })?;
        if entry.size > MAX_BLOB_BYTES {
            return Err(BlobFailure::TooLarge {
                path: path.to_owned(),
                size: entry.size,
                max: MAX_BLOB_BYTES,
            });
        }
        let content = read_blob(store.root(), &entry.blob_hash).map_err(|error| {
            BlobFailure::Unavailable {
                reason: "RESTORE_BLOB_MISSING".into(),
                detail: error.to_string(),
            }
        })?;
        Ok(BlobOutcome {
            path: path.to_owned(),
            content,
        })
    }

    pub(crate) fn self_full_restore_failure(error: FullRestoreError) -> RestoreFailure {
        match error {
            FullRestoreError::SliceMissing(_) => RestoreFailure::NotFound {
                detail: "store slice is missing".into(),
            },
            FullRestoreError::UnsafePath(path) | FullRestoreError::SymlinkUnsupported(path) => {
                RestoreFailure::Unavailable {
                    reason: "RESTORE_UNSAFE_PATH".into(),
                    detail: path,
                }
            }
            FullRestoreError::RestoreIncomplete(_) => RestoreFailure::Unavailable {
                reason: "RESTORE_INCOMPLETE".into(),
                detail: "another restore is incomplete; rerun with resume".into(),
            },
            FullRestoreError::MarkerCorrupt(detail) => RestoreFailure::Unavailable {
                reason: "RESTORE_MARKER_CORRUPT".into(),
                detail,
            },
            FullRestoreError::TypeConflict { path, detail: _ } => {
                RestoreFailure::TypeChangesUnacknowledged { paths: vec![path] }
            }
            other => RestoreFailure::Unavailable {
                reason: "RESTORE_VERIFY_FAILED".into(),
                detail: other.to_string(),
            },
        }
    }

    /// Read-only user-repository `git status` (dual-diff "待提交" side).
    pub async fn git_status(
        &self,
        workspace_id: &str,
    ) -> Result<WorkspaceGitStatus, GitStatusFailure> {
        validate_workspace_id(workspace_id).map_err(|error| GitStatusFailure::Validation {
            detail: error.to_string(),
        })?;
        match self.engine().workspace_git_status(workspace_id).await {
            Ok(status) => Ok(status),
            Err(CheckpointError::GitUnavailable(detail)) => {
                let capability = self.engine().probe().await;
                Err(GitStatusFailure::Unavailable {
                    reason: unavailable_reason(&capability.version).into(),
                    detail,
                })
            }
            Err(CheckpointError::InvalidIdentifier { detail, .. }) => {
                Err(GitStatusFailure::Validation { detail })
            }
            Err(CheckpointError::WorkspaceMissing(detail)) => Err(GitStatusFailure::Unavailable {
                reason: REASON_WORKSPACE_UNKNOWN.into(),
                detail,
            }),
            Err(other) => Err(GitStatusFailure::Unavailable {
                reason: REASON_GIT_FAILED.into(),
                detail: other.to_string(),
            }),
        }
    }

    /// Read-only user-repository work-tree diff.
    pub async fn git_diff(
        &self,
        workspace_id: &str,
        paths: &[String],
    ) -> Result<WorkspaceGitDiff, GitStatusFailure> {
        validate_workspace_id(workspace_id).map_err(|error| GitStatusFailure::Validation {
            detail: error.to_string(),
        })?;
        match self.engine().workspace_git_diff(workspace_id, paths).await {
            Ok(diff) => Ok(diff),
            Err(CheckpointError::GitUnavailable(detail)) => {
                let capability = self.engine().probe().await;
                Err(GitStatusFailure::Unavailable {
                    reason: unavailable_reason(&capability.version).into(),
                    detail,
                })
            }
            Err(CheckpointError::InvalidIdentifier { detail, .. }) => {
                Err(GitStatusFailure::Validation { detail })
            }
            Err(CheckpointError::WorkspaceMissing(detail)) => Err(GitStatusFailure::Unavailable {
                reason: REASON_WORKSPACE_UNKNOWN.into(),
                detail,
            }),
            Err(other) => Err(GitStatusFailure::Unavailable {
                reason: REASON_GIT_FAILED.into(),
                detail: other.to_string(),
            }),
        }
    }

    /// Read-only newest-first commit window.
    pub async fn git_log(
        &self,
        workspace_id: &str,
        limit: usize,
        paths: &[String],
        range: Option<&str>,
    ) -> Result<WorkspaceGitLog, GitStatusFailure> {
        validate_workspace_id(workspace_id).map_err(|error| GitStatusFailure::Validation {
            detail: error.to_string(),
        })?;
        match self
            .engine()
            .workspace_git_log(workspace_id, limit, paths, range)
            .await
        {
            Ok(log) => Ok(log),
            Err(CheckpointError::GitUnavailable(detail)) => {
                let capability = self.engine().probe().await;
                Err(GitStatusFailure::Unavailable {
                    reason: unavailable_reason(&capability.version).into(),
                    detail,
                })
            }
            Err(CheckpointError::InvalidIdentifier { detail, .. }) => {
                Err(GitStatusFailure::Validation { detail })
            }
            Err(CheckpointError::WorkspaceMissing(detail)) => Err(GitStatusFailure::Unavailable {
                reason: REASON_WORKSPACE_UNKNOWN.into(),
                detail,
            }),
            Err(other) => Err(GitStatusFailure::Unavailable {
                reason: REASON_GIT_FAILED.into(),
                detail: other.to_string(),
            }),
        }
    }

    /// Branch + short HEAD only.
    pub async fn git_facts(
        &self,
        workspace_id: &str,
    ) -> Result<crate::checkpoint::WorkspaceGitFacts, GitStatusFailure> {
        validate_workspace_id(workspace_id).map_err(|error| GitStatusFailure::Validation {
            detail: error.to_string(),
        })?;
        match self.engine().workspace_git_facts(workspace_id).await {
            Ok(facts) => Ok(facts),
            Err(CheckpointError::GitUnavailable(detail)) => {
                let capability = self.engine().probe().await;
                Err(GitStatusFailure::Unavailable {
                    reason: unavailable_reason(&capability.version).into(),
                    detail,
                })
            }
            Err(CheckpointError::InvalidIdentifier { detail, .. }) => {
                Err(GitStatusFailure::Validation { detail })
            }
            Err(CheckpointError::WorkspaceMissing(detail)) => Err(GitStatusFailure::Unavailable {
                reason: REASON_WORKSPACE_UNKNOWN.into(),
                detail,
            }),
            Err(other) => Err(GitStatusFailure::Unavailable {
                reason: REASON_GIT_FAILED.into(),
                detail: other.to_string(),
            }),
        }
    }
}
