pub(crate) fn nested_git(dir: &Path, args: &[&str]) {
    let status = std::process::Command::new("git")
        .current_dir(dir)
        .args(args)
        .status()
        .expect("nested git spawn");
    assert!(status.success(), "nested git {args:?} failed");
}

/// A nested repository's files are ordinary blobs, so restore
/// recovers them file-by-file while leaving the nested `.git` (never captured)
/// untouched and the nested repository usable.
#[tokio::test]
pub(crate) async fn checkpoint_restore_recovers_flattened_nested_repository_content() {
    let fixture = Fixture::new().await;
    fixture.write("top.txt", "top-base");
    fixture.write("sub/nested/README.md", "nested-base");
    let nested = fixture.ws().join("sub").join("nested");
    nested_git(&nested, &["init"]);
    nested_git(&nested, &["add", "-A"]);
    nested_git(&nested, &["commit", "-m", "nested base"]);
    let slice = fixture.capture("run-1").await;

    // Post-capture drift inside the nested repository.
    fixture.write("sub/nested/README.md", "nested-changed");
    fixture.write("sub/nested/new.txt", "new-in-nested");

    let preview = fixture
        .engine
        .restore_preview(WS, &slice)
        .await
        .expect("preview");
    let changed: std::collections::BTreeSet<(String, String)> = preview
        .entries
        .iter()
        .map(|entry| (entry.path.clone(), entry.action.as_str().to_string()))
        .collect();
    assert!(
        changed.contains(&("sub/nested/README.md".to_string(), "restore".to_string())),
        "nested edit must be a restore: {changed:?}"
    );
    assert!(
        changed.contains(&("sub/nested/new.txt".to_string(), "delete".to_string())),
        "added nested file must be a delete: {changed:?}"
    );
    assert_eq!(
        preview.counts.type_conflict, 0,
        "flattened nested content must not be a type change: {changed:?}"
    );

    // The post-capture drift inside the nested repo makes it dirty, so the restore
    // must take the explicit force path (the behavior under test is flatten recovery).
    let result = fixture.execute_forced(&slice).await;
    assert_eq!(result.counts.failed, 0);
    assert_eq!(fixture.read("sub/nested/README.md"), "nested-base");
    assert!(!fixture.exists("sub/nested/new.txt"));
    assert!(
        nested.join(".git").exists(),
        "the nested `.git` (never captured) must survive the restore"
    );
    let status = std::process::Command::new("git")
        .current_dir(&nested)
        .args(["status", "--porcelain"])
        .output()
        .expect("nested git status");
    assert!(status.status.success());
}

/// A per-path failure inside a nested repository is reported per
/// path and never masked as overall success; the sibling nested path still
/// restores (partial success stays attributable). Windows-only: it needs a
/// no-share file handle (the platform these suites run on).
#[cfg(windows)]
#[tokio::test]
pub(crate) async fn checkpoint_restore_reports_a_failed_nested_path_without_masking_partial_success()
 {
    let fixture = Fixture::new().await;
    fixture.write("top.txt", "top-base");
    fixture.write(".gitignore", "node_modules/\n");
    fixture.write("sub/nested/ok.txt", "ok-base");
    fixture.write("sub/nested/blocked", "blocked-base");
    let nested = fixture.ws().join("sub").join("nested");
    nested_git(&nested, &["init"]);
    nested_git(&nested, &["add", "-A"]);
    nested_git(&nested, &["commit", "-m", "nested base"]);
    let slice = fixture.capture("run-1").await;

    // Shadow one nested file with a non-empty directory (the excluded file keeps
    // it non-empty, so git cannot drop it): the file→directory change is
    // acknowledged, and git then fails to overwrite that path while the sibling
    // restores.
    std::fs::remove_file(nested.join("blocked")).expect("remove blocked file");
    std::fs::create_dir_all(nested.join("blocked").join("node_modules")).expect("blocked dir");
    fixture.write("sub/nested/blocked/node_modules/keep", "excluded");
    fixture.write("sub/nested/ok.txt", "ok-changed");

    // Hold a no-share handle on the excluded file: git cannot remove the
    // directory, so exactly this path's checkout fails.
    let _keep_lock = {
        use std::os::windows::fs::OpenOptionsExt;
        std::fs::OpenOptions::new()
            .read(true)
            .share_mode(0)
            .open(nested.join("blocked").join("node_modules").join("keep"))
            .expect("lock the excluded file")
    };

    // The file→directory shadow is a type change, so acknowledge it and let git
    // fail to overwrite the non-empty directory: exactly that path fails.
    // The nested repo is dirty (rewritten directory shadow), so the restore has to
    // take the explicit force override; the behavior under test is the per-path
    // failure attribution below.
    let result = fixture
        .engine
        .restore_execute_for_root(
            WS,
            WS,
            &slice,
            &[String::from("sub/nested/blocked")],
            true,
            &[],
        )
        .await
        .expect("fixture forced restore with acknowledged type change");

    let mut paths: Vec<&str> = result
        .entries
        .iter()
        .map(|entry| entry.path.as_str())
        .collect();
    paths.sort_unstable();
    assert!(
        paths.contains(&"sub/nested/ok.txt"),
        "sibling path listed: {paths:?}"
    );
    assert!(
        paths.contains(&"sub/nested/blocked"),
        "failed path listed: {paths:?}"
    );
    assert_eq!(
        result.counts.failed, 1,
        "exactly one nested path fails: {:?}",
        result.counts
    );
    assert!(
        result.counts.restored >= 1,
        "the sibling path restores: {:?}",
        result.counts
    );
    let failed = result
        .entries
        .iter()
        .find(|entry| entry.path == "sub/nested/blocked")
        .expect("failed entry");
    assert_eq!(
        failed.outcome,
        crate::checkpoint_revert::RestoreItemOutcome::Failed,
        "the shadowed nested path is reported as failed"
    );
}

