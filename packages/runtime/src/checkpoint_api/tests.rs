//! Split out of `checkpoint_api.rs` to keep the file-size gate green.

use super::*;

#[test]
fn unavailable_reason_distinguishes_missing_from_old_git() {
    assert_eq!(unavailable_reason(&None), REASON_GIT_UNAVAILABLE);
    assert_eq!(
        unavailable_reason(&Some("git version 2.19.0".to_string())),
        REASON_GIT_TOO_OLD
    );
}

#[test]
fn off_table_store_reason_is_not_normalized_to_git_failed() {
    let failure = capture_failure(CheckpointError::StoreFailure {
        reason: "VENDOR_STORE_NEW_REASON".into(),
        detail: "adapter detail".into(),
    });
    match failure {
        CaptureFailure::Unavailable { reason, detail } => {
            assert_eq!(reason, "VENDOR_STORE_NEW_REASON");
            assert_ne!(reason, REASON_GIT_FAILED);
            assert_eq!(
                detail,
                "checkpoint store failure [VENDOR_STORE_NEW_REASON]: adapter detail"
            );
        }
        other => panic!("expected unavailable, got {other:?}"),
    }
}

#[test]
fn self_startup_rejects_unmapped_store() {
    use crate::checkpoint_store::capture::capture_root;

    let temp = tempfile::tempdir().expect("tempdir");
    let host = temp.path().join("host");
    let work = host.join("ws-1");
    std::fs::create_dir_all(&work).expect("work");
    std::fs::write(work.join("a.txt"), "a").expect("file");
    let store_root = temp.path().join("store");
    let store = Store::init(&store_root).expect("store");
    capture_root(&store, &work, "ws-1", None, None).expect("slice");
    let shadow = host.join(SHADOW_DIR_NAME).join("ws-1.git");
    std::fs::create_dir_all(&shadow).expect("shadow dir");
    let service = CheckpointService::new(&host)
        .with_checkpoint_storage(CheckpointStorageMode::Self_, &store_root)
        .expect("self service");
    let error = service.validate_self_startup().expect_err("must block");
    assert!(
        error.contains("SELF_PREFLIGHT_BLOCKED") || error.contains("STORE_SLICE_UNMAPPED"),
        "{error}"
    );
}

#[tokio::test]
async fn gc_disabled_never_deletes_and_reports_store_gc_disabled() {
    let temp = tempfile::tempdir().expect("tempdir");
    let host = temp.path().join("host");
    std::fs::create_dir_all(&host).expect("host");
    let store_root = temp.path().join("store");
    let service = CheckpointService::new(&host)
        .with_checkpoint_storage(CheckpointStorageMode::Dual, &store_root)
        .expect("dual")
        .with_gc_enabled(false);
    let error = service.gc("ws-1").await.expect_err("gc must be disabled");
    assert!(matches!(error, GcFailure::Disabled { .. }), "{error:?}");
}

#[test]
fn engine_reason_maps_workspace_and_git_failures() {
    assert_eq!(
        engine_reason(&CheckpointError::WorkspaceMissing("ws1".to_string())),
        REASON_WORKSPACE_UNKNOWN
    );
    assert_eq!(
        engine_reason(&CheckpointError::GitUnavailable("missing".to_string())),
        REASON_GIT_UNAVAILABLE
    );
    assert_eq!(
        engine_reason(&CheckpointError::GitCommand {
            command: "add".to_string(),
            detail: "boom".to_string(),
        }),
        REASON_GIT_FAILED
    );
}

#[test]
fn capture_failure_maps_validation_workspace_and_git_errors() {
    match capture_failure(CheckpointError::InvalidIdentifier {
        kind: "run id",
        value: "..".to_string(),
        detail: "unsafe".to_string(),
    }) {
        CaptureFailure::Validation { detail } => assert!(detail.contains("run id")),
        other => panic!("expected Validation, got {other:?}"),
    }
    assert_eq!(
        capture_failure(CheckpointError::WorkspaceMissing("ws1".to_string())),
        CaptureFailure::Unavailable {
            reason: REASON_WORKSPACE_UNKNOWN.into(),
            detail: "workspace directory does not exist: ws1".to_string(),
        }
    );
    assert_eq!(
        capture_failure(CheckpointError::GitUnavailable("missing".to_string())),
        CaptureFailure::Unavailable {
            reason: REASON_GIT_UNAVAILABLE.into(),
            detail: "host git is unavailable for checkpointing: missing".to_string(),
        }
    );
    assert_eq!(
        capture_failure(CheckpointError::GitCommand {
            command: "add -A".to_string(),
            detail: "exit code 1".to_string(),
        }),
        CaptureFailure::Unavailable {
            reason: REASON_GIT_FAILED.into(),
            detail: "git command failed [add -A]: exit code 1".to_string(),
        }
    );
}

