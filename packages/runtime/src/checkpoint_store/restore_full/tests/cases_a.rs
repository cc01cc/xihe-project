use super::*;

#[test]
pub(crate) fn full_restore_writes_and_deletes_only_tail_paths() {
    let workspace = workspace();
    let root = workspace.path().join("ws");
    let store_dir = workspace.path().join("store");
    fs::create_dir_all(&root).expect("root");
    write(&root.join("a.txt"), "one");
    write(&root.join(".gitignore"), "ignored.txt\n");
    let store = Store::init(&store_dir).expect("store");
    let first = capture_root(&store, &root, "ws-1", None, None).expect("first");
    write(&root.join("b.txt"), "two");
    write(&root.join("dir/c.txt"), "three");
    let second = capture_root(&store, &root, "ws-1", None, None).expect("second");
    assert!(!first.no_change && !second.no_change);
    write(&root.join("new.txt"), "new");
    write(&root.join("ignored.txt"), "ignored");

    let stats = restore_full(
        &store,
        "ws-1",
        &first.slice_id,
        &root,
        &FullRestoreOptions::default(),
    )
    .expect("restore");
    assert_eq!(stats.deleted, 2, "b and dir/c");
    assert_eq!(fs::read_to_string(root.join("a.txt")).expect("a"), "one");
    assert!(!root.join("b.txt").exists());
    assert!(!root.join("dir").exists(), "empty dir must be pruned");
    assert_eq!(
        fs::read_to_string(root.join("new.txt")).expect("new"),
        "new"
    );
    assert_eq!(
        fs::read_to_string(root.join("ignored.txt")).expect("ignored"),
        "ignored"
    );
    assert!(!root.join(RESTORE_MARKER).exists());
    assert!(!root.join(RESTORE_TRASH).exists());
}

#[test]
pub(crate) fn modified_deletion_is_preserved_unless_forced() {
    let workspace = workspace();
    let root = workspace.path().join("ws");
    let store_dir = workspace.path().join("store");
    fs::create_dir_all(&root).expect("root");
    write(&root.join("a.txt"), "one");
    let store = Store::init(&store_dir).expect("store");
    let first = capture_root(&store, &root, "ws-1", None, None).expect("first");
    write(&root.join("b.txt"), "two");
    capture_root(&store, &root, "ws-1", None, None).expect("second");
    write(&root.join("b.txt"), "modified");

    let stats = restore_full(
        &store,
        "ws-1",
        &first.slice_id,
        &root,
        &FullRestoreOptions::default(),
    )
    .expect("restore");
    assert_eq!(stats.deleted, 0);
    assert_eq!(stats.skipped_modified_deletions, vec!["b.txt"]);
    assert_eq!(
        fs::read_to_string(root.join("b.txt")).expect("modified preserved"),
        "modified"
    );

    let forced = restore_full(
        &store,
        "ws-1",
        &first.slice_id,
        &root,
        &FullRestoreOptions {
            force_modified_deletions: true,
            ..FullRestoreOptions::default()
        },
    )
    .expect("forced restore");
    assert_eq!(forced.deleted, 1);
    assert!(!root.join("b.txt").exists());
}

#[test]
pub(crate) fn symlink_manifest_fails_before_marker_or_mutation() {
    let workspace = workspace();
    let root = workspace.path().join("ws");
    fs::create_dir_all(&root).expect("root");
    write(&root.join("keep.txt"), "keep");
    let store = Store::init(workspace.path().join("store")).expect("store");
    let slice_id = "0000000000001-symlink";
    symlink_slice(&store, "ws-1", slice_id);
    let error = restore_full(
        &store,
        "ws-1",
        slice_id,
        &root,
        &FullRestoreOptions::default(),
    )
    .expect_err("symlink must fail");
    assert!(
        matches!(error, FullRestoreError::SymlinkUnsupported(_)),
        "{error:?}"
    );
    assert_eq!(
        fs::read_to_string(root.join("keep.txt")).expect("keep"),
        "keep"
    );
    assert!(!root.join(RESTORE_MARKER).exists());
}