#[tokio::test]
pub(crate) async fn checkpoint_restore_never_touches_excluded_paths() {
    let fixture = Fixture::new().await;
    fixture.write(".env", "SECRET=base");
    fixture.write(".gitignore", "node_modules/\n");
    fixture.write("node_modules/dep.txt", "dependency-base");
    fixture.write("tracked.txt", "tracked-base");
    let slice = fixture.capture("run-1").await;

    fixture.write("tracked.txt", "tracked-changed");
    fixture.write(".env", "SECRET=changed");
    fixture.write("node_modules/dep.txt", "dependency-changed");
    let env_mtime = fixture.mtime_ms(".env");
    let dep_mtime = fixture.mtime_ms("node_modules/dep.txt");

    let preview = fixture
        .engine
        .restore_preview(WS, &slice)
        .await
        .expect("preview");
    assert_eq!(preview.counts.restore, 1);
    assert_eq!(preview.counts.delete, 0);
    assert!(
            preview
                .entries
                .iter()
                .all(|entry| !entry.path.starts_with(".env")
                    && !entry.path.starts_with("node_modules")),
            "excluded paths never enter the plan: {:?}",
            preview.entries
        );

    let result = fixture.execute(&slice).await;
    assert_eq!(result.counts.restored, 1);
    assert_eq!(fixture.read("tracked.txt"), "tracked-base");
    assert_eq!(
        fixture.read(".env"),
        "SECRET=changed",
        "excluded paths are not restored"
    );
    assert_eq!(fixture.read("node_modules/dep.txt"), "dependency-changed");
    assert_eq!(fixture.mtime_ms(".env"), env_mtime);
    assert_eq!(fixture.mtime_ms("node_modules/dep.txt"), dep_mtime);
}

#[tokio::test]
pub(crate) async fn checkpoint_restore_lock_rejects_a_second_restore_and_recovers() {
    let fixture = Fixture::new().await;
    fixture.write("m.txt", "m-base");
    let slice = fixture.capture("run-1").await;
    fixture.write("m.txt", "m-changed");

    let guard = fixture
        .engine
        .try_lock_restore(WS)
        .expect("fixture restore lock");
    match fixture.engine.restore_execute(WS, &slice, &[]).await {
        Err(RestoreError::RestoreLocked) => {}
        other => panic!("expected RestoreLocked, got {other:?}"),
    }
    assert_eq!(
        fixture.read("m.txt"),
        "m-changed",
        "a locked restore must not mutate the workspace"
    );
    drop(guard);

    let result = fixture.execute(&slice).await;
    assert_eq!(result.counts.restored, 1);
    assert_eq!(fixture.read("m.txt"), "m-base");
}