#[test]
fn capture_failure_maps_the_nested_repo_hard_limit_to_its_reason() {
    let failure = capture_failure(CheckpointError::NestedRepoLimit {
        paths: vec!["sub-repo/".to_string()],
    });
    match failure {
        CaptureFailure::Unavailable { reason, detail } => {
            assert_eq!(reason, REASON_NESTED_REPO_LIMIT);
            assert!(detail.contains("sub-repo/"));
        }
        other => panic!("expected Unavailable, got {other:?}"),
    }
}

#[test]
fn run_key_is_workspace_scoped_and_unambiguous() {
    assert_eq!(capture_key("ws-a", "ws-a", "run-1"), "ws-a/ws-a/run-1");
    assert_ne!(
        capture_key("ws-a", "ws-a", "run-1"),
        capture_key("ws", "a/ws-a", "run-1")
    );
}

/// PLAN-0639 M7 (VM11): two roots of one workspace must not share a replay
/// entry — that was the silent no-op shape of the pre-M7 key `(workspace, run)`.
#[test]
fn capture_key_separates_roots_of_one_workspace() {
    let primary = capture_key("ws-a", "ws-a", "run-1");
    let secondary = capture_key("ws-a", "root-b", "run-1");
    assert_ne!(primary, secondary);
}

#[tokio::test]
async fn diagnostics_exposes_storage_and_store_failure_counter() {
    let temp = tempfile::tempdir().expect("tempdir");
    let git = CheckpointService::new(temp.path());
    let git_diagnostics = git.diagnostics().await;
    assert_eq!(git_diagnostics.checkpoint_storage, "git");
    assert_eq!(git_diagnostics.store_failures, 0);
    assert!(git_diagnostics.store_root.is_none());

    let store_root = temp.path().join(".xihe-store");
    let dual = CheckpointService::new(temp.path())
        .with_checkpoint_storage(CheckpointStorageMode::Dual, &store_root)
        .expect("dual store");
    let dual_diagnostics = dual.diagnostics().await;
    assert_eq!(dual_diagnostics.checkpoint_storage, "dual");
    assert_eq!(dual_diagnostics.store_failures, 0);
    assert!(dual_diagnostics.store_root.is_some());
}

/// P3 T2.5 (D53-37): the self primary path must capture, start up and GC
/// with git entirely absent; the skipped backup stays visible.
#[tokio::test]
async fn self_capture_startup_and_gc_work_without_git() {
    use crate::checkpoint_store::refs;

    let temp = tempfile::tempdir().expect("tempdir");
    let host = temp.path().join("host");
    let work = host.join("ws-1");
    std::fs::create_dir_all(&work).expect("work");
    std::fs::write(work.join("a.txt"), "one").expect("file");
    let store_root = temp.path().join(".xihe-store");
    let service = CheckpointService::new(&host)
        .with_git_binary("xihe-git-missing-binary")
        .with_checkpoint_storage(CheckpointStorageMode::Self_, &store_root)
        .expect("self store");
    service.set_declared_roots(
        "ws-1",
        vec![("ws-1".to_string(), work.to_string_lossy().into_owned())],
    );

    let capture = service
        .capture("ws-1", "ws-1", "run-nogit-1", "tester", "call-1", false)
        .await
        .expect("capture must not need git");
    let slice_ref = capture.slice_ref.expect("slice ref");
    assert!(crate::checkpoint::parse_slice_ref(&slice_ref).is_some());

    let store = Store::open(&store_root).expect("store");
    let record = refs::read_ref(&store, "ws-1", &slice_ref)
        .expect("ref read")
        .expect("store mapping");
    assert_eq!(record.git_tree, "", "backup skipped: no shadow object");
    assert_eq!(service.engine().shadow_backup_failures(), 1);
    assert_eq!(service.engine().store_failures(), 0);

    // Startup degrades the shadow check instead of blocking self mode.
    service
        .validate_self_startup()
        .expect("self startup must degrade, not fail");

    // Explicit GC sweeps the store without spawning git.
    let gc_out = service.gc("ws-1").await.expect("store gc");
    assert_eq!(gc_out.counts.deleted, 0, "store GC never deletes slices");
    assert!(gc_out.counts.kept >= 1);

    let diagnostics = service.diagnostics().await;
    assert_eq!(diagnostics.checkpoint_storage, "self");
    assert!(!diagnostics.capable, "git probe must report unavailable");
    assert_eq!(diagnostics.shadow_backup_failures, 1);
    assert!(diagnostics.last_gc.is_some());
}

