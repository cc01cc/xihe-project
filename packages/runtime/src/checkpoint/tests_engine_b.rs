#[tokio::test]
async fn checkpoint_capture_no_change_writes_no_ref_and_change_writes_a_slice() {
    let temp = TempDir::new().expect("tempdir");
    let workspace = temp.path().join("ws1");
    std::fs::create_dir_all(workspace.join("src")).expect("workspace");
    std::fs::write(workspace.join("src/main.txt"), "hello\n").expect("fixture file");
    let engine = ShadowGit::new(temp.path());
    declare_workspace_root(&engine, "ws1");
    if !require_git(&engine).await {
        return;
    }

    let first = engine
        .capture("ws1", "ws1", "run-smoke", "tester", "call-1", false)
        .await
        .expect("first capture");
    assert!(!first.no_change);
    assert_eq!(first.state, "captured");
    let slice_ref = first.slice_ref.clone().expect("slice ref");
    assert!(slice_ref.starts_with(SLICE_REF_PREFIX));
    let parsed = parse_slice_ref(&slice_ref).expect("canonical slice ref");
    assert_eq!(parsed.commit, first.commit.clone().expect("commit"));
    assert_eq!(first.changed_files, Vec::new(), "no tail means no diff");
    assert_eq!(first.predecessor, None);
    assert!(
        first
            .captured_at
            .as_deref()
            .is_some_and(|value| value.ends_with('Z')),
        "capturedAt must be RFC3339 UTC: {:?}",
        first.captured_at
    );

    // A second capture of the same tree: no change, no ref.
    let second = engine
        .capture("ws1", "ws1", "run-second", "tester", "call-2", false)
        .await
        .expect("second capture");
    assert!(second.no_change, "identical tree must not write a slice");
    assert_eq!(second.slice_ref, None);
    assert_eq!(second.commit, None);
    assert_eq!(second.changed_files, Vec::new());
    assert_eq!(second.predecessor.as_deref(), Some(slice_ref.as_str()));

    // A real change: new slice with the changed file and the tail as predecessor.
    std::fs::write(workspace.join("src/main.txt"), "hello again\n").expect("write");
    std::fs::write(workspace.join("added.txt"), "added\n").expect("write");
    let third = engine
        .capture("ws1", "ws1", "run-third", "tester", "call-3", true)
        .await
        .expect("third capture");
    assert!(!third.no_change);
    assert_eq!(third.state, "abnormal-captured");
    assert_eq!(third.predecessor.as_deref(), Some(slice_ref.as_str()));
    let mut changed: Vec<(String, String)> = third
        .changed_files
        .iter()
        .map(|file| (file.status.clone(), file.path.clone()))
        .collect();
    changed.sort();
    assert_eq!(
        changed,
        vec![
            ("A".to_string(), "added.txt".to_string()),
            ("M".to_string(), "src/main.txt".to_string()),
        ]
    );

    // The slice commit is a root commit (no parent).
    let shadow = engine.shadow_git_dir("ws1").expect("shadow dir");
    let env = engine.isolated_env(&shadow, &workspace, None);
    let commit = third.commit.clone().expect("commit");
    let parents = engine
        .run_git_checked(
            &["rev-list", "--parents", "-n", "1", &commit],
            &env,
            None,
            engine.call_timeout,
        )
        .await
        .expect("rev-list");
    let parents = String::from_utf8_lossy(&parents);
    assert_eq!(
        parents.split_whitespace().count(),
        1,
        "slice commits have no parent: {parents}"
    );
}

