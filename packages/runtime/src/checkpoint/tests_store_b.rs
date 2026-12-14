#[tokio::test]
async fn checkpoint_git_fed_manifest_matches_walker_for_opaque() {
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
        .configure_checkpoint_storage(CheckpointStorageMode::Self_, &store_root)
        .expect("configure self");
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
}
