#[tokio::test]
#[ignore = "three self->git->self rounds; every store slice restores"]
async fn v6_three_rounds_self_git_self_restore_history() {
    use crate::checkpoint_store::restore_full::{FullRestoreOptions, restore_full};

    let temp = TempDir::new().expect("tempdir");
    let host = temp.path().join("host");
    let store_root = temp.path().join("v6-store");
    std::fs::create_dir_all(host.join("ws-v6")).expect("worktree");
    let mut self_engine = ShadowGit::new(&host).with_nested_repo_policy(NestedRepoPolicy::Opaque);
    declare_workspace_root(&self_engine, "ws-v6");
    self_engine
        .configure_checkpoint_storage(CheckpointStorageMode::Self_, &store_root)
        .expect("self store");
    let git_engine = ShadowGit::new(&host).with_nested_repo_policy(NestedRepoPolicy::Opaque);
    declare_workspace_root(&git_engine, "ws-v6");
    if !require_git(&self_engine).await {
        return;
    }
    let work = host.join("ws-v6");
    let store = Store::open(&store_root).expect("store");
    let mut store_slices = Vec::new();
    let mut git_refs = Vec::new();
    for round in 0..3usize {
        let first = format!("round-{round}-self-a");
        std::fs::write(work.join("version.txt"), &first).expect("a");
        let first_capture = self_engine
            .capture(
                "ws-v6",
                "ws-v6",
                &format!("v6-{round}-a"),
                "v6",
                &format!("v6-call-{round}-a"),
                false,
            )
            .await
            .expect("self capture a");
        let first_ref = first_capture.slice_ref.expect("slice ref");
        let first_record = refs::read_ref(&store, "ws-v6", &first_ref)
            .expect("first ref read")
            .expect("first ref exists");
        store_slices.push((first_record.store_slice_id, first.clone()));

        let git_version = format!("round-{round}-git");
        std::fs::write(work.join("version.txt"), &git_version).expect("git");
        let git_capture = git_engine
            .capture(
                "ws-v6",
                "ws-v6",
                &format!("v6-{round}-git"),
                "v6",
                &format!("v6-call-{round}-git"),
                false,
            )
            .await
            .expect("git capture");
        git_refs.push(git_capture.slice_ref.expect("git ref"));

        let second = format!("round-{round}-self-b");
        std::fs::write(work.join("version.txt"), &second).expect("b");
        let second_capture = self_engine
            .capture(
                "ws-v6",
                "ws-v6",
                &format!("v6-{round}-b"),
                "v6",
                &format!("v6-call-{round}-b"),
                false,
            )
            .await
            .expect("self capture b");
        let second_ref = second_capture.slice_ref.expect("slice ref");
        let second_record = refs::read_ref(&store, "ws-v6", &second_ref)
            .expect("second ref read")
            .expect("second ref exists");
        store_slices.push((second_record.store_slice_id, second));
    }
    assert_eq!(store_slices.len(), 6);
    assert_eq!(git_refs.len(), 3);
    for (index, (slice_id, expected)) in store_slices.iter().enumerate() {
        let target = temp.path().join(format!("restore-{index}"));
        std::fs::create_dir_all(&target).expect("target");
        restore_full(
            &store,
            "ws-v6",
            slice_id,
            &target,
            &FullRestoreOptions::default(),
        )
        .unwrap_or_else(|error| panic!("restore {slice_id}: {error}"));
        let actual = std::fs::read_to_string(target.join("version.txt")).expect("version");
        assert_eq!(&actual, expected, "slice {slice_id}");
    }
    eprintln!(
        "ROUNDS_REPORT store_slices={} git_refs={}",
        store_slices.len(),
        git_refs.len()
    );
}