#[test]
pub(crate) fn capture_static_excludes_restore_marker_and_trash() {
    let workspace = workspace();
    let root = workspace.path().join("ws");
    fs::create_dir_all(&root).expect("root");
    write(&root.join("a.txt"), "one");
    write(&root.join(RESTORE_MARKER), "{}");
    write(&root.join(RESTORE_TRASH).join("old.txt"), "trash");
    let store = Store::init(workspace.path().join("store")).expect("store");
    let capture = capture_root(&store, &root, "ws-1", None, None).expect("capture");
    let bytes = fs::read(store.manifest_path(&capture.manifest_id)).expect("manifest");
    let manifest = Manifest::parse_verified(&bytes, &capture.manifest_id).expect("parse");
    assert_eq!(
        manifest
            .entries
            .iter()
            .map(|entry| entry.path.as_str())
            .collect::<Vec<_>>(),
        vec!["a.txt"]
    );
}

#[test]
pub(crate) fn crash_after_files_leaves_marker_and_resume_completes() {
    let workspace = workspace();
    let root = workspace.path().join("ws");
    fs::create_dir_all(&root).expect("root");
    write(&root.join("a.txt"), "a");
    write(&root.join("b.txt"), "b");
    let store = Store::init(workspace.path().join("store")).expect("store");
    let capture = capture_root(&store, &root, "ws-1", None, None).expect("capture");
    fs::write(root.join("a.txt"), "changed-a").expect("mutate a");
    fs::write(root.join("b.txt"), "changed-b").expect("mutate b");
    let crash = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        restore_full(
            &store,
            "ws-1",
            &capture.slice_id,
            &root,
            &FullRestoreOptions {
                fail_after_files: Some(1),
                ..FullRestoreOptions::default()
            },
        )
        .expect("injected panic must not return")
    }));
    assert!(crash.is_err(), "restore crash hook must panic");
    assert!(root.join(RESTORE_MARKER).exists(), "marker must remain");
    assert!(restore_status(&root).expect("status").incomplete);
    let resumed = restore_full(
        &store,
        "ws-1",
        &capture.slice_id,
        &root,
        &FullRestoreOptions {
            resume_same_target: true,
            ..FullRestoreOptions::default()
        },
    )
    .expect("resume");
    assert!(resumed.restored >= 1);
    assert!(!root.join(RESTORE_MARKER).exists());
}

#[test]
pub(crate) fn failed_restore_leaves_marker_and_quarantine_for_recovery() {
    let workspace = workspace();
    let root = workspace.path().join("ws");
    fs::create_dir_all(&root).expect("root");
    write(&root.join("a.txt"), "one");
    let store = Store::init(workspace.path().join("store")).expect("store");
    let first = capture_root(&store, &root, "ws-1", None, None).expect("first");
    write(&root.join("b.txt"), "two");
    let second = capture_root(&store, &root, "ws-1", None, None).expect("second");
    let error = restore_full(
        &store,
        "ws-1",
        &first.slice_id,
        &root,
        &FullRestoreOptions {
            fail_after_deletes: true,
            ..FullRestoreOptions::default()
        },
    )
    .expect_err("injected failure");
    assert!(matches!(error, FullRestoreError::Io { .. }), "{error:?}");
    assert!(!root.join("b.txt").exists(), "b was quarantined");
    assert!(root.join(RESTORE_MARKER).exists(), "marker must remain");
    let trash = root.join(RESTORE_TRASH);
    let mut recovered = None;
    for entry in fs::read_dir(&trash).expect("trash dir") {
        let restore_dir = entry.expect("trash entry").path();
        let candidate = restore_dir.join("b.txt");
        if candidate.exists() {
            recovered = Some(fs::read_to_string(candidate).expect("quarantined b"));
        }
    }
    assert_eq!(recovered.as_deref(), Some("two"));
    let status = restore_status(&root).expect("status");
    assert!(status.incomplete);
    assert_eq!(
        status.marker.as_ref().expect("marker").target_slice,
        first.slice_id
    );
    assert!(
        status
            .message
            .as_deref()
            .is_some_and(|message| message.contains("quarantined"))
    );
    let blocked = restore_full(
        &store,
        "ws-1",
        &second.slice_id,
        &root,
        &FullRestoreOptions {
            resume_same_target: true,
            ..FullRestoreOptions::default()
        },
    )
    .expect_err("different target must not resume");
    assert!(
        matches!(blocked, FullRestoreError::RestoreIncomplete(_)),
        "{blocked:?}"
    );
    assert!(root.join(RESTORE_MARKER).exists());
    let resumed = restore_full(
        &store,
        "ws-1",
        &first.slice_id,
        &root,
        &FullRestoreOptions {
            resume_same_target: true,
            ..FullRestoreOptions::default()
        },
    )
    .expect("resume same target");
    assert_eq!(resumed.restored, 1);
    assert!(!root.join(RESTORE_MARKER).exists());
    assert!(!root.join(RESTORE_TRASH).exists());
    assert!(!restore_status(&root).expect("status").incomplete);
}

