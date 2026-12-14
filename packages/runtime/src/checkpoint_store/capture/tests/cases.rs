use super::*;

#[test]
pub(crate) fn crash_after_files_leaves_store_readable_and_committed_slice_intact() {
    let workspace = workspace();
    for index in 0..10 {
        write_file(
            workspace.path(),
            &format!("files/f{index}.txt"),
            format!("file-{index}").as_bytes(),
        );
    }
    let (_store_dir, store) = store();
    let baseline = capture_root(&store, workspace.path(), "ws-1", None, None).expect("baseline");
    for index in 0..10 {
        write_file(
            workspace.path(),
            &format!("files/f{index}.txt"),
            format!("changed-{index}").as_bytes(),
        );
    }
    let crash = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        capture_root_with_options(
            &store,
            workspace.path(),
            "ws-1",
            None,
            None,
            &CaptureOptions {
                crash_after_files: Some(3),
                ..CaptureOptions::default()
            },
        )
        .expect("injected panic must not return")
    }));
    assert!(crash.is_err(), "crash hook must panic");
    assert_eq!(slice_files(&store, "ws-1"), 1);
    let report = crate::checkpoint_store::fsck::fsck_store(&store, false).expect("fsck");
    assert!(
        report.findings.iter().all(|finding| {
            finding.kind == crate::checkpoint_store::fsck::FsckFindingKind::OrphanBlob
        }),
        "crash may leave orphan blobs, never corrupt references: {report:?}"
    );
    let after = capture_root(&store, workspace.path(), "ws-1", None, None).expect("recover");
    assert_ne!(after.slice_id, baseline.slice_id);
}

#[test]
pub(crate) fn crash_before_slice_commit_leaves_orphan_manifest_only() {
    let workspace = workspace();
    write_file(workspace.path(), "a.txt", b"a");
    let (_store_dir, store) = store();
    capture_root(&store, workspace.path(), "ws-1", None, None).expect("baseline");
    let before_manifests = manifest_files(&store);
    write_file(workspace.path(), "b.txt", b"b");
    let crash = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        capture_root_with_options(
            &store,
            workspace.path(),
            "ws-1",
            None,
            None,
            &CaptureOptions {
                crash_before_slice_commit: true,
                ..CaptureOptions::default()
            },
        )
        .expect("injected panic must not return")
    }));
    assert!(crash.is_err(), "crash hook must panic");
    assert_eq!(slice_files(&store, "ws-1"), 1, "no new slice committed");
    assert!(
        manifest_files(&store) > before_manifests,
        "manifest must already be renamed"
    );
    let report = crate::checkpoint_store::fsck::fsck_store(&store, false).expect("fsck");
    assert!(report.is_clean(), "{report:?}");
    capture_root(&store, workspace.path(), "ws-1", None, None).expect("recover");
}

#[test]
pub(crate) fn capture_writes_blobs_manifest_and_one_slice() {
    let workspace = workspace();
    write_file(workspace.path(), "a.txt", b"alpha");
    write_file(workspace.path(), "dir/b.bin", &[0u8; 1024]);
    let (_store_dir, store) = store();

    let result = capture_root(
        &store,
        workspace.path(),
        "ws-1",
        Some("run-1"),
        Some("user-1"),
    )
    .expect("capture");
    assert!(!result.no_change);
    assert_eq!(result.entry_count, 2);
    assert_eq!(result.hashed_files, 2);
    assert_eq!(slice_files(&store, "ws-1"), 1);
    assert!(store.manifest_path(&result.manifest_id).is_file());
    assert!(
        store
            .slice_dir("ws-1")
            .join(format!("{}.json", result.slice_id))
            .is_file()
    );
}

#[test]
pub(crate) fn second_capture_hits_stat_cache_and_reports_no_change() {
    let workspace = workspace();
    for index in 0..64 {
        write_file(
            workspace.path(),
            &format!("dir/{index:03}.txt"),
            format!("file-{index}").as_bytes(),
        );
    }
    let (_store_dir, store) = store();

    let first = capture_root(&store, workspace.path(), "ws-1", None, None).expect("first");
    let second = capture_root(&store, workspace.path(), "ws-1", None, None).expect("second");
    eprintln!(
        "no-change first={}ms second={}ms cache_hits={} hashed_files={}",
        first.duration_ms, second.duration_ms, second.cache_hits, second.hashed_files
    );
    assert!(!first.no_change);
    assert!(second.no_change);
    assert_eq!(second.slice_id, first.slice_id);
    assert_eq!(second.cache_hits, 64);
    assert_eq!(second.hashed_files, 0);
    assert_eq!(second.blobs_new, 0);
    assert_eq!(slice_files(&store, "ws-1"), 1);
}

