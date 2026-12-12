// `include!`ed into `mod tests` in `checkpoint.rs`: inserting the file there keeps
// every test at `checkpoint::tests::<name>`, whereas `mod tests_engine;` would nest
// it one level deeper and silently break a filter that names the flat path.

async fn require_git(engine: &ShadowGit) -> bool {
    let capability = engine.probe().await;
    assert!(
        capability.available,
        "checkpoint shadow-git tests require a real host git >= 2.20 (spec/test-migration §8): {capability:?}"
    );
    true
}

#[test]
fn checkpoint_parse_git_version_accepts_platform_suffixes() {
    assert_eq!(
        parse_git_version("git version 2.55.0.windows.2"),
        Some((2, 55))
    );
    assert_eq!(parse_git_version("git version 2.20.1"), Some((2, 20)));
    assert_eq!(
        parse_git_version("git version 2.39.3 (Apple Git-145)"),
        Some((2, 39))
    );
    assert_eq!(parse_git_version("git version 3.0"), Some((3, 0)));
    assert_eq!(parse_git_version("not git"), None);
    assert_eq!(parse_git_version("git version"), None);
    assert_eq!(parse_git_version("git version abc.def"), None);
}

#[test]
fn checkpoint_parse_name_status_z_covers_modify_add_delete_rename() {
    let bytes = b"M\0modified.txt\0A\0added.txt\0D\0deleted.txt\0R100\0old.txt\0new.txt\0".to_vec();
    let changed = parse_name_status_z(&bytes).expect("parse");
    assert_eq!(changed.len(), 4);
    assert_eq!(changed[0].status, "M");
    assert_eq!(changed[0].path, "modified.txt");
    assert_eq!(changed[0].old_path, None);
    assert_eq!(changed[1].status, "A");
    assert_eq!(changed[1].path, "added.txt");
    assert_eq!(changed[2].status, "D");
    assert_eq!(changed[2].path, "deleted.txt");
    assert_eq!(changed[3].status, "R100");
    assert_eq!(changed[3].old_path.as_deref(), Some("old.txt"));
    assert_eq!(changed[3].path, "new.txt");
    assert_eq!(parse_name_status_z(b"").expect("empty"), Vec::new());
}

#[test]
fn checkpoint_parse_name_status_z_rejects_truncated_rename() {
    let error = parse_name_status_z(b"R100\0only-one.txt\0").expect_err("truncated");
    assert!(error.to_string().contains("truncated"));
}

#[test]
fn checkpoint_parse_slice_ref_accepts_only_canonical_leaves() {
    let hash = "0123456789abcdef0123456789abcdef01234567";
    let name = format!("refs/xihe/slices/1700000000000-{hash}");
    let parsed = parse_slice_ref(&name).expect("canonical slice ref");
    assert_eq!(parsed.epoch_ms, 1_700_000_000_000);
    assert_eq!(parsed.commit, hash);
    assert_eq!(parsed.name, name);

    for rejected in [
        format!("refs/xihe/slices/{hash}-1700000000000"),
        format!("refs/xihe/slices/1700000000000-{}", hash.to_uppercase()),
        format!("refs/xihe/slices/1700000000000-{}", &hash[..39]),
        "refs/xihe/slices/1700000000000-".to_string(),
        "refs/xihe/slices/-0123456789abcdef0123456789abcdef01234567".to_string(),
        "refs/xihe/slices/not-a-slice".to_string(),
        "refs/xihe/run-1/base".to_string(),
        "refs/heads/main".to_string(),
    ] {
        assert!(
            parse_slice_ref(&rejected).is_none(),
            "{rejected:?} must not parse as a slice ref"
        );
    }
    // A short epoch is still a valid, if unusual, capture instant.
    let short = format!("refs/xihe/slices/1-{hash}");
    assert_eq!(parse_slice_ref(&short).expect("short epoch").epoch_ms, 1);
}

#[test]
fn checkpoint_parse_slice_refs_skips_unknown_namespace_entries() {
    let hash = "0123456789abcdef0123456789abcdef01234567";
    let raw = format!(
        "refs/xihe/slices/1700000000001-{hash}\nrefs/xihe/slices/not-a-slice\nrefs/heads/main\nrefs/xihe/slices/1700000000002-{hash}\n"
    );
    let rows = parse_slice_refs(raw.as_bytes());
    assert_eq!(rows.len(), 2);
    assert_eq!(rows[0].epoch_ms, 1_700_000_000_001);
    assert_eq!(rows[1].epoch_ms, 1_700_000_000_002);
}