#[test]
pub(crate) fn preview_and_restore_share_the_same_plan() {
    let workspace = workspace();
    let root = workspace.path().join("ws");
    fs::create_dir_all(&root).expect("root");
    write(&root.join("a.txt"), "one");
    let store = Store::init(workspace.path().join("store")).expect("store");
    let first = capture_root(&store, &root, "ws-1", None, None).expect("first");
    write(&root.join("b.txt"), "two");
    capture_root(&store, &root, "ws-1", None, None).expect("second");
    write(&root.join("b.txt"), "modified");

    let preview = preview_full(
        &store,
        "ws-1",
        &first.slice_id,
        &root,
        &FullRestoreOptions::default(),
    )
    .expect("preview");
    assert_eq!(preview.restore, 1, "a.txt");
    assert_eq!(preview.delete, 0, "b.txt is modified and preserved");
    assert_eq!(preview.skipped_modified, vec!["b.txt"]);

    let stats = restore_full(
        &store,
        "ws-1",
        &first.slice_id,
        &root,
        &FullRestoreOptions::default(),
    )
    .expect("restore");
    assert_eq!(preview.restore, stats.restored);
    assert_eq!(preview.delete, stats.deleted);
    assert_eq!(preview.skipped_modified, stats.skipped_modified_deletions);

    let preview_force = preview_full(
        &store,
        "ws-1",
        &first.slice_id,
        &root,
        &FullRestoreOptions {
            force_modified_deletions: true,
            ..FullRestoreOptions::default()
        },
    )
    .expect("preview force");
    assert_eq!(preview_force.delete, 1);
    let force = restore_full(
        &store,
        "ws-1",
        &first.slice_id,
        &root,
        &FullRestoreOptions {
            force_modified_deletions: true,
            ..FullRestoreOptions::default()
        },
    )
    .expect("force restore");
    assert_eq!(preview_force.delete, force.deleted);
}