#[test]
pub(crate) fn capture_fails_on_oversized_file_before_writing_a_slice() {
    let workspace = workspace();
    let huge = workspace.path().join("huge.bin");
    let file = fs::File::create(&huge).expect("huge");
    file.set_len(MAX_BLOB_RAW_BYTES + 1).expect("set_len");
    let (_store_dir, store) = store();

    let error = capture_root(&store, workspace.path(), "ws-1", None, None)
        .expect_err("oversized file must fail");
    assert!(matches!(error, CaptureError::WalkIssues(_)));
    assert_eq!(slice_files(&store, "ws-1"), 0);
}

#[test]
pub(crate) fn missing_file_read_maps_to_vanished() {
    let error = read_file(Path::new("capture-does-not-exist")).expect_err("missing file");
    assert!(matches!(error, CaptureError::Vanished { .. }), "{error:?}");
}

#[test]
pub(crate) fn capture_fails_when_store_cannot_write_manifest() {
    let workspace = workspace();
    write_file(workspace.path(), "a.txt", b"alpha");
    let (_store_dir, store) = store();
    let manifests = store.root().join("manifests");
    fs::remove_dir_all(&manifests).expect("remove manifests dir");
    fs::write(&manifests, b"not a directory").expect("break manifests");

    let error = capture_root(&store, workspace.path(), "ws-1", None, None)
        .expect_err("store write must fail");
    assert!(matches!(error, CaptureError::Store(_)), "{error:?}");
    assert_eq!(slice_files(&store, "ws-1"), 0);
}

#[test]
pub(crate) fn two_roots_capture_independent_slices() {
    let first_workspace = workspace();
    let second_workspace = workspace();
    write_file(first_workspace.path(), "only-a.txt", b"a");
    write_file(second_workspace.path(), "only-b.txt", b"b");
    let (_store_dir, store) = store();

    let a = capture_root(&store, first_workspace.path(), "root-a", None, None).expect("a");
    let b = capture_root(&store, second_workspace.path(), "root-b", None, None).expect("b");
    assert_ne!(a.slice_id, b.slice_id);
    assert_eq!(slice_files(&store, "root-a"), 1);
    assert_eq!(slice_files(&store, "root-b"), 1);
    let slice_a: serde_json::Value = serde_json::from_slice(
        &fs::read(
            store
                .slice_dir("root-a")
                .join(format!("{}.json", a.slice_id)),
        )
        .expect("read a"),
    )
    .expect("json a");
    assert_eq!(slice_a["root_id"], "root-a");
}

#[test]
pub(crate) fn failed_root_does_not_write_its_own_slice_or_block_other_roots() {
    let good = workspace();
    write_file(good.path(), "good.txt", b"good");
    let bad = workspace();
    let huge = bad.path().join("huge.bin");
    fs::File::create(&huge)
        .expect("huge")
        .set_len(MAX_BLOB_RAW_BYTES + 1)
        .expect("set_len");
    let (_store_dir, store) = store();

    capture_root(&store, good.path(), "good-root", None, None).expect("good root");
    let error =
        capture_root(&store, bad.path(), "bad-root", None, None).expect_err("bad root must fail");
    assert!(matches!(error, CaptureError::WalkIssues(_)), "{error:?}");
    assert_eq!(slice_files(&store, "good-root"), 1);
    assert_eq!(slice_files(&store, "bad-root"), 0);
}

#[test]
pub(crate) fn nested_repo_directory_and_git_file_are_reported() {
    let workspace = workspace();
    write_file(workspace.path(), "nested/file.txt", b"nested");
    fs::create_dir_all(workspace.path().join("nested/.git")).expect("nested git dir");
    write_file(workspace.path(), "worktree/file.txt", b"worktree");
    fs::write(
        workspace.path().join("worktree/.git"),
        b"gitdir: ../.git/worktrees/worktree\n",
    )
    .expect("gitdir file");
    let (_store_dir, store) = store();

    let result =
        capture_root_with_declared_roots(&store, workspace.path(), "ws-1", None, None, &[])
            .expect("capture");
    assert_eq!(result.nested_roots, vec!["nested", "worktree"]);
    let slice: serde_json::Value = serde_json::from_slice(
        &fs::read(
            store
                .slice_dir("ws-1")
                .join(format!("{}.json", result.slice_id)),
        )
        .expect("slice"),
    )
    .expect("slice json");
    assert_eq!(
        slice["nested_roots"],
        serde_json::json!(["nested", "worktree"])
    );
}