/// P3 T2.5: with git present the backup publishes the SAME slice ref the
/// store records, so a later git-mode rollback sees a consistent list.
#[tokio::test]
async fn self_backup_shares_store_slice_ref_and_preflight_validates_it() {
    use crate::checkpoint_store::preflight::{PreflightOptions, run_preflight};
    use crate::checkpoint_store::refs;

    let temp = tempfile::tempdir().expect("tempdir");
    let host = temp.path().join("host");
    let work = host.join("ws-1");
    std::fs::create_dir_all(&work).expect("work");
    std::fs::write(work.join("a.txt"), "one").expect("file");
    let store_root = temp.path().join(".xihe-store");
    let service = CheckpointService::new(&host)
        .with_checkpoint_storage(CheckpointStorageMode::Self_, &store_root)
        .expect("self store");
    service.set_declared_roots(
        "ws-1",
        vec![("ws-1".to_string(), work.to_string_lossy().into_owned())],
    );
    if !service.engine().git_binary_available() {
        return;
    }

    let capture = service
        .capture("ws-1", "ws-1", "run-backup-1", "tester", "call-1", false)
        .await
        .expect("capture");
    let slice_ref = capture.slice_ref.expect("slice ref");
    assert!(crate::checkpoint::parse_slice_ref(&slice_ref).is_some());

    let store = Store::open(&store_root).expect("store");
    let record = refs::read_ref(&store, "ws-1", &slice_ref)
        .expect("ref read")
        .expect("store mapping");
    assert!(!record.git_tree.is_empty(), "backup recorded its tree");

    // The shadow publishes the identical ref name.
    let commit = service
        .engine()
        .slice_commit("ws-1", &slice_ref)
        .await
        .expect("slice commit")
        .expect("shadow must contain the same slice ref");

    // Preflight cross-checks sidecar git_tree against the shadow object.
    let shadow = service
        .engine()
        .shadow_git_dir("ws-1")
        .expect("shadow path");
    let report = run_preflight(
        &store,
        &PreflightOptions {
            roots: vec!["ws-1".into()],
            shadow_git_dirs: [("ws-1".to_string(), shadow)].into_iter().collect(),
            enforce_read_paths: true,
            ..PreflightOptions::default()
        },
    )
    .expect("preflight");
    assert!(report.ok && report.blockers.is_empty(), "{report:?}");
    assert!(!commit.is_empty());
    assert_eq!(service.engine().shadow_backup_failures(), 0);
    assert_eq!(service.engine().store_failures(), 0);
}