#[tokio::test]
async fn checkpoint_retention_counts_slices_and_keeps_the_newest() {
    let temp = TempDir::new().expect("tempdir");
    let workspace = temp.path().join("ws1");
    std::fs::create_dir_all(&workspace).expect("workspace");
    let engine = ShadowGit::new(temp.path());
    declare_workspace_root(&engine, "ws1");
    if !require_git(&engine).await {
        return;
    }

    let mut slice_refs = Vec::new();
    for index in 1..=4 {
        std::fs::write(workspace.join("file.txt"), format!("version {index}\n"))
            .expect("fixture write");
        let outcome = engine
            .capture(
                "ws1",
                "ws1",
                &format!("run-{index:02}"),
                "tester",
                "call",
                false,
            )
            .await
            .expect("capture");
        slice_refs.push(outcome.slice_ref.expect("slice written"));
    }

    let report = engine.retention_gc("ws1", 2, 30).await.expect("retention");
    assert_eq!(report.deleted_slices.len(), 2);
    assert_eq!(report.deleted_slices[0], slice_refs[0], "oldest first");
    assert_eq!(report.kept, 2);
    assert!(report.gc_ran);

    let shadow = engine.shadow_git_dir("ws1").expect("shadow dir");
    let env = engine.isolated_env(&shadow, &workspace, None);
    let remaining = String::from_utf8_lossy(
        &engine
            .run_git_checked(
                &["for-each-ref", "--format=%(refname)", SLICE_REF_PREFIX],
                &env,
                None,
                engine.call_timeout,
            )
            .await
            .expect("for-each-ref"),
    )
    .to_string();
    assert!(!remaining.contains(&slice_refs[0]));
    assert!(remaining.contains(&slice_refs[3]));

    // TTL-only sweep deletes every slice older than the cutoff.
    let ttl_report = engine.retention_gc("ws1", 50, 0).await.expect("ttl sweep");
    assert_eq!(ttl_report.deleted_slices.len(), 2);
    assert_eq!(ttl_report.kept, 0);
}

#[test]
fn checkpoint_porcelain_status_parser_handles_renames_and_malformed_tails() {
    let entries = parse_porcelain_status_z(b" M tracked.txt\0?? new.txt\0R  b.txt\0a.txt\0");
    assert_eq!(
        entries,
        vec![
            GitStatusEntry {
                status: " M".to_string(),
                path: "tracked.txt".to_string(),
            },
            GitStatusEntry {
                status: "??".to_string(),
                path: "new.txt".to_string(),
            },
            GitStatusEntry {
                status: "R ".to_string(),
                path: "b.txt".to_string(),
            },
        ],
        "rename records consume the original-path field without reporting it"
    );
    assert!(parse_porcelain_status_z(b"").is_empty());
    assert!(parse_porcelain_status_z(b"X\0").is_empty());
}

#[tokio::test]
async fn checkpoint_workspace_git_status_reports_repo_non_repo_and_missing_dir() {
    let temp = TempDir::new().expect("tempdir");
    let workspace = temp.path().join("ws1");
    std::fs::create_dir_all(&workspace).expect("workspace");
    let engine = ShadowGit::new(temp.path());
    let capability = engine.probe().await;
    assert!(
        capability.available,
        "git-status requires a real host git: {capability:?}"
    );

    let non_repo = engine
        .workspace_git_status("ws1")
        .await
        .expect("non-repo status");
    assert!(!non_repo.is_repository);
    assert!(non_repo.entries.is_empty());

    let missing = TempDir::new().expect("tempdir");
    let error = ShadowGit::new(missing.path())
        .workspace_git_status("ws1")
        .await
        .expect_err("missing workspace must fail explicitly");
    assert!(matches!(error, CheckpointError::WorkspaceMissing(_)));
}