#[test]
pub(crate) fn gitmodules_submodule_path_is_reported() {
    let workspace = workspace();
    fs::write(
        workspace.path().join(".gitmodules"),
        b"[submodule \"dep\"]\n\tpath = vendor/dep\n\turl = https://example.invalid/dep\n",
    )
    .expect("gitmodules");
    write_file(workspace.path(), "vendor/dep/file.txt", b"submodule");
    let (_store_dir, store) = store();

    let result =
        capture_root_with_declared_roots(&store, workspace.path(), "ws-1", None, None, &[])
            .expect("capture");
    assert_eq!(result.nested_roots, vec!["vendor/dep"]);
}

#[test]
pub(crate) fn declared_root_is_not_reported_as_nested() {
    let workspace = workspace();
    write_file(workspace.path(), "nested/file.txt", b"nested");
    fs::create_dir_all(workspace.path().join("nested/.git")).expect("nested git dir");
    let (_store_dir, store) = store();

    let result = capture_root_with_declared_roots(
        &store,
        workspace.path(),
        "ws-1",
        None,
        None,
        &["nested".to_owned()],
    )
    .expect("capture");
    assert!(result.nested_roots.is_empty(), "{:?}", result.nested_roots);
}

#[test]
pub(crate) fn opaque_nested_contents_are_excluded_but_metadata_is_kept() {
    let workspace = workspace();
    write_file(workspace.path(), "root.txt", b"root");
    write_file(workspace.path(), "nested/file.txt", b"nested");
    fs::create_dir_all(workspace.path().join("nested/.git")).expect("nested git dir");
    let (_store_dir, store) = store();

    let result = capture_root_with_options(
        &store,
        workspace.path(),
        "ws-1",
        None,
        None,
        &CaptureOptions {
            declared_roots: Vec::new(),
            exclude_opaque_nested: true,
            ..CaptureOptions::default()
        },
    )
    .expect("opaque capture");
    assert_eq!(result.nested_roots, vec!["nested"]);
    assert_eq!(result.entry_count, 1);
    let manifest = read_tail_manifest(
        &store,
        &TailSlice {
            id: result.slice_id.clone(),
            manifest: result.manifest_id.clone(),
        },
    )
    .expect("tail manifest");
    assert_eq!(manifest.entries.len(), 1);
    assert_eq!(manifest.entries[0].path, "root.txt");
    assert!(
        manifest
            .entries
            .iter()
            .all(|entry| !entry.path.starts_with("nested/"))
    );
}

#[test]
pub(crate) fn stat_cache_identity_rejects_replaced_file_with_same_size_and_mtime() {
    let workspace = workspace();
    write_file(workspace.path(), "item.txt", b"aaaa");
    let item = workspace.path().join("item.txt");
    let mtime = fs::metadata(&item)
        .expect("metadata")
        .modified()
        .expect("mtime");
    let (_store_dir, store) = store();

    let first = capture_root(&store, workspace.path(), "ws-1", None, None).expect("first");
    let replacement = workspace.path().join("item.replacement");
    fs::write(&replacement, b"bbbb").expect("replacement content");
    let replacement_file = fs::OpenOptions::new()
        .write(true)
        .open(&replacement)
        .expect("replacement file");
    replacement_file
        .set_modified(mtime)
        .expect("preserve mtime");
    drop(replacement_file);
    fs::remove_file(&item).expect("remove old");
    fs::rename(&replacement, &item).expect("rename replacement");

    let second = capture_root(&store, workspace.path(), "ws-1", None, None).expect("second");
    assert!(
        !second.no_change,
        "identity change must invalidate the cache"
    );
    assert_eq!(second.hashed_files, 1);
    assert_eq!(slice_files(&store, "ws-1"), 2);
    assert_ne!(second.slice_id, first.slice_id);
}

#[test]
#[ignore = "manual 1k/10k capture benchmark; run with --ignored --nocapture"]
pub(crate) fn benchmark_capture_1k_10k() {
    for count in [1_000usize, 10_000] {
        let workspace = workspace();
        for index in 0..count {
            let path = format!("dir/{:04}/file-{index:05}.txt", index / 100);
            write_file(
                workspace.path(),
                &path,
                format!("payload-{index}").as_bytes(),
            );
        }
        let (_store_dir, store) = store();
        let started = Instant::now();
        let cold = capture_root(&store, workspace.path(), "bench", None, None).expect("cold");
        let cold_wall = started.elapsed().as_millis() as u64;
        let started = Instant::now();
        let warm = capture_root(&store, workspace.path(), "bench", None, None).expect("warm");
        let warm_wall = started.elapsed().as_millis() as u64;
        eprintln!(
            "count={count} cold_wall_ms={cold_wall} cold_total_ms={} walk_ms={} blob_write_ms={} manifest_ms={} entry_count={} | warm_wall_ms={warm_wall} warm_total_ms={} no_change={} cache_hits={} hashed_files={}",
            cold.duration_ms,
            cold.walk_ms,
            cold.blob_write_ms,
            cold.manifest_ms,
            cold.entry_count,
            warm.duration_ms,
            warm.no_change,
            warm.cache_hits,
            warm.hashed_files
        );
        assert_eq!(cold.entry_count, count);
        assert!(warm.no_change);
        assert_eq!(warm.cache_hits, count);
        assert_eq!(warm.hashed_files, 0);
    }
}

