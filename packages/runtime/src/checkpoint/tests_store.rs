// `include!`ed into `mod tests` in `checkpoint.rs`: inserting the file there keeps
// every test at `checkpoint::tests::<name>`, whereas `mod tests_store;` would nest
// it one level deeper and silently break a filter that names the flat path.
/// Migration gate: git-only history -> store sidecars, idempotent, then
/// byte-verify every migrated slice against the shadow object.
#[tokio::test]
#[ignore = "migration tool: git-only history backfill, idempotent"]
async fn p3_migration_tool_backfills_git_only_history() {
    use std::process::Command;

    let temp = TempDir::new().expect("tempdir");
    let workspace = temp.path().join("ws1");
    std::fs::create_dir_all(workspace.join("dir")).expect("dirs");
    std::fs::write(workspace.join("a.txt"), "alpha").expect("a");
    std::fs::write(workspace.join("dir/b.txt"), "beta").expect("b");
    std::fs::write(workspace.join("dir/c.txt"), "gamma").expect("c");
    let mut engine = ShadowGit::new(temp.path());
    declare_workspace_root(&engine, "ws1");
    if !require_git(&engine).await {
        return;
    }

    // Captures made with NO store configured (git only).
    let mut legacy_refs = Vec::new();
    for round in 0..3usize {
        match round {
            1 => {
                std::fs::write(workspace.join("a.txt"), "alpha-modified").expect("mutate");
                std::fs::remove_file(workspace.join("dir/c.txt")).expect("delete");
            }
            2 => std::fs::write(workspace.join("dir/d.txt"), "delta").expect("add"),
            _ => {}
        }
        let outcome = engine
            .capture(
                "ws1",
                "ws1",
                &format!("legacy-{round}"),
                "tester",
                &format!("call-{round}"),
                false,
            )
            .await
            .expect("legacy capture");
        legacy_refs.push(outcome.slice_ref.expect("slice ref"));
    }

    // Enable the store and migrate.
    let store_root = temp.path().join(".xihe-store");
    engine
        .configure_checkpoint_storage(CheckpointStorageMode::Self_, &store_root)
        .expect("self store");
    let first = engine
        .migrate_shadow_slices_to_store("ws1")
        .await
        .expect("migrate");
    assert_eq!(first.total_refs, 3, "{first:?}");
    assert_eq!(first.migrated, 3, "{first:?}");
    assert_eq!(first.failed, 0, "{first:?}");

    // Idempotent re-run.
    let second = engine
        .migrate_shadow_slices_to_store("ws1")
        .await
        .expect("migrate rerun");
    assert_eq!(second.migrated, 0, "{second:?}");
    assert_eq!(second.skipped_existing, 3, "{second:?}");
    assert_eq!(second.failed, 0, "{second:?}");

    // Sidecars + byte verification against `git show ref:path`.
    let store = Store::open(&store_root).expect("store");
    let shadow = engine.shadow_git_dir("ws1").expect("shadow path");
    let env = engine.isolated_env(&shadow, &workspace, None);
    let mut checked_entries = 0usize;
    for slice_ref in &legacy_refs {
        let record = crate::checkpoint_store::refs::read_ref(&store, "ws1", slice_ref)
            .expect("ref read")
            .expect("migrated sidecar");
        assert_eq!(record.source, "migrated", "{record:?}");
        assert!(!record.git_tree.is_empty());
        let manifest_path = store.manifest_path(&record.store_manifest_id);
        let bytes = std::fs::read(&manifest_path).expect("manifest bytes");
        let manifest =
            Manifest::parse_verified(&bytes, &record.store_manifest_id).expect("manifest parse");
        for entry in &manifest.entries {
            if entry.mode == FileMode::Symlink {
                continue;
            }
            let mut command = Command::new("git");
            command.arg("--git-dir").arg(&shadow);
            for (key, value) in &env {
                command.env(key, value);
            }
            command.args(["show", &format!("{slice_ref}:{}", entry.path)]);
            let output = command.output().expect("git show");
            assert!(
                output.status.success(),
                "{slice_ref} {} missing",
                entry.path
            );
            assert_eq!(
                crate::checkpoint_store::blob::blob_hash(&output.stdout),
                entry.blob_hash,
                "byte mismatch {slice_ref} {}",
                entry.path
            );
            checked_entries += 1;
        }
    }
    assert!(
        checked_entries >= 6,
        "three slices worth of entries, got {checked_entries}"
    );

    // Preflight cross-checks every migrated mapping against the shadow.
    let report = crate::checkpoint_store::preflight::run_preflight(
        &store,
        &crate::checkpoint_store::preflight::PreflightOptions {
            roots: vec!["ws1".into()],
            shadow_git_dirs: [("ws1".to_string(), shadow)].into_iter().collect(),
            enforce_read_paths: true,
            ..crate::checkpoint_store::preflight::PreflightOptions::default()
        },
    )
    .expect("preflight");
    assert!(report.ok && report.blockers.is_empty(), "{report:?}");

    let json = serde_json::json!({
        "suite": "store-migration-tool",
        "first_run": first,
        "rerun": second,
        "byte_checked_entries": checked_entries,
        "preflight_ok": true,
    });
    eprintln!(
        "MIGRATE_TOOL {}",
        serde_json::to_string_pretty(&json).expect("report")
    );
    if let Ok(path) = std::env::var("MIGRATE_TOOL_PATH") {
        let target = std::path::Path::new(&path);
        if let Some(parent) = target.parent() {
            std::fs::create_dir_all(parent).expect("report dir");
        }
        std::fs::write(target, serde_json::to_vec_pretty(&json).expect("bytes"))
            .expect("write report");
    }
}

