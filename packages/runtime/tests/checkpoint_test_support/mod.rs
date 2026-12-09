#![allow(async_fn_in_trait, dead_code)]

use xihe_runtime::checkpoint::ShadowGit;
use xihe_runtime::checkpoint_revert::{RestoreError, RestorePreview, RestoreResult, SliceBlob};

pub fn declare_primary_root(
    engine: &ShadowGit,
    workspace_id: &str,
    workspace_root: &std::path::Path,
) {
    engine.set_declared_roots(
        workspace_id,
        vec![(
            workspace_id.to_string(),
            workspace_root.to_string_lossy().into_owned(),
        )],
    );
}

#[allow(async_fn_in_trait)]
pub trait RestoreTestSupport {
    async fn restore_preview(
        &self,
        workspace_id: &str,
        slice_ref: &str,
    ) -> std::result::Result<RestorePreview, RestoreError>;

    async fn restore_execute(
        &self,
        workspace_id: &str,
        slice_ref: &str,
        acknowledge_type_changes: &[String],
    ) -> std::result::Result<RestoreResult, RestoreError>;

    async fn slice_blob(
        &self,
        workspace_id: &str,
        slice_ref: &str,
        path: &str,
        max_bytes: u64,
    ) -> std::result::Result<SliceBlob, RestoreError>;
}

impl RestoreTestSupport for ShadowGit {
    async fn restore_preview(
        &self,
        workspace_id: &str,
        slice_ref: &str,
    ) -> std::result::Result<RestorePreview, RestoreError> {
        self.restore_preview_for_root(workspace_id, workspace_id, slice_ref)
            .await
    }

    async fn restore_execute(
        &self,
        workspace_id: &str,
        slice_ref: &str,
        acknowledge_type_changes: &[String],
    ) -> std::result::Result<RestoreResult, RestoreError> {
        self.restore_execute_for_root(
            workspace_id,
            workspace_id,
            slice_ref,
            acknowledge_type_changes,
            false,
            &[],
        )
        .await
    }

    async fn slice_blob(
        &self,
        workspace_id: &str,
        slice_ref: &str,
        path: &str,
        max_bytes: u64,
    ) -> std::result::Result<SliceBlob, RestoreError> {
        self.slice_blob_for_root(workspace_id, workspace_id, slice_ref, path, max_bytes)
            .await
    }
}