#[tokio::test]
pub(crate) async fn checkpoint_restore_flags_suspects_for_paths_written_after_the_operation() {
    let fixture = Fixture::new().await;
    fixture.write("m.txt", "m-base");
    let slice = fixture.capture("run-1").await;
    fixture.write("m.txt", "m-changed");
    fixture.write("extra.txt", "extra");

    let context = fixture
        .engine
        .resolve_restore_context(WS, WS, &slice)
        .await
        .expect("context");
    let target = fixture
        .engine
        .resolve_slice_target(&context, &slice)
        .await
        .expect("target");

    // Restore the modified path, then let a concurrent write win the race.
    fixture
        .engine
        .restore_execute(WS, &slice, &[])
        .await
        .expect("restore");
    assert_eq!(fixture.read("m.txt"), "m-base");
    fixture.write("m.txt", "concurrent-write");

    let results = vec![
        RestoreItemResult {
            path: "m.txt".to_string(),
            action: RestoreAction::Restore,
            outcome: RestoreItemOutcome::Restored,
            reason: None,
        },
        RestoreItemResult {
            path: "extra.txt".to_string(),
            action: RestoreAction::Delete,
            outcome: RestoreItemOutcome::Deleted,
            reason: None,
        },
    ];
    let suspects = fixture
        .engine
        .find_suspects(&context, &target, &results)
        .await
        .expect("suspects");
    assert_eq!(
        suspects,
        vec!["m.txt".to_string()],
        "a restored path written afterwards is a suspect"
    );

    // A deleted path that reappeared is a suspect too.
    fixture
        .engine
        .restore_execute(WS, &slice, &[])
        .await
        .expect("replay");
    assert!(!fixture.exists("extra.txt"));
    fixture.write("extra.txt", "written again");
    let results = vec![RestoreItemResult {
        path: "extra.txt".to_string(),
        action: RestoreAction::Delete,
        outcome: RestoreItemOutcome::Deleted,
        reason: None,
    }];
    let suspects = fixture
        .engine
        .find_suspects(&context, &target, &results)
        .await
        .expect("suspects");
    assert_eq!(suspects, vec!["extra.txt".to_string()]);
}

#[tokio::test]
pub(crate) async fn checkpoint_restore_type_conflict_requires_ack_and_executes_after_deletes() {
    let fixture = Fixture::new().await;
    fixture.write("p", "p-base");
    let slice = fixture.capture("run-1").await;

    // The path became a directory containing a file (file → directory).
    fixture.remove("p");
    fixture.write("p/child.txt", "child");

    let preview = fixture
        .engine
        .restore_preview(WS, &slice)
        .await
        .expect("preview");
    assert_eq!(preview.counts.restore, 1);
    assert_eq!(preview.counts.delete, 1);
    assert_eq!(preview.counts.type_conflict, 1);
    let conflict = preview
        .entries
        .iter()
        .find(|entry| entry.state == RestoreEntryState::TypeConflict)
        .expect("type conflict entry");
    assert_eq!(conflict.path, "p");
    assert_eq!(conflict.reason.as_deref(), Some(TYPE_CHANGE_REASON));

    match fixture.engine.restore_execute(WS, &slice, &[]).await {
        Err(RestoreError::TypeChangesUnacknowledged { paths }) => {
            assert_eq!(paths, vec!["p".to_string()]);
        }
        other => panic!("expected TypeChangesUnacknowledged, got {other:?}"),
    }
    assert_eq!(
        fixture.read("p/child.txt"),
        "child",
        "the gate must precede mutation"
    );

    let result = fixture
        .engine
        .restore_execute(WS, &slice, &["p".to_string()])
        .await
        .expect("acknowledged restore");
    assert_eq!(result.counts.restored, 1);
    assert_eq!(result.counts.deleted, 1);
    assert_eq!(result.counts.failed, 0);
    assert!(!fixture.exists("p/child.txt"));
    assert_eq!(fixture.read("p"), "p-base", "the directory became a file");
}