#[test]
fn checkpoint_parse_staged_gitlinks_extracts_only_mode_160000() {
    let raw = b"100644 e69de29bb2d1d6434b8b29ae775ad8c2e48c5391 0\tfile.txt\0\
160000 0123456789abcdef0123456789abcdef01234567 0\tsub/nested\0\
120000 aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa 0\tlink\0";
    assert_eq!(parse_staged_gitlinks(raw), vec!["sub/nested".to_string()]);
    assert!(parse_staged_gitlinks(b"").is_empty());
}

#[test]
fn checkpoint_parse_nested_dir_records_takes_only_directory_records() {
    // An embedded repo is the only case where git refuses to recurse and
    // emits a single trailing-slash directory record.
    let raw = b"?? top/\0?? deep/nested/\0?? plain.txt\0 M tracked.txt\0";
    assert_eq!(
        parse_nested_dir_records(raw),
        vec!["top".to_string(), "deep/nested".to_string()]
    );
    // Ignored / non-untracked / truncated fragments never become candidates.
    assert!(parse_nested_dir_records(b"").is_empty());
    assert!(parse_nested_dir_records(b"?? \0").is_empty());
    // A path that merely CONTAINS a slash but does not END with one is a file.
    assert!(parse_nested_dir_records(b"?? file/name\0").is_empty());
    assert!(parse_nested_dir_records(b"!! ignored/\0").is_empty());
    assert!(parse_nested_dir_records(b"A  added/\0").is_empty());
    assert!(parse_nested_dir_records(b"??\0").is_empty());
}

#[test]
fn checkpoint_gitignore_literal_is_anchored_and_escaped() {
    assert_eq!(gitignore_literal("dir/file.bin"), "/dir/file.bin");
    assert_eq!(gitignore_literal("a[1]*?.txt"), "/a\\[1\\]\\*\\?.txt");
}

#[test]
fn checkpoint_rejects_invalid_identifiers() {
    assert!(validate_run_id("0192abcd-1234-7abc-9def-0123456789ab").is_ok());
    assert!(validate_run_id("run.2026-09-15_01").is_ok());
    // The reserved C0 capture id must pass unchanged.
    assert!(validate_run_id("c0").is_ok());
    let mut bad_run_ids = vec![
        String::new(),
        "../evil".to_string(),
        "..".to_string(),
        ".hidden".to_string(),
        "trailing.".to_string(),
        "branch.lock".to_string(),
        "a/b".to_string(),
        "a b".to_string(),
        "a~b".to_string(),
        "a^b".to_string(),
        "a:b".to_string(),
    ];
    bad_run_ids.push("x".repeat(MAX_RUN_ID_LEN + 1));
    for bad in bad_run_ids {
        assert!(
            validate_run_id(&bad).is_err(),
            "run id {bad:?} must be rejected"
        );
    }

    assert!(validate_workspace_id("ws1").is_ok());
    for bad in ["", ".xihe-shadow", "a/b", "a.b", "has space"] {
        assert!(
            validate_workspace_id(bad).is_err(),
            "workspace id {bad:?} must be rejected"
        );
    }
}

#[tokio::test]
async fn checkpoint_probe_reports_unavailable_without_panic() {
    let temp = TempDir::new().expect("tempdir");
    let engine = ShadowGit::new(temp.path()).with_git_binary("xihe-runtime-missing-git-binary");
    let capability = engine.probe().await;
    assert!(!capability.available);
    assert!(capability.version.is_none());
    assert!(!capability.detail.is_empty());
    assert_eq!(engine.probe().await, capability);
}

#[test]
fn checkpoint_isolated_env_absolutizes_git_paths() {
    let engine = ShadowGit::new(PathBuf::from(".xihe-workspaces"));
    let env = engine.isolated_env(
        Path::new(".xihe-workspaces/.xihe-shadow/ws1.git"),
        Path::new(".xihe-workspaces/ws1"),
        Some(Path::new(".xihe-workspaces/.xihe-shadow/ws1.git/index")),
    );
    for key in ["GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE"] {
        let value = env
            .iter()
            .find(|(name, _)| name == key)
            .map(|(_, value)| value)
            .unwrap_or_else(|| panic!("{key} missing from isolated env"));
        assert!(
            Path::new(value).is_absolute(),
            "{key} must be absolute, got {value:?}"
        );
    }
}

