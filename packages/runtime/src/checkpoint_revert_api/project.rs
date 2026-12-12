use super::*;

/// Project the engine dry-run into the frozen preview wire shape.
pub(crate) fn project_preview(preview: RestorePreview) -> RestorePreviewOutcome {
    let mut entries = Vec::new();
    let mut truncated = false;
    for entry in &preview.entries {
        if entries.len() >= MAX_PREVIEW_ENTRIES {
            truncated = true;
            break;
        }
        entries.push(RestorePreviewEntry {
            path: entry.path.clone(),
            action: entry.action.as_str().to_string(),
            state: entry.state.as_str().to_string(),
            reason: entry.reason.clone(),
        });
    }
    RestorePreviewOutcome {
        slice_ref: preview.slice_ref,
        counts: RestorePreviewCounts {
            restore: preview.counts.restore,
            delete: preview.counts.delete,
            type_conflict: preview.counts.type_conflict,
        },
        entries,
        truncated,
        nested_repo_affected: nested_repo_views(preview.nested_repo_affected),
    }
}

/// Project the engine execution result into the frozen execute wire shape.
pub(crate) fn project_execute(result: RestoreResult) -> RestoreExecuteOutcome {
    RestoreExecuteOutcome {
        slice_ref: result.slice_ref,
        counts: RestoreExecuteCounts {
            restored: result.counts.restored,
            deleted: result.counts.deleted,
            failed: result.counts.failed,
        },
        entries: result
            .entries
            .into_iter()
            .map(|item| RestoreExecuteEntry {
                path: item.path,
                outcome: outcome_wire(item.outcome),
                reason: item.reason,
            })
            .collect(),
        duration_ms: result.duration_ms,
        suspects: result.suspects,
        nested_repo_affected: nested_repo_views(result.nested_repo_affected),
    }
}

pub(crate) fn outcome_wire(outcome: RestoreItemOutcome) -> String {
    match outcome {
        RestoreItemOutcome::Restored => "restored",
        RestoreItemOutcome::Deleted => "deleted",
        RestoreItemOutcome::Failed => "failed",
        RestoreItemOutcome::Suspect => "suspect",
    }
    .to_string()
}

pub(crate) fn restore_failure(error: RestoreError) -> RestoreFailure {
    match error {
        RestoreError::SliceNotFound(detail) => RestoreFailure::NotFound {
            detail: format!("no checkpoint slice for {detail}"),
        },
        RestoreError::TypeChangesUnacknowledged { paths } => {
            RestoreFailure::TypeChangesUnacknowledged { paths }
        }
        RestoreError::NestedRepoDirty { repos } => RestoreFailure::NestedRepoDirty { repos },
        RestoreError::NestedReposUnacknowledged { repos } => {
            RestoreFailure::NestedReposUnacknowledged { repos }
        }
        RestoreError::RestoreLocked => RestoreFailure::RestoreLocked,
        RestoreError::Unavailable { reason, detail } => RestoreFailure::Unavailable {
            reason: reason.into(),
            detail,
        },
        other => RestoreFailure::Unavailable {
            reason: REASON_GIT_FAILED.into(),
            detail: other.to_string(),
        },
    }
}

pub(crate) fn blob_failure(error: RestoreError) -> BlobFailure {
    match error {
        RestoreError::SliceNotFound(detail) => BlobFailure::NotFound {
            detail: format!("no checkpoint slice for {detail}"),
        },
        RestoreError::PathNotFound { path } => BlobFailure::NotFound {
            detail: format!("path {path} is not present in the slice tree"),
        },
        RestoreError::InvalidRequest { detail } => BlobFailure::Invalid { detail },
        RestoreError::BlobTooLarge { path, size, max } => BlobFailure::TooLarge { path, size, max },
        RestoreError::Unavailable { reason, detail } => BlobFailure::Unavailable {
            reason: reason.into(),
            detail,
        },
        other => BlobFailure::Unavailable {
            reason: REASON_GIT_FAILED.into(),
            detail: other.to_string(),
        },
    }
}