/// Migration gate: every sidecar-mapped slice of a dual-mode workspace must
/// byte-match its shadow git object (`git show ref:path`). Read-only over both
/// stores; the report is the migration verifier.
#[tokio::test]
#[ignore = "migration verify: store vs shadow, byte-for-byte per slice"]
async fn p3_migration_verify_store_matches_shadow() {
    use std::process::Command;

    let temp = TempDir::new().expect("tempdir");
    let workspace = temp.path().join("ws1");
    std::fs::create_dir_all(workspace.join("dir/00")).expect("dirs");
    std::fs::write(workspace.join("a.txt"), "alpha").expect("a");
    std::fs::write(workspace.join("dir/00/b.txt"), "beta").expect("b");
    std::fs::write(workspace.join("dir/00/c.txt"), "gamma").expect("c");
    let store_root = temp.path().join(".xihe-store");
    let mut engine = ShadowGit::new(temp.path());
    declare_workspace_root(&engine, "ws1");
    if !require_git(&engine).await {
        return;
    }
    engine
        .configure_checkpoint_storage(CheckpointStorageMode::Dual, &store_root)
        .expect("configure dual");
    let shadow = engine.shadow_git_dir("ws1").expect("shadow path");

    let mut refs_collected = Vec::new();
    for round in 0..3usize {
        match round {
            1 => {
                std::fs::write(workspace.join("a.txt"), "alpha-modified").expect("mutate");
                std::fs::remove_file(workspace.join("dir/00/c.txt")).expect("delete");
            }
            2 => {
                std::fs::write(workspace.join("dir/00/d.txt"), "delta").expect("add");
            }
            _ => {}
        }
        let outcome = engine
            .capture(
                "ws1",
                "ws1",
                &format!("migrate-{round}"),
                "tester",
                &format!("call-{round}"),
                false,
            )
            .await
            .expect("capture");
        refs_collected.push(outcome.slice_ref.expect("slice ref"));
    }

    let store = Store::open(&store_root).expect("store");
    let env = engine.isolated_env(&shadow, &workspace, None);
    let mut slices_report = Vec::new();
    let mut total_entries = 0usize;
    let mut total_mismatch = 0usize;
    let mut total_missing = 0usize;
    for slice_ref in &refs_collected {
        let record = crate::checkpoint_store::refs::read_ref(&store, "ws1", slice_ref)
            .expect("ref read")
            .expect("sidecar mapping");
        let manifest_path = store.manifest_path(&record.store_manifest_id);
        let bytes = std::fs::read(&manifest_path).expect("manifest bytes");
        let manifest =
            Manifest::parse_verified(&bytes, &record.store_manifest_id).expect("manifest parse");
        let mut mismatch = 0usize;
        let mut missing = 0usize;
        let mut checked = 0usize;
        for entry in &manifest.entries {
            // Store slices keep nested `.git` and symlinks out under Flatten;
            // the verifier covers regular/executable file bytes.
            if entry.mode == FileMode::Symlink {
                continue;
            }
            let mut command = Command::new("git");
            command.arg("--git-dir").arg(&shadow);
            for (key, value) in &env {
                command.env(key, value);
            }
            command.args(["show", &format!("{slice_ref}:{}", entry.path)]);
            let output = command.output().expect("git show");
            if !output.status.success() {
                missing += 1;
                continue;
            }
            checked += 1;
            if crate::checkpoint_store::blob::blob_hash(&output.stdout) != entry.blob_hash {
                mismatch += 1;
            }
        }
        total_entries += manifest.entries.len();
        total_mismatch += mismatch;
        total_missing += missing;
        slices_report.push(serde_json::json!({
            "slice_ref": slice_ref,
            "entries": manifest.entries.len(),
            "checked": checked,
            "byte_mismatch": mismatch,
            "missing_in_shadow": missing,
            "sidecar_git_tree": record.git_tree,
        }));
    }

    let report = serde_json::json!({
        "suite": "store-migration-verify",
        "mode": "dual legacy workspace -> store vs shadow",
        "slices": refs_collected.len(),
        "entries": total_entries,
        "byte_mismatch": total_mismatch,
        "missing_in_shadow": total_missing,
        "slice_details": slices_report,
        "generated_at": chrono::Utc::now().to_rfc3339(),
    });
    eprintln!(
        "MIGRATE_VERIFY {}",
        serde_json::to_string_pretty(&report).expect("report")
    );
    if let Ok(path) = std::env::var("MIGRATE_VERIFY_PATH") {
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
    assert_eq!(refs_collected.len(), 3, "three legacy slices");
    assert_eq!(total_mismatch, 0, "byte mismatches: {report}");
    assert_eq!(total_missing, 0, "missing shadow objects: {report}");
}

#[tokio::test]
#[ignore = "real store backfill fixture; run with --ignored --nocapture"]
async fn p2_real_dual_backfill_fixture() {
    use crate::checkpoint_store::preflight::{PreflightOptions, run_preflight};

    let temp = TempDir::new().expect("tempdir");
    let workspace = temp.path().join("ws1");
    std::fs::create_dir_all(&workspace).expect("workspace");
    std::fs::write(workspace.join("a.txt"), "one").expect("a");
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
        .capture("ws1", "ws1", "real-1", "tester", "real-call-1", false)
        .await
        .expect("capture 1");
    std::fs::write(workspace.join("b.txt"), "two").expect("b");
    engine
        .capture("ws1", "ws1", "real-2", "tester", "real-call-2", false)
        .await
        .expect("capture 2");
    let audit = engine
        .audit_dual_pending(Some("ws1"), None)
        .await
        .expect("audit");
    assert_eq!(audit.failed, 0, "{audit:?}");
    assert!(audit.passed >= 2);
    let store = Store::open(&store_root).expect("store");
    // Simulate dual-mode slices with no refs sidecars.
    let refs_dir = store.root().join("index").join("refs");
    if refs_dir.exists() {
        std::fs::remove_dir_all(&refs_dir).expect("remove refs for backfill");
    }
    let shadow = engine.shadow_git_dir("ws1").expect("shadow");
    let mut shadows = HashMap::new();
    shadows.insert("ws1".to_string(), shadow.clone());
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
    assert_eq!(report.roots[0].backfilled_refs, audit.passed);
    assert!(report.roots[0].unmapped_slices.is_empty());
    assert_eq!(
        report.roots[0].mapped_refs,
        std::fs::read_dir(store.slice_dir("ws1"))
            .expect("slices")
            .flatten()
            .filter(|entry| entry.path().extension().is_some_and(|ext| ext == "json"))
            .count()
    );

    let manifest_dir = Path::new(env!("CARGO_MANIFEST_DIR"));
    let evidence = manifest_dir
        .join("..")
        .join("..")
        .join(".local")
        .join("evidence")
        .join("checkpoint-backfill")
        .join("real-backfill");
    if evidence.exists() {
        std::fs::remove_dir_all(&evidence).expect("clean fixture");
    }
    fn copy_dir(from: &Path, to: &Path) {
        std::fs::create_dir_all(to).expect("copy dir");
        for entry in std::fs::read_dir(from).expect("copy read") {
            let entry = entry.expect("copy entry");
            let source = entry.path();
            let target = to.join(entry.file_name());
            if entry.file_type().expect("copy type").is_dir() {
                copy_dir(&source, &target);
            } else {
                std::fs::copy(&source, &target).expect("copy file");
            }
        }
    }
    copy_dir(&store_root, &evidence.join("store"));
    copy_dir(&shadow, &evidence.join("shadow.git"));
    copy_dir(&workspace, &evidence.join("workspace"));
    std::fs::write(
        evidence.join("preflight.json"),
        serde_json::to_vec_pretty(&report).expect("report json"),
    )
    .expect("write report");
    eprintln!(
        "REAL_BACKFILL {}",
        serde_json::to_string(&report).expect("report")
    );
}

#[test]
#[ignore = "real dev-store preflight + GC dry run; env-driven"]
fn p24_real_store_checks() {
    use crate::checkpoint_store::gc::{GcOptions, gc};
    use crate::checkpoint_store::preflight::{PreflightOptions, run_preflight};

    let store_path = std::env::var("BACKFILL_STORE").expect("BACKFILL_STORE");
    let roots = std::env::var("BACKFILL_ROOTS")
        .expect("BACKFILL_ROOTS")
        .split(',')
        .map(str::to_owned)
        .collect::<Vec<_>>();
    let shadow_root = std::env::var("BACKFILL_SHADOW_ROOT").expect("BACKFILL_SHADOW_ROOT");
    let store = Store::open(&store_path).expect("open store");
    let mut shadows = HashMap::new();
    for root in &roots {
        let shadow = Path::new(&shadow_root).join(format!("{root}.git"));
        if shadow.is_dir() {
            shadows.insert(root.clone(), shadow);
        }
    }
    let preflight = run_preflight(
        &store,
        &PreflightOptions {
            roots: roots.clone(),
            shadow_git_dirs: shadows,
            enforce_read_paths: true,
            ..PreflightOptions::default()
        },
    )
    .expect("preflight");
    assert!(preflight.ok, "{preflight:?}");
    for root in &preflight.roots {
        assert_eq!(root.unmapped_slices.len(), 0, "{root:?}");
        assert_eq!(root.mapped_refs, root.store_slices, "{root:?}");
    }
    let gc = gc(
        &store,
        &GcOptions {
            repair: false,
            ..GcOptions::default()
        },
    )
    .expect("gc dry run");
    assert!(gc.dry_run);
    let payload = serde_json::json!({
        "preflight": preflight,
        "gc": gc,
        "storePath": store_path,
    });
    if let Ok(out) = std::env::var("BACKFILL_OUT") {
        std::fs::write(&out, serde_json::to_vec_pretty(&payload).expect("json"))
            .expect("write BACKFILL_OUT");
    }
    eprintln!(
        "BACKFILL_REAL {}",
        serde_json::to_string(&payload).expect("payload")
    );
}

#[test]
#[ignore = "real store orphan GC dry-run; env-driven"]
fn p24_real_gc_orphan_dry_run() {
    use crate::checkpoint_store::blob::{blob_path, write_blob};
    use crate::checkpoint_store::gc::{GcOptions, gc};

    let store_path = std::env::var("BACKFILL_STORE").expect("BACKFILL_STORE");
    let store = Store::open(&store_path).expect("open store");
    let content = format!(
        "unreferenced-orphan-{}",
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .expect("clock")
            .as_nanos()
    );
    let orphan = write_blob(store.root(), content.as_bytes()).expect("write orphan");
    let orphan_path = blob_path(store.root(), &orphan.hash);
    let report = gc(
        &store,
        &GcOptions {
            repair: false,
            grace_seconds: 0,
            ..GcOptions::default()
        },
    )
    .expect("gc dry run");
    assert!(report.dry_run);
    assert!(report.candidates >= 1, "{report:?}");
    assert!(report.candidate_bytes > 0, "{report:?}");
    assert!(orphan_path.exists(), "dry-run must not delete the orphan");
    // Remove only the orphan this test created; never run repair on the
    // real store from this harness.
    std::fs::remove_file(&orphan_path).expect("cleanup seeded orphan");
    let payload = serde_json::json!({
        "orphanHash": orphan.hash,
        "orphanBytes": content.len(),
        "orphanRemovedAfterEvidence": true,
        "gc": report,
        "atUtc": std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|duration| duration.as_millis())
            .unwrap_or(0),
    });
    if let Ok(out) = std::env::var("BACKFILL_OUT") {
        std::fs::write(&out, serde_json::to_vec_pretty(&payload).expect("json"))
            .expect("write BACKFILL_OUT");
    }
    eprintln!(
        "BACKFILL_ORPHAN {}",
        serde_json::to_string(&payload).expect("payload")
    );
}