#[tokio::test]
pub(crate) async fn checkpoint_restore_slice_blob_reads_text_and_rejects_caps_and_non_files() {
    let fixture = Fixture::new().await;
    fixture.write("notes.md", "before\n");
    let first = fixture.capture("run-1").await;
    fixture.write("notes.md", "after\n");
    fixture.write("src/new.txt", "created\n");
    let oversized = "a".repeat(usize::try_from(MAX_BLOB_BYTES).expect("cap fits usize") + 1);
    fixture.write("big.txt", &oversized);
    let second = fixture.capture("run-2").await;

    let before = fixture
        .engine
        .slice_blob(WS, &first, "notes.md", MAX_BLOB_BYTES)
        .await
        .expect("first slice blob");
    assert_eq!(String::from_utf8(before.content).expect("utf8"), "before\n");
    let after = fixture
        .engine
        .slice_blob(WS, &second, "notes.md", MAX_BLOB_BYTES)
        .await
        .expect("second slice blob");
    assert_eq!(String::from_utf8(after.content).expect("utf8"), "after\n");

    match fixture
        .engine
        .slice_blob(WS, &first, "src/new.txt", MAX_BLOB_BYTES)
        .await
    {
        Err(RestoreError::PathNotFound { path }) => assert_eq!(path, "src/new.txt"),
        other => panic!("expected PathNotFound, got {other:?}"),
    }
    match fixture.engine.slice_blob(WS, &second, "notes.md", 3).await {
        Err(RestoreError::BlobTooLarge { size, max, path }) => {
            assert_eq!(size, 6);
            assert_eq!(max, 3);
            assert_eq!(path, "notes.md");
        }
        other => panic!("expected BlobTooLarge, got {other:?}"),
    }
    for path in ["../escape.txt", "dir\\file.txt", "/abs.txt"] {
        match fixture
            .engine
            .slice_blob(WS, &second, path, MAX_BLOB_BYTES)
            .await
        {
            Err(RestoreError::InvalidRequest { .. }) => {}
            other => panic!("expected InvalidRequest for {path:?}, got {other:?}"),
        }
    }
    match fixture
        .engine
        .slice_blob(WS, &second, "src", MAX_BLOB_BYTES)
        .await
    {
        Err(RestoreError::InvalidRequest { detail }) => {
            assert!(
                detail.contains("tree"),
                "directory entry rejected: {detail}"
            );
        }
        other => panic!("expected InvalidRequest for a directory, got {other:?}"),
    }
}

#[tokio::test]
pub(crate) async fn checkpoint_restore_unknown_and_malformed_slice_refs_are_not_found() {
    let fixture = Fixture::new().await;
    fixture.write("a.txt", "a");
    let slice = fixture.capture("run-1").await;
    let unknown = "refs/xihe/slices/1700000000000-0123456789abcdef0123456789abcdef01234567";

    for reference in [unknown, "refs/xihe/run-1/end", "not-a-ref"] {
        match fixture.engine.restore_preview(WS, reference).await {
            Err(RestoreError::SliceNotFound(_)) => {}
            other => panic!("expected SliceNotFound for {reference:?}, got {other:?}"),
        }
    }
    match fixture.engine.restore_execute(WS, unknown, &[]).await {
        Err(RestoreError::SliceNotFound(_)) => {}
        other => panic!("expected SliceNotFound, got {other:?}"),
    }
    match fixture
        .engine
        .slice_blob(WS, unknown, "a.txt", MAX_BLOB_BYTES)
        .await
    {
        Err(RestoreError::SliceNotFound(_)) => {}
        other => panic!("expected SliceNotFound, got {other:?}"),
    }

    // A missing workspace is an explicit unavailable, not an empty plan.
    let missing = TempDir::new().expect("tempdir");
    let missing_engine = ShadowGit::new(missing.path());
    missing_engine.set_declared_roots(
        WS,
        vec![(
            WS.to_string(),
            missing.path().join(WS).to_string_lossy().into_owned(),
        )],
    );
    match missing_engine.restore_preview(WS, &slice).await {
        Err(RestoreError::Unavailable { reason, .. }) => {
            assert_eq!(reason, RESTORE_REASON_WORKSPACE_UNKNOWN);
        }
        other => panic!("expected Unavailable, got {other:?}"),
    }
}

#[tokio::test]
pub(crate) async fn checkpoint_restore_probe_failure_maps_git_unavailable() {
    let temp = TempDir::new().expect("tempdir");
    std::fs::create_dir_all(temp.path().join(WS)).expect("workspace");
    let engine = ShadowGit::new(temp.path()).with_git_binary("xihe-runtime-missing-git-binary");
    match engine
        .restore_preview(
            WS,
            "refs/xihe/slices/1700000000000-0123456789abcdef0123456789abcdef01234567",
        )
        .await
    {
        Err(RestoreError::Unavailable { reason, .. }) => {
            assert_eq!(reason, RESTORE_REASON_GIT_UNAVAILABLE);
        }
        other => panic!("expected Unavailable, got {other:?}"),
    }
}