#[test]
pub(crate) fn single_restore_reuses_safety_and_rejects_escape() {
    let workspace = workspace();
    let root = workspace.path().join("ws");
    fs::create_dir_all(&root).expect("root");
    write(&root.join("a.txt"), "one");
    let store = Store::init(workspace.path().join("store")).expect("store");
    let first = capture_root(&store, &root, "ws-1", None, None).expect("first");
    write(&root.join("b.txt"), "two");
    capture_root(&store, &root, "ws-1", None, None).expect("second");
    write(&root.join("b.txt"), "modified");

    let scoped = restore_path(
        &store,
        "ws-1",
        &first.slice_id,
        &root,
        "b.txt",
        &FullRestoreOptions::default(),
    )
    .expect("single restore");
    assert_eq!(scoped.skipped_modified_deletions, vec!["b.txt"]);
    assert_eq!(
        fs::read_to_string(root.join("b.txt")).expect("b"),
        "modified"
    );
    assert_eq!(fs::read_to_string(root.join("a.txt")).expect("a"), "one");

    let forced = restore_path(
        &store,
        "ws-1",
        &first.slice_id,
        &root,
        "b.txt",
        &FullRestoreOptions {
            force_modified_deletions: true,
            ..FullRestoreOptions::default()
        },
    )
    .expect("single force");
    assert_eq!(forced.deleted, 1);
    assert!(!root.join("b.txt").exists());

    write(&root.join("b.txt"), "quarantine-me");
    let failure = restore_path(
        &store,
        "ws-1",
        &first.slice_id,
        &root,
        "b.txt",
        &FullRestoreOptions {
            force_modified_deletions: true,
            fail_after_deletes: true,
            ..FullRestoreOptions::default()
        },
    )
    .expect_err("injected failure");
    assert!(
        matches!(failure, FullRestoreError::Io { .. }),
        "{failure:?}"
    );
    assert!(!root.join("b.txt").exists());
    assert!(root.join(RESTORE_MARKER).exists());
    assert!(
        trash_entries(&root)
            .iter()
            .any(|path| path.ends_with("b.txt"))
    );
    fs::remove_file(root.join(RESTORE_MARKER)).expect("clear recovered marker");
    fs::remove_dir_all(root.join(RESTORE_TRASH)).expect("clear recovered trash");

    let escape = restore_path(
        &store,
        "ws-1",
        &first.slice_id,
        &root,
        "../escape",
        &FullRestoreOptions::default(),
    )
    .expect_err("escape must fail");
    assert!(
        matches!(escape, FullRestoreError::UnsafePath(_)),
        "{escape:?}"
    );
    assert!(!root.join(RESTORE_MARKER).exists());
}

#[test]
pub(crate) fn unsafe_trash_base_fails_before_marker() {
    let workspace = workspace();
    let root = workspace.path().join("ws");
    fs::create_dir_all(&root).expect("root");
    write(&root.join("a.txt"), "one");
    fs::write(root.join(RESTORE_TRASH), "not a directory").expect("trash file");
    let store = Store::init(workspace.path().join("store")).expect("store");
    let first = capture_root(&store, &root, "ws-1", None, None).expect("capture");
    let error = restore_full(
        &store,
        "ws-1",
        &first.slice_id,
        &root,
        &FullRestoreOptions::default(),
    )
    .expect_err("trash file must fail");
    assert!(
        matches!(error, FullRestoreError::UnsafePath(_)),
        "{error:?}"
    );
    assert!(!root.join(RESTORE_MARKER).exists());
    assert_eq!(fs::read_to_string(root.join("a.txt")).expect("a"), "one");
}

#[test]
pub(crate) fn existing_marker_blocks_restore() {
    let workspace = workspace();
    let root = workspace.path().join("ws");
    fs::create_dir_all(&root).expect("root");
    write(&root.join("a.txt"), "one");
    let store = Store::init(workspace.path().join("store")).expect("store");
    let first = capture_root(&store, &root, "ws-1", None, None).expect("capture");
    fs::write(
        root.join(RESTORE_MARKER),
        serde_json::to_vec(&serde_json::json!({
            "v": 1,
            "restore_id": "stale",
            "root_id": "ws-1",
            "target_slice": first.slice_id,
            "tail_slice": null,
            "pid": 1,
            "started_at_ms": 0,
        }))
        .expect("marker json"),
    )
    .expect("marker");
    let error = restore_full(
        &store,
        "ws-1",
        &first.slice_id,
        &root,
        &FullRestoreOptions::default(),
    )
    .expect_err("marker must block");
    assert!(
        matches!(error, FullRestoreError::RestoreIncomplete(_)),
        "{error:?}"
    );
    assert_eq!(fs::read_to_string(root.join("a.txt")).expect("a"), "one");

    let status = restore_status(&root).expect("status");
    assert!(status.incomplete);
    assert!(status.marker.is_some());
    assert!(
        status
            .message
            .as_deref()
            .is_some_and(|message| message.contains("interrupted"))
    );
    let resumed = restore_full(
        &store,
        "ws-1",
        &first.slice_id,
        &root,
        &FullRestoreOptions {
            resume_same_target: true,
            ..FullRestoreOptions::default()
        },
    )
    .expect("resume");
    assert_eq!(resumed.restored, 1);
    assert!(!root.join(RESTORE_MARKER).exists());
    assert!(!restore_status(&root).expect("status").incomplete);
}