#[tokio::test]
async fn checkpoint_dual_source_manifest_matches_for_opaque() {
    let temp = TempDir::new().expect("tempdir");
    let workspace = temp.path().join("ws1");
    std::fs::create_dir_all(workspace.join("nested")).expect("nested dir");
    let nested_init = std::process::Command::new("git")
        .args(["init", "-q"])
        .arg(workspace.join("nested"))
        .status()
        .expect("git init nested");
    assert!(nested_init.success(), "nested git init failed");
    std::fs::write(workspace.join("root.txt"), "root\n").expect("root file");
    std::fs::write(workspace.join("nested/nested.txt"), "nested\n").expect("nested file");
    for args in [
        vec!["config", "user.email", "test@example.invalid"],
        vec!["config", "user.name", "test"],
        vec!["add", "-A"],
        vec!["commit", "-qm", "nested base"],
    ] {
        let status = std::process::Command::new("git")
            .arg("-C")
            .arg(workspace.join("nested"))
            .args(&args)
            .status()
            .expect("nested git command");
        assert!(status.success(), "nested git {args:?} failed");
    }
    let store_root = temp.path().join(".xihe-store");
    let walker_store_dir = temp.path().join("walker-store");
    let mut engine = ShadowGit::new(temp.path()).with_nested_repo_policy(NestedRepoPolicy::Opaque);
    declare_workspace_root(&engine, "ws1");
    if !require_git(&engine).await {
        return;
    }
    engine
        .configure_checkpoint_storage(CheckpointStorageMode::Dual, &store_root)
        .expect("configure dual");
    engine
        .capture("ws1", "ws1", "run-gitfed", "tester", "call-gitfed", false)
        .await
        .expect("git-fed capture");

    let store = Store::open(&store_root).expect("open store");
    let mut slices: Vec<_> = std::fs::read_dir(store.slice_dir("ws1"))
        .expect("slice dir")
        .flatten()
        .map(|entry| entry.path())
        .filter(|path| path.extension().is_some_and(|ext| ext == "json"))
        .collect();
    slices.sort();
    let slice: serde_json::Value = serde_json::from_slice(
        &std::fs::read(slices.last().expect("store slice")).expect("slice bytes"),
    )
    .expect("slice json");
    let gitfed_manifest = slice["manifest"].as_str().expect("manifest id").to_owned();
    let gitfed_bytes = std::fs::read(store.manifest_path(&gitfed_manifest)).expect("manifest");

    let walker_store = Store::init(&walker_store_dir).expect("walker store");
    let walker = capture_root_with_options(
        &walker_store,
        &workspace,
        "ws1",
        None,
        None,
        &CaptureOptions {
            declared_roots: Vec::new(),
            exclude_opaque_nested: true,
            ..CaptureOptions::default()
        },
    )
    .expect("walker capture");
    let walker_bytes =
        std::fs::read(walker_store.manifest_path(&walker.manifest_id)).expect("walker manifest");
    assert_eq!(
        gitfed_bytes, walker_bytes,
        "git-fed and walker manifests must be byte-identical for Opaque"
    );
    assert_eq!(walker.nested_roots, vec!["nested".to_string()]);
    assert_eq!(slice["nested_roots"], serde_json::json!(["nested"]));

    // Second capture exercises the incremental git-tree cache.
    std::fs::write(workspace.join("root.txt"), "root-2\n").expect("root change");
    engine
        .capture(
            "ws1",
            "ws1",
            "run-gitfed-2",
            "tester",
            "call-gitfed-2",
            false,
        )
        .await
        .expect("incremental git-fed capture");
    let mut slices: Vec<_> = std::fs::read_dir(store.slice_dir("ws1"))
        .expect("slice dir")
        .flatten()
        .map(|entry| entry.path())
        .filter(|path| path.extension().is_some_and(|ext| ext == "json"))
        .collect();
    slices.sort();
    let slice: serde_json::Value = serde_json::from_slice(
        &std::fs::read(slices.last().expect("second store slice")).expect("slice bytes"),
    )
    .expect("slice json");
    let gitfed_manifest = slice["manifest"].as_str().expect("manifest id").to_owned();
    let gitfed_bytes = std::fs::read(store.manifest_path(&gitfed_manifest)).expect("manifest");
    let walker = capture_root_with_options(
        &walker_store,
        &workspace,
        "ws1",
        None,
        None,
        &CaptureOptions {
            declared_roots: Vec::new(),
            exclude_opaque_nested: true,
            ..CaptureOptions::default()
        },
    )
    .expect("second walker capture");
    let walker_bytes = std::fs::read(walker_store.manifest_path(&walker.manifest_id))
        .expect("second walker manifest");
    assert_eq!(
        gitfed_bytes, walker_bytes,
        "incremental git-fed and walker manifests must be byte-identical"
    );
    let report = engine
        .audit_dual_pending(Some("ws1"), None)
        .await
        .expect("audit pending");
    assert_eq!(report.failed, 0, "audit findings: {:?}", report.findings);
    assert!(report.passed >= 2, "expected both pending records to audit");
}

#[tokio::test]
#[ignore = "manual 200x dual-write audit gate; --ignored --nocapture"]
async fn audit_dual_pending_200x() {
    let temp = TempDir::new().expect("tempdir");
    let workspace = temp.path().join("ws1");
    for index in 0..1_000usize {
        let path = workspace.join(format!("dir/{:02}/file-{index:04}.txt", index / 50));
        std::fs::create_dir_all(path.parent().expect("parent")).expect("dir");
        std::fs::write(path, format!("payload-{index}")).expect("seed");
    }
    let store_root = temp.path().join(".xihe-store");
    let mut engine = ShadowGit::new(temp.path()).with_nested_repo_policy(NestedRepoPolicy::Opaque);
    declare_workspace_root(&engine, "ws1");
    if !require_git(&engine).await {
        return;
    }
    engine
        .configure_checkpoint_storage(CheckpointStorageMode::Dual, &store_root)
        .expect("configure dual");
    engine
        .capture(
            "ws1",
            "ws1",
            "audit-warm",
            "tester",
            "audit-warm-call",
            false,
        )
        .await
        .expect("warm capture");
    for iteration in 0..200usize {
        std::fs::write(
            workspace.join("changed.txt"),
            format!("changed-{iteration}"),
        )
        .expect("change");
        engine
            .capture(
                "ws1",
                "ws1",
                &format!("audit-{iteration}"),
                "tester",
                &format!("audit-call-{iteration}"),
                false,
            )
            .await
            .expect("audit capture");
    }
    let report = engine
        .audit_dual_pending(Some("ws1"), None)
        .await
        .expect("audit pending");
    eprintln!(
        "audit_200x audited={} passed={} failed={} findings={}",
        report.audited,
        report.passed,
        report.failed,
        report.findings.len()
    );
    assert_eq!(report.failed, 0, "audit findings: {:?}", report.findings);
    assert!(report.audited >= 200, "expected >=200 pending records");
    assert_eq!(report.passed, report.audited);
}