#[tokio::test]
async fn checkpoint_dual_write_covers_no_change_and_git_mode_creates_no_store() {
    let temp = TempDir::new().expect("tempdir");
    let workspace = temp.path().join("ws1");
    std::fs::create_dir_all(&workspace).expect("workspace");
    std::fs::write(workspace.join("a.txt"), "alpha\n").expect("file");
    let store_root = temp.path().join(".xihe-store");
    let mut engine = ShadowGit::new(temp.path());
    declare_workspace_root(&engine, "ws1");
    if !require_git(&engine).await {
        return;
    }

    let first = engine
        .capture("ws1", "ws1", "run-git", "tester", "call-git", false)
        .await
        .expect("git capture");
    assert!(!first.no_change);
    assert!(!store_root.exists(), "git mode must not create a store");
    assert!(engine.store_root().is_none());
    assert_eq!(engine.store_failures(), 0);

    engine
        .configure_checkpoint_storage(CheckpointStorageMode::Dual, &store_root)
        .expect("configure dual store");
    let store = Store::open(&store_root).expect("open store");
    let second = engine
        .capture("ws1", "ws1", "run-dual", "tester", "call-dual", false)
        .await
        .expect("dual capture");
    assert!(
        second.no_change,
        "git no-change still needs the first store slice"
    );
    let slices: Vec<_> = std::fs::read_dir(store.slice_dir("ws1"))
        .expect("slice dir")
        .flatten()
        .filter(|entry| entry.path().extension().is_some_and(|ext| ext == "json"))
        .collect();
    assert_eq!(
        slices.len(),
        1,
        "first dual capture must write one store slice"
    );
    assert_eq!(engine.store_failures(), 0);
}

#[tokio::test]
async fn checkpoint_dual_store_failure_does_not_fail_git_capture() {
    let temp = TempDir::new().expect("tempdir");
    let workspace = temp.path().join("ws1");
    std::fs::create_dir_all(&workspace).expect("workspace");
    std::fs::write(workspace.join("a.txt"), "alpha\n").expect("file");
    let store_root = temp.path().join(".xihe-store");
    let mut engine = ShadowGit::new(temp.path());
    declare_workspace_root(&engine, "ws1");
    if !require_git(&engine).await {
        return;
    }
    engine
        .configure_checkpoint_storage(CheckpointStorageMode::Dual, &store_root)
        .expect("configure dual");
    let store = Store::open(&store_root).expect("open store");
    let guard = store.lock_root("ws1").expect("hold root store lock");

    let outcome = engine
        .capture("ws1", "ws1", "run-locked", "tester", "call-locked", false)
        .await
        .expect("git capture must remain authoritative");
    assert!(!outcome.no_change);
    assert_eq!(
        engine.store_failures(),
        1,
        "locked store must count one failure"
    );
    drop(guard);

    let retry = engine
        .capture("ws1", "ws1", "run-retry", "tester", "call-retry", false)
        .await
        .expect("retry capture");
    assert!(retry.no_change);
    assert_eq!(engine.store_failures(), 1);
    let slices = std::fs::read_dir(store.slice_dir("ws1"))
        .expect("slice dir")
        .count();
    assert_eq!(slices, 1, "next capture backfills the store slice");
}

#[tokio::test]
async fn self_capture_writes_store_and_refs_sidecar() {
    use crate::checkpoint_store::preflight::{PreflightOptions, run_preflight};

    let temp = TempDir::new().expect("tempdir");
    let workspace = temp.path().join("ws1");
    std::fs::create_dir_all(&workspace).expect("workspace");
    std::fs::write(workspace.join("a.txt"), "self").expect("file");
    let store_root = temp.path().join(".xihe-store");
    let mut engine = ShadowGit::new(temp.path()).with_nested_repo_policy(NestedRepoPolicy::Opaque);
    declare_workspace_root(&engine, "ws1");
    if !require_git(&engine).await {
        return;
    }
    engine
        .configure_checkpoint_storage(CheckpointStorageMode::Self_, &store_root)
        .expect("configure self");
    let outcome = engine
        .capture("ws1", "ws1", "run-self-1", "tester", "call-self-1", false)
        .await
        .expect("self capture");
    let git_ref = outcome.slice_ref.expect("git ref");
    let store = Store::open(&store_root).expect("store");
    let record = refs::read_ref(&store, "ws1", &git_ref)
        .expect("ref read")
        .expect("ref sidecar");
    assert_eq!(record.source, "capture");
    assert_eq!(record.git_ref, git_ref);
    assert!(!record.git_tree.is_empty());
    assert!(
        store
            .slice_dir("ws1")
            .join(format!("{}.json", record.store_slice_id))
            .is_file()
    );

    let shadow = engine.shadow_git_dir("ws1").expect("shadow");
    let mut shadows = HashMap::new();
    shadows.insert("ws1".to_string(), shadow);
    let report = run_preflight(
        &store,
        &PreflightOptions {
            roots: vec!["ws1".into()],
            shadow_git_dirs: shadows,
            ..PreflightOptions::default()
        },
    )
    .expect("preflight");
    assert!(report.ok, "{report:?}");
    assert_eq!(report.roots[0].mapped_refs, 1);
    assert_eq!(report.roots[0].unmapped_slices.len(), 0);
}

