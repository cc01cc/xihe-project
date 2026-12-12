use super::*;

impl CheckpointService {
    /// Read-only restore dry-run for a slice of one explicit declared root.
    pub async fn restore_preview_for_root(
        &self,
        workspace_id: &str,
        root_id: &str,
        slice_ref: &str,
    ) -> Result<RestorePreviewOutcome, RestoreFailure> {
        self.restore_preview_for_root_path(workspace_id, root_id, slice_ref, None)
            .await
    }

    /// Optional literal path/subtree scope. Only the self/store adapter
    /// supports it; git mode always previews the full slice.
    pub async fn restore_preview_for_root_path(
        &self,
        workspace_id: &str,
        root_id: &str,
        slice_ref: &str,
        path_prefix: Option<&str>,
    ) -> Result<RestorePreviewOutcome, RestoreFailure> {
        if self.engine().checkpoint_storage() == CheckpointStorageMode::Self_ {
            return self.self_restore_preview(workspace_id, root_id, slice_ref, path_prefix, &[]);
        }
        if path_prefix.is_some() {
            return Err(RestoreFailure::Unavailable {
                reason: "RESTORE_PATH_UNSUPPORTED".into(),
                detail: "path-scoped restore is available only in self mode".into(),
            });
        }
        let preview = self
            .engine()
            .restore_preview_for_root(workspace_id, root_id, slice_ref)
            .await
            .map_err(restore_failure)?;
        Ok(project_preview(preview))
    }

    /// Batch preview: literal paths, self/store adapter only.
    pub async fn restore_preview_for_root_paths(
        &self,
        workspace_id: &str,
        root_id: &str,
        slice_ref: &str,
        paths: &[String],
    ) -> Result<RestorePreviewOutcome, RestoreFailure> {
        if self.engine().checkpoint_storage() == CheckpointStorageMode::Self_ {
            return self.self_restore_preview(workspace_id, root_id, slice_ref, None, paths);
        }
        if !paths.is_empty() {
            return Err(RestoreFailure::Unavailable {
                reason: "RESTORE_PATH_UNSUPPORTED".into(),
                detail: "batch path restore is available only in self mode".into(),
            });
        }
        self.restore_preview_for_root(workspace_id, root_id, slice_ref)
            .await
    }

    /// Execute the restore of a slice of one explicitly declared root,
    /// using that root's shadow repo and work tree.
    ///
    /// `force` overrides the dirty-nested-repo gate;
    /// `acknowledge_nested_repos` must cover every head-drifted repo.
    pub async fn restore_execute_for_root(
        &self,
        workspace_id: &str,
        root_id: &str,
        slice_ref: &str,
        acknowledge_type_changes: &[String],
        force: bool,
        acknowledge_nested_repos: &[String],
    ) -> Result<RestoreExecuteOutcome, RestoreFailure> {
        self.restore_execute_for_root_path(
            workspace_id,
            root_id,
            slice_ref,
            acknowledge_type_changes,
            force,
            acknowledge_nested_repos,
            None,
        )
        .await
    }

    // The two nested-repo gates (`force` / `acknowledge_nested_repos`) follow the
    // engine signature this method forwards to; folding them into a struct would ripple through
    // the handler and every caller for no behavioural gain.
    #[allow(clippy::too_many_arguments)]
    pub async fn restore_execute_for_root_path(
        &self,
        workspace_id: &str,
        root_id: &str,
        slice_ref: &str,
        acknowledge_type_changes: &[String],
        force: bool,
        acknowledge_nested_repos: &[String],
        path_prefix: Option<&str>,
    ) -> Result<RestoreExecuteOutcome, RestoreFailure> {
        if self.engine().checkpoint_storage() == CheckpointStorageMode::Self_ {
            return self.self_restore_execute(
                workspace_id,
                root_id,
                slice_ref,
                acknowledge_type_changes,
                path_prefix,
                &[],
            );
        }
        if path_prefix.is_some() {
            return Err(RestoreFailure::Unavailable {
                reason: "RESTORE_PATH_UNSUPPORTED".into(),
                detail: "path-scoped restore is available only in self mode".into(),
            });
        }
        let result = self
            .engine()
            .restore_execute_for_root(
                workspace_id,
                root_id,
                slice_ref,
                acknowledge_type_changes,
                force,
                acknowledge_nested_repos,
            )
            .await
            .map_err(restore_failure)?;
        info!(
            workspace_id,
            slice_ref,
            restored = result.counts.restored,
            deleted = result.counts.deleted,
            failed = result.counts.failed,
            suspects = result.suspects.len(),
            "checkpoint restore executed via host API"
        );
        Ok(project_execute(result))
    }

