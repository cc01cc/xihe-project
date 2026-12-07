// task-1263: `include!`ed into `mod tests` below so the test paths stay
// `checkpoint::tests::*`. mise.toml pins six of them with `--exact`, and a wrong path
// runs 0 tests with exit 0 instead of failing, so the module path must not change.
// Same手法 as `container_runtime_parity_tests.rs` (task-1136).
    /// T3.1 migration tool gate: git-only history -> store sidecars, idempotent,
    /// then byte-verify every migrated slice against the shadow object.
    #[tokio::test]
    #[ignore = "T3.1 migration tool: git-only history backfill, idempotent"]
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

        // Legacy history: captures made with NO store configured (git only).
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
            let manifest = Manifest::parse_verified(&bytes, &record.store_manifest_id)
                .expect("manifest parse");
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
            "suite": "p3-migration-tool",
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

    /// T3.2 migration gate: every sidecar-mapped slice of a legacy dual-mode
    /// workspace must byte-match its shadow git object (`git show ref:path`).
    /// Read-only over both stores; the report is the migration verifier.
    #[tokio::test]
    #[ignore = "T3.2 migration verify: store vs shadow, byte-for-byte per slice"]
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
            let manifest = Manifest::parse_verified(&bytes, &record.store_manifest_id)
                .expect("manifest parse");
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
            "suite": "p3-migration-verify",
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
    #[ignore = "P2.0 real dual-backfill fixture; run with --ignored --nocapture"]
    async fn p2_real_dual_backfill_fixture() {
        use crate::checkpoint_store::preflight::{PreflightOptions, run_preflight};

        let temp = TempDir::new().expect("tempdir");
        let workspace = temp.path().join("ws1");
        std::fs::create_dir_all(&workspace).expect("workspace");
        std::fs::write(workspace.join("a.txt"), "one").expect("a");
        let store_root = temp.path().join(".xihe-store");
        let mut engine =
            ShadowGit::new(temp.path()).with_nested_repo_policy(NestedRepoPolicy::Opaque);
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
        // Simulate historical dual slices from before P2.1: no refs sidecars.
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
            .join("plan-0653")
            .join("p2.0-real-backfill");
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
            "P2_REAL_BACKFILL {}",
            serde_json::to_string(&report).expect("report")
        );
    }

    #[test]
    #[ignore = "P2.4 real dev-store preflight + GC dry run; env-driven"]
    fn p24_real_store_checks() {
        use crate::checkpoint_store::gc::{GcOptions, gc};
        use crate::checkpoint_store::preflight::{PreflightOptions, run_preflight};

        let store_path = std::env::var("P24_STORE").expect("P24_STORE");
        let roots = std::env::var("P24_ROOTS")
            .expect("P24_ROOTS")
            .split(',')
            .map(str::to_owned)
            .collect::<Vec<_>>();
        let shadow_root = std::env::var("P24_SHADOW_ROOT").expect("P24_SHADOW_ROOT");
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
        if let Ok(out) = std::env::var("P24_OUT") {
            std::fs::write(&out, serde_json::to_vec_pretty(&payload).expect("json"))
                .expect("write P24_OUT");
        }
        eprintln!(
            "P24_REAL {}",
            serde_json::to_string(&payload).expect("payload")
        );
    }

    #[test]
    #[ignore = "P2.4 real store orphan GC dry-run; env-driven"]
    fn p24_real_gc_orphan_dry_run() {
        use crate::checkpoint_store::blob::{blob_path, write_blob};
        use crate::checkpoint_store::gc::{GcOptions, gc};

        let store_path = std::env::var("P24_STORE").expect("P24_STORE");
        let store = Store::open(&store_path).expect("open store");
        let content = format!(
            "p24-unreferenced-orphan-{}",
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
        if let Ok(out) = std::env::var("P24_OUT") {
            std::fs::write(&out, serde_json::to_vec_pretty(&payload).expect("json"))
                .expect("write P24_OUT");
        }
        eprintln!(
            "P24_ORPHAN {}",
            serde_json::to_string(&payload).expect("payload")
        );
    }

    #[tokio::test]
    #[ignore = "V6: three self->git->self rounds; every store slice restores"]
    async fn v6_three_rounds_self_git_self_restore_history() {
        use crate::checkpoint_store::restore_full::{FullRestoreOptions, restore_full};

        let temp = TempDir::new().expect("tempdir");
        let host = temp.path().join("host");
        let store_root = temp.path().join("v6-store");
        std::fs::create_dir_all(host.join("ws-v6")).expect("worktree");
        let mut self_engine =
            ShadowGit::new(&host).with_nested_repo_policy(NestedRepoPolicy::Opaque);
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
            "V6_ROUNDS store_slices={} git_refs={}",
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
        let mut engine =
            ShadowGit::new(temp.path()).with_nested_repo_policy(NestedRepoPolicy::Opaque);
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
        let walker_bytes = std::fs::read(walker_store.manifest_path(&walker.manifest_id))
            .expect("walker manifest");
        assert_eq!(
            gitfed_bytes, walker_bytes,
            "git-fed and walker manifests must be byte-identical for Opaque"
        );
        assert_eq!(walker.nested_roots, vec!["nested".to_string()]);
        assert_eq!(slice["nested_roots"], serde_json::json!(["nested"]));

        // Second capture exercises the incremental git-tree cache.
        std::fs::write(workspace.join("root.txt"), "root-2\n").expect("root change");
        engine
            .capture("ws1", "ws1", "run-gitfed-2", "tester", "call-gitfed-2", false)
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
        let mut engine =
            ShadowGit::new(temp.path()).with_nested_repo_policy(NestedRepoPolicy::Opaque);
        declare_workspace_root(&engine, "ws1");
        if !require_git(&engine).await {
            return;
        }
        engine
            .configure_checkpoint_storage(CheckpointStorageMode::Dual, &store_root)
            .expect("configure dual");
        engine
            .capture("ws1", "ws1", "audit-warm", "tester", "audit-warm-call", false)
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
            "P2 gate requires zero store failures"
        );
    }