#[tokio::test]
async fn self_capture_store_failure_is_hard_failure() {
    let temp = TempDir::new().expect("tempdir");
    let workspace = temp.path().join("ws1");
    std::fs::create_dir_all(&workspace).expect("workspace");
    std::fs::write(workspace.join("a.txt"), "self").expect("file");
    let store_root = temp.path().join(".xihe-store");
    let mut engine = ShadowGit::new(temp.path());
    declare_workspace_root(&engine, "ws1");
    if !require_git(&engine).await {
        return;
    }
    engine
        .configure_checkpoint_storage(CheckpointStorageMode::Self_, &store_root)
        .expect("configure self");
    std::fs::remove_dir_all(&store_root).expect("remove store");
    let error = engine
        .capture(
            "ws1",
            "ws1",
            "run-self-fail",
            "tester",
            "call-self-fail",
            false,
        )
        .await
        .expect_err("store failure must fail capture");
    assert!(
        matches!(error, CheckpointError::StoreCaptureFailed { .. }),
        "{error:?}"
    );
    assert!(engine.store_failures() > 0);
}

#[tokio::test]
async fn self_capture_refs_failure_fails_then_retry_repairs_mapping() {
    let temp = TempDir::new().expect("tempdir");
    let workspace = temp.path().join("ws1");
    std::fs::create_dir_all(&workspace).expect("workspace");
    std::fs::write(workspace.join("a.txt"), "self").expect("file");
    let store_root = temp.path().join(".xihe-store");
    let mut engine = ShadowGit::new(temp.path()).with_nested_repo_policy(NestedRepoPolicy::Opaque);
    declare_workspace_root(&engine, "ws1");
    if !require_git(&engine).await {
        return;
    }
    engine
        .configure_checkpoint_storage(CheckpointStorageMode::Self_, &store_root)
        .expect("configure self");
    std::fs::write(store_root.join("index/refs"), "not a directory").expect("refs blocker");
    let error = engine
        .capture(
            "ws1",
            "ws1",
            "run-refs-fail",
            "tester",
            "call-refs-fail",
            false,
        )
        .await
        .expect_err("refs failure must fail capture");
    assert!(
        matches!(error, CheckpointError::StoreCaptureFailed { .. }),
        "{error:?}"
    );
    let store = Store::open(&store_root).expect("store");
    let slices: Vec<_> = std::fs::read_dir(store.slice_dir("ws1"))
        .expect("slice dir")
        .flatten()
        .map(|entry| entry.path())
        .collect();
    assert_eq!(slices.len(), 1, "store slice remains explicitly orphaned");
    std::fs::remove_file(store_root.join("index/refs")).expect("remove refs blocker");

    let repaired = engine
        .capture(
            "ws1",
            "ws1",
            "run-refs-repair",
            "tester",
            "call-refs-repair",
            false,
        )
        .await
        .expect("retry capture");
    assert!(repaired.no_change);
    let git_ref = repaired
        .predecessor
        .expect("predecessor ref for no-change retry");
    let record = refs::read_ref(&store, "ws1", &git_ref)
        .expect("ref read")
        .expect("repaired ref");
    assert_eq!(record.source, "capture");
}