#[test]
pub(crate) fn full_restore_replaces_existing_file_without_tmp_leftovers() {
    let workspace = workspace();
    let root = workspace.path().join("ws");
    let store_dir = workspace.path().join("store");
    fs::create_dir_all(&root).expect("root");
    write(&root.join("a.txt"), "target");
    let store = Store::init(&store_dir).expect("store");
    let first = capture_root(&store, &root, "ws-1", None, None).expect("capture");
    write(&root.join("a.txt"), "user-change");
    restore_full(
        &store,
        "ws-1",
        &first.slice_id,
        &root,
        &FullRestoreOptions::default(),
    )
    .expect("restore");
    assert_eq!(fs::read_to_string(root.join("a.txt")).expect("a"), "target");
    for entry in fs::read_dir(&root).expect("read root") {
        let name = entry.expect("entry").file_name();
        assert!(
            !name.to_string_lossy().starts_with(".xhs-restore-tmp-"),
            "temp leftover: {name:?}"
        );
    }
}

#[test]
pub(crate) fn large_file_restore_uses_streaming_and_matches_content() {
    let workspace = workspace();
    let root = workspace.path().join("ws");
    fs::create_dir_all(&root).expect("root");
    let content: Vec<u8> = (0..(9 * 1024 * 1024))
        .map(|index| (index % 251) as u8)
        .collect();
    fs::write(root.join("large.bin"), &content).expect("large file");
    let store = Store::init(workspace.path().join("store")).expect("store");
    let capture = capture_root(&store, &root, "ws-1", None, None).expect("capture");
    fs::write(root.join("large.bin"), b"mutated").expect("mutate");
    let stats = restore_full(
        &store,
        "ws-1",
        &capture.slice_id,
        &root,
        &FullRestoreOptions::default(),
    )
    .expect("streaming restore");
    assert_eq!(stats.restored, 1);
    let restored = fs::read(root.join("large.bin")).expect("restored");
    assert_eq!(restored.len(), content.len());
    assert_eq!(blob_hash(&restored), blob_hash(&content));
}

#[test]
pub(crate) fn batch_restore_chunks_at_checkout_chunk_size() {
    let workspace = workspace();
    let root = workspace.path().join("ws");
    fs::create_dir_all(&root).expect("root");
    let mut paths = Vec::new();
    for index in 0..70 {
        let relative = format!("files/f{index:02}.txt");
        write(&root.join(&relative), &format!("content-{index}"));
        paths.push(relative);
    }
    let store = Store::init(workspace.path().join("store")).expect("store");
    let capture = capture_root(&store, &root, "ws-1", None, None).expect("capture");
    let selected = paths[..65].to_vec();
    for relative in &paths {
        fs::write(root.join(relative), "mutated").expect("mutate");
    }
    let stats = restore_paths(
        &store,
        "ws-1",
        &capture.slice_id,
        &root,
        &selected,
        &FullRestoreOptions::default(),
    )
    .expect("batch restore");
    assert_eq!(stats.restored, 65);
    assert_eq!(stats.chunks_executed, 2);
    assert_eq!(
        fs::read_to_string(root.join(&paths[0])).expect("first"),
        "content-0"
    );
    assert_eq!(
        fs::read_to_string(root.join(&paths[64])).expect("65th"),
        "content-64"
    );
    assert_eq!(
        fs::read_to_string(root.join(&paths[65])).expect("unselected"),
        "mutated",
        "paths outside the batch must stay untouched"
    );
}