/// T3.5 (a, D53-38): the full chain on an isolated fixture with PATH
/// stripped to an empty directory, so even a literal `git` spawn fails.
/// capture → list → diff → restore (full + single path) → gc → fsck all run
/// through the store; every skipped shadow backup is counted.
#[tokio::test]
#[ignore = "T3.5(a) no-git full-chain smoke; run isolated (--ignored --test-threads=1)"]
async fn t3_5_no_git_full_chain_smoke() {
    use crate::checkpoint_store::manifest::Manifest;
    use crate::checkpoint_store::refs;

    struct PathGuard(Option<String>);
    // Test-only: PATH stripping is process-global; the suite runs isolated
    // (`--ignored --test-threads=1`) and the guard restores PATH on drop.
    #[allow(unsafe_code)]
    impl Drop for PathGuard {
        fn drop(&mut self) {
            if let Some(previous) = self.0.take() {
                unsafe { std::env::set_var("PATH", previous) };
            }
        }
    }

    let empty_bin = tempfile::tempdir().expect("empty bin dir");
    let previous_path = std::env::var("PATH").ok();
    let _path_guard = PathGuard(previous_path);
    #[allow(unsafe_code)]
    unsafe {
        std::env::set_var("PATH", empty_bin.path())
    };

    let temp = tempfile::tempdir().expect("tempdir");
    let host = temp.path().join("host");
    let work = host.join("ws-1");
    std::fs::create_dir_all(&work).expect("work");
    std::fs::write(work.join("a.txt"), "alpha").expect("a");
    std::fs::write(work.join("b.txt"), "beta").expect("b");
    let store_root = temp.path().join(".xihe-store");
    let service = CheckpointService::new(&host)
        .with_checkpoint_storage(CheckpointStorageMode::Self_, &store_root)
        .expect("self store");
    service.set_declared_roots(
        "ws-1",
        vec![("ws-1".to_string(), work.to_string_lossy().into_owned())],
    );

    // capture #1
    let first = service
        .capture("ws-1", "ws-1", "t35-run-1", "tester", "call-1", false)
        .await
        .expect("capture #1 must not need git");
    let first_ref = first.slice_ref.expect("slice #1");

    // capture #2 after a change
    std::fs::write(work.join("a.txt"), "alpha-modified").expect("mutate a");
    let second = service
        .capture("ws-1", "ws-1", "t35-run-2", "tester", "call-2", false)
        .await
        .expect("capture #2 must not need git");
    let second_ref = second.slice_ref.expect("slice #2");

    // list: store refs + slices, no git for-each-ref.
    let store = Store::open(&store_root).expect("store");
    let list = crate::checkpoint_store::reads::list_slices(&store, "ws-1").expect("list");
    assert_eq!(list.slices.len(), 2, "two store slices");
    assert!(list.unmapped_slices.is_empty(), "{list:?}");
    assert!(
        refs::read_ref(&store, "ws-1", &first_ref)
            .expect("ref io")
            .is_some()
    );
    assert!(
        refs::read_ref(&store, "ws-1", &second_ref)
            .expect("ref io")
            .is_some()
    );

    // diff: store manifest diff between the two slices.
    let ref2 = refs::read_ref(&store, "ws-1", &second_ref)
        .expect("ref io")
        .expect("mapping #2");
    let ref1 = refs::read_ref(&store, "ws-1", &first_ref)
        .expect("ref io")
        .expect("mapping #1");
    let manifest_of = |id: &str| -> Manifest {
        let bytes = std::fs::read(store.manifest_path(id)).expect("manifest bytes");
        Manifest::parse_verified(&bytes, id).expect("manifest parse")
    };
    let diff = manifest_of(&ref1.store_manifest_id).diff(&manifest_of(&ref2.store_manifest_id));
    assert_eq!(diff.modified, vec!["a.txt".to_string()], "{diff:?}");

    // restore full: workspace must return to slice #1 contents.
    let full = service
        .restore_execute_for_root("ws-1", "ws-1", &first_ref, &[], false, &[])
        .await
        .expect("full restore");
    assert!(full.counts.restored >= 2);
    assert_eq!(
        std::fs::read_to_string(work.join("a.txt")).expect("a"),
        "alpha"
    );

    // restore single path: only b.txt is scoped back to slice #2 state.
    std::fs::write(work.join("b.txt"), "beta-modified").expect("mutate b");
    let scoped = service
        .restore_execute_for_root_paths(
            "ws-1",
            "ws-1",
            &second_ref,
            &[],
            false,
            &[],
            &["b.txt".to_string()],
        )
        .await
        .expect("path restore");
    assert_eq!(scoped.counts.restored, 1);
    assert_eq!(
        std::fs::read_to_string(work.join("b.txt")).expect("b"),
        "beta"
    );

    // gc: store sweep, slice counts preserved, no git.
    let gc_out = service.gc("ws-1").await.expect("gc without git");
    assert_eq!(gc_out.counts.deleted, 0);
    assert!(gc_out.counts.kept >= 2);

    // fsck: store health.
    let fsck = fsck_store(&store, false).expect("fsck");
    assert!(fsck.is_clean(), "{fsck:?}");

    // startup + visibility of every skipped backup.
    service
        .validate_self_startup()
        .expect("self startup must degrade, not fail");
    assert_eq!(service.engine().store_failures(), 0);
    assert_eq!(service.engine().shadow_backup_failures(), 2);
    let diagnostics = service.diagnostics().await;
    assert!(!diagnostics.capable);
    assert_eq!(diagnostics.shadow_backup_failures, 2);
    assert!(diagnostics.fsck.ok);

    let report = serde_json::json!({
        "suite": "t3-5-no-git-full-chain",
        "path_stripped": true,
        "captures": 2,
        "list_slices": list.slices.len(),
        "diff_modified": diff.modified,
        "full_restore_restored": full.counts.restored,
        "path_restore_restored": scoped.counts.restored,
        "gc_kept": gc_out.counts.kept,
        "fsck_clean": true,
        "shadow_backup_failures": diagnostics.shadow_backup_failures,
        "store_failures": diagnostics.store_failures,
        "expected_warn_text": "checkpoint self capture: shadow backup skipped; store slice remains authoritative",
    });
    eprintln!(
        "T35_REPORT {}",
        serde_json::to_string_pretty(&report).expect("report")
    );
    if let Ok(path) = std::env::var("T35_REPORT_PATH") {
        let target = std::path::Path::new(&path);
        if let Some(parent) = target.parent() {
            std::fs::create_dir_all(parent).expect("report dir");
        }
        std::fs::write(
            target,
            serde_json::to_vec_pretty(&report).expect("report bytes"),
        )
        .expect("write report");
    }
}