#[tokio::test]
#[ignore = "manual 200x dual-write overhead benchmark; --ignored --nocapture"]
async fn benchmark_dual_write_overhead_200x() {
    use std::time::Instant;

    fn dir_size(root: &Path) -> u64 {
        let mut total = 0u64;
        let mut stack = vec![root.to_path_buf()];
        while let Some(dir) = stack.pop() {
            let Ok(entries) = std::fs::read_dir(&dir) else {
                continue;
            };
            for entry in entries.flatten() {
                let path = entry.path();
                let Ok(metadata) = std::fs::symlink_metadata(&path) else {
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

    fn seed_workspace(root: &Path) {
        let workspace = root.join("ws1");
        for index in 0..1_000usize {
            let relative = format!("dir/{:02}/file-{index:04}.txt", index / 50);
            let path = workspace.join(relative.replace('/', std::path::MAIN_SEPARATOR_STR));
            std::fs::create_dir_all(path.parent().expect("parent")).expect("mkdir");
            std::fs::write(path, format!("payload-{index}")).expect("seed file");
        }
        std::fs::create_dir_all(&workspace).expect("workspace");
        std::fs::write(workspace.join("changed.txt"), "initial\n").expect("changed");
    }

    let git_root = TempDir::new().expect("git root");
    let dual_root = TempDir::new().expect("dual root");
    seed_workspace(git_root.path());
    seed_workspace(dual_root.path());
    let store_root = dual_root.path().join(".xihe-store");
    let git_engine = ShadowGit::new(git_root.path());
    let mut dual_engine =
        ShadowGit::new(dual_root.path()).with_nested_repo_policy(NestedRepoPolicy::Opaque);
    declare_workspace_root(&git_engine, "ws1");
    declare_workspace_root(&dual_engine, "ws1");
    if !require_git(&git_engine).await {
        return;
    }
    require_git(&dual_engine).await;
    dual_engine
        .configure_checkpoint_storage(CheckpointStorageMode::Dual, &store_root)
        .expect("configure dual");

    let _ = git_engine
        .capture("ws1", "ws1", "run-warm", "tester", "call-warm", false)
        .await
        .expect("git warm capture");
    let _ = dual_engine
        .capture("ws1", "ws1", "run-warm", "tester", "call-warm", false)
        .await
        .expect("dual warm capture");

    let iterations = 200usize;
    let mut git_total = 0u128;
    let mut dual_total = 0u128;
    let mut extras_ms = Vec::with_capacity(iterations);
    for iteration in 0..iterations {
        let value = format!("changed-{iteration}\n");
        std::fs::write(git_root.path().join("ws1/changed.txt"), &value).expect("git change");
        std::fs::write(dual_root.path().join("ws1/changed.txt"), &value).expect("dual change");
        let run_id = format!("run-{iteration:04}");

        let started = Instant::now();
        let git_capture = git_engine
            .capture("ws1", "ws1", &run_id, "tester", "call-git", false)
            .await
            .expect("git capture");
        let git_ms = started.elapsed().as_millis();
        let started = Instant::now();
        let dual_capture = dual_engine
            .capture("ws1", "ws1", &run_id, "tester", "call-dual", false)
            .await
            .expect("dual capture");
        let dual_ms = started.elapsed().as_millis();
        assert!(!git_capture.no_change);
        assert!(!dual_capture.no_change);
        git_total += git_ms;
        dual_total += dual_ms;
        extras_ms.push(dual_ms as i64 - git_ms as i64);
    }
    extras_ms.sort_unstable();
    let p50 = extras_ms[extras_ms.len() / 2];
    let p95 = extras_ms[(extras_ms.len() * 95 / 100).min(extras_ms.len() - 1)];
    let store_bytes = dir_size(&store_root);
    eprintln!(
        "dual_overhead iterations={iterations} files=1000 git_total_ms={git_total} dual_total_ms={dual_total} extra_p50_ms={p50} extra_p95_ms={p95} extra_total_ms={} store_bytes={store_bytes} store_failures={}",
        dual_total as i64 - git_total as i64,
        dual_engine.store_failures()
    );
    assert_eq!(
        dual_engine.store_failures(),
        0,
        "backfill gate requires zero store failures"
    );
}
