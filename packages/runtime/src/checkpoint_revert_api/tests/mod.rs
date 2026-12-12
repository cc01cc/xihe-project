pub(crate) use super::*;
pub(crate) use crate::checkpoint_revert::{
    RestoreAction, RestoreEntryState, RestoreItemResult,
    RestorePreviewCounts as EnginePreviewCounts, RestoreResultCounts,
};

pub(crate) fn preview_with(
    entries: Vec<crate::checkpoint_revert::RestorePreviewEntry>,
) -> RestorePreview {
    let counts = EnginePreviewCounts {
        restore: entries
            .iter()
            .filter(|entry| entry.action == RestoreAction::Restore)
            .count(),
        delete: entries
            .iter()
            .filter(|entry| entry.action == RestoreAction::Delete)
            .count(),
        type_conflict: entries
            .iter()
            .filter(|entry| entry.state == RestoreEntryState::TypeConflict)
            .count(),
    };
    RestorePreview {
        slice_ref: "refs/xihe/slices/1-abc".to_string(),
        commit: "abc".to_string(),
        entries,
        counts,
        nested_repo_affected: Vec::new(),
    }
}

pub(crate) fn entry(
    path: &str,
    action: RestoreAction,
    state: RestoreEntryState,
) -> crate::checkpoint_revert::RestorePreviewEntry {
    crate::checkpoint_revert::RestorePreviewEntry {
        path: path.to_string(),
        action,
        state,
        reason: (state == RestoreEntryState::TypeConflict).then(|| "TYPE_CHANGE".to_string()),
    }
}

#[tokio::test]
pub(crate) async fn self_read_paths_use_store_adapter_for_preview_restore_and_blob() {
    use crate::checkpoint_store::capture::capture_root;
    use crate::checkpoint_store::refs::{self, RefRecord};
    use crate::checkpoint_store::store::Store;

    let temp = tempfile::tempdir().expect("tempdir");
    let host = temp.path().join("host");
    let work = host.join("ws-1");
    std::fs::create_dir_all(&work).expect("work");
    std::fs::write(work.join("a.txt"), "store-a").expect("a");
    std::fs::write(work.join("b.txt"), "store-b").expect("b");
    let store_root = temp.path().join("store");
    let store = Store::init(&store_root).expect("store");
    let capture = capture_root(&store, &work, "ws-1", None, None).expect("capture");
    let slice_ref = "refs/xihe/slices/self-read";
    refs::write_ref(
        &store,
        &RefRecord {
            v: 1,
            root_id: "ws-1".into(),
            git_ref: slice_ref.into(),
            git_tree: "0".repeat(40),
            store_slice_id: capture.slice_id.clone(),
            store_manifest_id: capture.manifest_id.clone(),
            source: "capture".into(),
            created_at_ms: 0,
        },
    )
    .expect("ref");
    let service = CheckpointService::new(&host)
        .with_checkpoint_storage(CheckpointStorageMode::Self_, &store_root)
        .expect("self service");
    std::fs::write(work.join("a.txt"), "changed").expect("mutate");
    let preview = service
        .restore_preview_for_root("ws-1", "ws-1", slice_ref)
        .await
        .expect("preview");
    assert_eq!(preview.counts.restore, 2);
    assert_eq!(preview.counts.delete, 0);
    assert!(preview.entries.iter().any(|entry| entry.path == "a.txt"));
    let blob = service
        .slice_blob_for_root("ws-1", "ws-1", slice_ref, "a.txt")
        .await
        .expect("blob");
    assert_eq!(blob.content, b"store-a");
    let executed = service
        .restore_execute_for_root("ws-1", "ws-1", slice_ref, &[], false, &[])
        .await
        .expect("restore");
    assert_eq!(executed.counts.restored, 2);
    assert_eq!(
        std::fs::read_to_string(work.join("a.txt")).expect("a"),
        "store-a"
    );
    std::fs::write(work.join("a.txt"), "changed-again").expect("mutate a");
    std::fs::write(work.join("b.txt"), "changed-b").expect("mutate b");
    let scoped = service
        .restore_execute_for_root_path("ws-1", "ws-1", slice_ref, &[], false, &[], Some("a.txt"))
        .await
        .expect("path restore");
    assert_eq!(scoped.counts.restored, 1);
    assert_eq!(
        std::fs::read_to_string(work.join("a.txt")).expect("a"),
        "store-a"
    );
    assert_eq!(
        std::fs::read_to_string(work.join("b.txt")).expect("b"),
        "changed-b",
        "path-scoped restore must not touch b.txt"
    );
    let paths = vec!["a.txt".to_string(), "b.txt".to_string()];
    let batch_preview = service
        .restore_preview_for_root_paths("ws-1", "ws-1", slice_ref, &paths)
        .await
        .expect("batch preview");
    assert_eq!(batch_preview.counts.restore, 2);
    let batch = service
        .restore_execute_for_root_paths("ws-1", "ws-1", slice_ref, &[], false, &[], &paths)
        .await
        .expect("batch restore");
    assert_eq!(batch.counts.restored, 2);
    assert_eq!(
        std::fs::read_to_string(work.join("b.txt")).expect("b"),
        "store-b"
    );
}