#[tokio::test]
async fn checkpoint_capture_works_with_relative_host_root() {
    let cwd = std::env::current_dir().expect("cwd");
    let temp = TempDir::new_in(&cwd).expect("tempdir in cwd");
    let relative_root = temp
        .path()
        .strip_prefix(&cwd)
        .expect("tempdir is under cwd")
        .to_path_buf();
    let workspace = temp.path().join("ws1");
    std::fs::create_dir_all(workspace.join("src")).expect("workspace");
    std::fs::write(workspace.join("src/main.txt"), "hello\n").expect("fixture file");

    let engine = ShadowGit::new(&relative_root);
    declare_workspace_root(&engine, "ws1");
    if !require_git(&engine).await {
        return;
    }
    let outcome = engine
        .capture(
            "ws1",
            "ws1",
            "run-relative-root",
            "tester",
            "call-relative",
            false,
        )
        .await
        .expect("capture must work with a relative host root");
    assert!(
        outcome.slice_ref.is_some(),
        "capture must write a slice ref: {outcome:?}"
    );
}

#[tokio::test]
async fn checkpoint_capture_fails_explicitly_without_git() {
    let temp = TempDir::new().expect("tempdir");
    std::fs::create_dir_all(temp.path().join("ws1")).expect("workspace");
    let engine = ShadowGit::new(temp.path()).with_git_binary("xihe-runtime-missing-git-binary");
    declare_workspace_root(&engine, "ws1");
    let error = engine
        .capture("ws1", "ws1", "run-1", "tester", "call-1", false)
        .await
        .expect_err("capture must fail without git");
    assert!(matches!(error, CheckpointError::GitUnavailable(_)));
    let error = engine
        .retention_gc("ws1", 50, 30)
        .await
        .expect_err("retention must fail without git");
    assert!(matches!(error, CheckpointError::GitUnavailable(_)));
}

#[tokio::test]
async fn checkpoint_invalid_run_id_fails_before_any_git_work() {
    let temp = TempDir::new().expect("tempdir");
    let engine = ShadowGit::new(temp.path()).with_git_binary("xihe-runtime-missing-git-binary");
    declare_workspace_root(&engine, "ws1");
    let error = engine
        .capture("ws1", "ws1", "../escape", "tester", "call", false)
        .await
        .expect_err("invalid run id must fail");
    assert!(matches!(
        error,
        CheckpointError::InvalidIdentifier { kind: "run id", .. }
    ));
}

#[tokio::test]
async fn checkpoint_lock_counters_track_capture_and_restore_guards() {
    let temp = TempDir::new().expect("tempdir");
    let engine = ShadowGit::new(temp.path());
    assert_eq!(engine.active_capture_locks(), 0);
    assert_eq!(engine.active_restore_locks(), 0);

    let capture = engine.lock_capture("ws1").await;
    assert_eq!(engine.active_capture_locks(), 1);
    assert_eq!(engine.active_restore_locks(), 0);

    let restore = engine.try_lock_restore("ws1").expect("restore lock");
    assert_eq!(engine.active_restore_locks(), 1);
    assert!(
        engine.try_lock_restore("ws1").is_none(),
        "a second restore lock must fail fast"
    );
    drop(restore);
    assert_eq!(engine.active_restore_locks(), 0);
    assert!(engine.try_lock_restore("ws1").is_some());
    drop(capture);
    assert_eq!(engine.active_capture_locks(), 0);
}

#[test]
fn work_tree_override_uses_registered_path_and_falls_back_to_host_root() {
    let temp = TempDir::new().expect("tempdir");
    let engine = ShadowGit::new(temp.path());
    assert_eq!(
        engine.work_tree("ws1").expect("legacy path"),
        temp.path().join("ws1")
    );

    let direct = temp.path().join("direct-attach").join("ws1");
    engine.set_work_tree_override("ws1", direct.clone());
    assert_eq!(engine.work_tree("ws1").expect("override path"), direct);

    engine.clear_work_tree_override("ws1");
    assert_eq!(
        engine.work_tree("ws1").expect("fallback path"),
        temp.path().join("ws1")
    );

    // Invalid identifiers never install an override.
    engine.set_work_tree_override("../escape", direct);
    assert!(
        engine.work_tree("../escape").is_err(),
        "invalid id must not resolve"
    );
}