#[test]
#[ignore = "manual 200x store capture phase breakdown; --ignored --nocapture"]
pub(crate) fn benchmark_store_capture_phase_breakdown_200x() {
    fn pct(values: &[u64], percent: usize) -> u64 {
        let mut sorted = values.to_vec();
        sorted.sort_unstable();
        sorted[(sorted.len() * percent / 100).min(sorted.len() - 1)]
    }
    fn dir_size(root: &Path) -> u64 {
        let mut total = 0u64;
        let mut stack = vec![root.to_path_buf()];
        while let Some(dir) = stack.pop() {
            let Ok(entries) = fs::read_dir(&dir) else {
                continue;
            };
            for entry in entries.flatten() {
                let path = entry.path();
                let Ok(metadata) = fs::symlink_metadata(&path) else {
                    continue;
                };
                if metadata.is_dir() {
                    stack.push(path);
                } else {
                    total = total.saturating_add(metadata.len());
                }
            }
        }
        total
    }

    let workspace = workspace();
    for index in 0..1_000usize {
        write_file(
            workspace.path(),
            &format!("dir/{:02}/file-{index:04}.txt", index / 50),
            format!("payload-{index}").as_bytes(),
        );
    }
    let (_store_dir, store) = store();
    let cold = capture_root(&store, workspace.path(), "ws-1", None, None).expect("cold");
    assert!(!cold.no_change);

    let mut walk = Vec::with_capacity(200);
    let mut blob = Vec::with_capacity(200);
    let mut manifest = Vec::with_capacity(200);
    let mut slice = Vec::with_capacity(200);
    let mut cache_read = Vec::with_capacity(200);
    let mut cache_write = Vec::with_capacity(200);
    let mut lock = Vec::with_capacity(200);
    let mut entries = Vec::with_capacity(200);
    let mut nested_scan = Vec::with_capacity(200);
    let mut tail_read = Vec::with_capacity(200);
    let mut total = Vec::with_capacity(200);
    for iteration in 0..200usize {
        write_file(
            workspace.path(),
            "changed.txt",
            format!("changed-{iteration}").as_bytes(),
        );
        let result =
            capture_root(&store, workspace.path(), "ws-1", None, None).expect("phase capture");
        assert!(!result.no_change);
        walk.push(result.walk_ms);
        blob.push(result.blob_write_ms);
        manifest.push(result.manifest_ms);
        slice.push(result.slice_write_ms);
        cache_read.push(result.cache_read_ms);
        cache_write.push(result.cache_write_ms);
        lock.push(result.lock_ms);
        entries.push(result.entries_ms);
        nested_scan.push(result.nested_scan_ms);
        tail_read.push(result.tail_read_ms);
        total.push(result.duration_ms);
    }
    eprintln!(
        "store_phase_200x entries=1001 lock_p50={} lock_p95={} walk_p50={} walk_p95={} blob_p50={} blob_p95={} manifest_p50={} manifest_p95={} slice_p50={} slice_p95={} cache_read_p50={} cache_read_p95={} cache_write_p50={} cache_write_p95={} entries_p50={} entries_p95={} nested_scan_p50={} nested_scan_p95={} tail_read_p50={} tail_read_p95={} total_p50={} total_p95={} store_bytes={}",
        pct(&lock, 50),
        pct(&lock, 95),
        pct(&walk, 50),
        pct(&walk, 95),
        pct(&blob, 50),
        pct(&blob, 95),
        pct(&manifest, 50),
        pct(&manifest, 95),
        pct(&slice, 50),
        pct(&slice, 95),
        pct(&cache_read, 50),
        pct(&cache_read, 95),
        pct(&cache_write, 50),
        pct(&cache_write, 95),
        pct(&entries, 50),
        pct(&entries, 95),
        pct(&nested_scan, 50),
        pct(&nested_scan, 95),
        pct(&tail_read, 50),
        pct(&tail_read, 95),
        pct(&total, 50),
        pct(&total, 95),
        dir_size(store.root())
    );
}