#[test]
pub(crate) fn restore_preview_projection_maps_actions_states_and_truncation() {
    let outcome = project_preview(preview_with(vec![
        entry("a.txt", RestoreAction::Restore, RestoreEntryState::Execute),
        entry("b.txt", RestoreAction::Delete, RestoreEntryState::Execute),
        entry("p", RestoreAction::Restore, RestoreEntryState::TypeConflict),
    ]));
    assert_eq!(outcome.slice_ref, "refs/xihe/slices/1-abc");
    assert_eq!(
        outcome.counts,
        RestorePreviewCounts {
            restore: 2,
            delete: 1,
            type_conflict: 1,
        }
    );
    assert_eq!(outcome.entries[0].action, "restore");
    assert_eq!(outcome.entries[0].state, "execute");
    assert_eq!(outcome.entries[0].reason, None);
    assert_eq!(outcome.entries[1].action, "delete");
    assert_eq!(outcome.entries[2].state, "type_conflict");
    assert_eq!(outcome.entries[2].reason.as_deref(), Some("TYPE_CHANGE"));
    assert!(!outcome.truncated);

    let items: Vec<_> = (0..=MAX_PREVIEW_ENTRIES)
        .map(|index| {
            entry(
                &format!("file-{index:05}.txt"),
                RestoreAction::Restore,
                RestoreEntryState::Execute,
            )
        })
        .collect();
    let total = items.len();
    let truncated = project_preview(preview_with(items));
    assert!(
        truncated.truncated,
        "overflowing entry lists must be flagged"
    );
    assert_eq!(truncated.entries.len(), MAX_PREVIEW_ENTRIES);
    assert_eq!(
        truncated.counts.restore, total,
        "counts cover the full plan"
    );
}

#[test]
pub(crate) fn restore_execute_projection_maps_counts_outcomes_and_suspects() {
    let result = RestoreResult {
        slice_ref: "refs/xihe/slices/1-abc".to_string(),
        commit: "abc".to_string(),
        entries: vec![
            RestoreItemResult {
                path: "a.txt".to_string(),
                action: RestoreAction::Restore,
                outcome: RestoreItemOutcome::Restored,
                reason: None,
            },
            RestoreItemResult {
                path: "b.txt".to_string(),
                action: RestoreAction::Delete,
                outcome: RestoreItemOutcome::Suspect,
                reason: None,
            },
            RestoreItemResult {
                path: "c.txt".to_string(),
                action: RestoreAction::Restore,
                outcome: RestoreItemOutcome::Failed,
                reason: Some("io detail".to_string()),
            },
        ],
        counts: RestoreResultCounts {
            restored: 1,
            deleted: 0,
            failed: 1,
        },
        duration_ms: 12,
        suspects: vec!["b.txt".to_string()],
        nested_repo_affected: Vec::new(),
    };
    let outcome = project_execute(result);
    assert_eq!(outcome.slice_ref, "refs/xihe/slices/1-abc");
    assert_eq!(
        outcome.counts,
        RestoreExecuteCounts {
            restored: 1,
            deleted: 0,
            failed: 1,
        }
    );
    assert_eq!(outcome.entries[0].outcome, "restored");
    assert_eq!(outcome.entries[0].reason, None);
    assert_eq!(outcome.entries[1].outcome, "suspect");
    assert_eq!(outcome.entries[2].outcome, "failed");
    assert_eq!(outcome.entries[2].reason.as_deref(), Some("io detail"));
    assert_eq!(outcome.duration_ms, 12);
    assert_eq!(outcome.suspects, vec!["b.txt".to_string()]);
}

#[test]
pub(crate) fn failure_mapping_projects_engine_errors_to_frozen_codes() {
    assert_eq!(
        restore_failure(RestoreError::SliceNotFound(
            "refs/xihe/slices/1-a".to_string()
        )),
        RestoreFailure::NotFound {
            detail: "no checkpoint slice for refs/xihe/slices/1-a".to_string()
        }
    );
    assert!(matches!(
        restore_failure(RestoreError::TypeChangesUnacknowledged {
            paths: vec!["p".to_string()]
        }),
        RestoreFailure::TypeChangesUnacknowledged { paths } if paths == vec!["p".to_string()]
    ));
    assert_eq!(
        restore_failure(RestoreError::RestoreLocked),
        RestoreFailure::RestoreLocked
    );
    assert!(matches!(
        restore_failure(RestoreError::Failed("boom".to_string())),
        RestoreFailure::Unavailable {
            reason: Cow::Borrowed(REASON_GIT_FAILED),
            ..
        }
    ));
    assert_eq!(
        blob_failure(RestoreError::PathNotFound {
            path: "a.txt".to_string()
        }),
        BlobFailure::NotFound {
            detail: "path a.txt is not present in the slice tree".to_string()
        }
    );
    assert_eq!(
        blob_failure(RestoreError::BlobTooLarge {
            path: "big.bin".to_string(),
            size: 10,
            max: 5,
        }),
        BlobFailure::TooLarge {
            path: "big.bin".to_string(),
            size: 10,
            max: 5,
        }
    );
}