    /// Batch execute: literal paths, self/store adapter only.
    ///
    /// Same arity rationale as `restore_execute_for_root_path`.
    #[allow(clippy::too_many_arguments)]
    pub async fn restore_execute_for_root_paths(
        &self,
        workspace_id: &str,
        root_id: &str,
        slice_ref: &str,
        acknowledge_type_changes: &[String],
        force: bool,
        acknowledge_nested_repos: &[String],
        paths: &[String],
    ) -> Result<RestoreExecuteOutcome, RestoreFailure> {
        if self.engine().checkpoint_storage() == CheckpointStorageMode::Self_ {
            return self.self_restore_execute(
                workspace_id,
                root_id,
                slice_ref,
                acknowledge_type_changes,
                None,
                paths,
            );
        }
        if !paths.is_empty() {
            return Err(RestoreFailure::Unavailable {
                reason: "RESTORE_PATH_UNSUPPORTED".into(),
                detail: "batch path restore is available only in self mode".into(),
            });
        }
        self.restore_execute_for_root(
            workspace_id,
            root_id,
            slice_ref,
            acknowledge_type_changes,
            force,
            acknowledge_nested_repos,
        )
        .await
    }

    /// Read one file out of a slice of one explicit declared root.
    pub async fn slice_blob_for_root(
        &self,
        workspace_id: &str,
        root_id: &str,
        slice_ref: &str,
        path: &str,
    ) -> Result<BlobOutcome, BlobFailure> {
        if self.engine().checkpoint_storage() == CheckpointStorageMode::Self_ {
            return self.self_slice_blob(workspace_id, root_id, slice_ref, path);
        }
        let blob = self
            .engine()
            .slice_blob_for_root(workspace_id, root_id, slice_ref, path, MAX_BLOB_BYTES)
            .await
            .map_err(blob_failure)?;
        Ok(BlobOutcome {
            path: blob.path,
            content: blob.content,
        })
    }

    pub(crate) fn self_store(&self) -> Result<Store, RestoreFailure> {
        let root = self
            .engine()
            .store_root()
            .ok_or_else(|| RestoreFailure::Unavailable {
                reason: "STORE_NOT_INITIALIZED".into(),
                detail: "self mode has no store root".into(),
            })?;
        Store::open(root).map_err(|error| RestoreFailure::Unavailable {
            reason: "STORE_IO".into(),
            detail: error.to_string(),
        })
    }

    pub(crate) fn self_ref(
        &self,
        store: &Store,
        workspace_id: &str,
        root_id: &str,
        slice_ref: &str,
    ) -> Result<refs::RefRecord, RestoreFailure> {
        let _ = workspace_id;
        refs::read_ref(store, root_id, slice_ref)
            .map_err(|error| RestoreFailure::Unavailable {
                reason: "STORE_IO".into(),
                detail: error.to_string(),
            })?
            .ok_or_else(|| RestoreFailure::Unavailable {
                reason: "STORE_SLICE_UNMAPPED".into(),
                detail: format!("no store mapping for {slice_ref}"),
            })
    }

    pub(crate) fn self_work_tree(
        &self,
        record: &refs::RefRecord,
    ) -> Result<PathBuf, RestoreFailure> {
        self.engine()
            .work_tree_for_root(&record.root_id)
            .map_err(|error| RestoreFailure::Unavailable {
                reason: "STORE_IO".into(),
                detail: error.to_string(),
            })
    }
}
