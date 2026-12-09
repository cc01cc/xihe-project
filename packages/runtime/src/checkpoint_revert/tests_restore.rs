    use super::*;
    use tempfile::TempDir;

    const WS: &str = "ws1";

    #[allow(async_fn_in_trait)]
    trait RestoreTestSupport {
        async fn restore_preview(
            &self,
            workspace_id: &str,
            slice_ref: &str,
        ) -> Result<RestorePreview>;

        async fn restore_execute(
            &self,
            workspace_id: &str,
            slice_ref: &str,
            acknowledge_type_changes: &[String],
        ) -> Result<RestoreResult>;

        async fn slice_blob(
            &self,
            workspace_id: &str,
            slice_ref: &str,
            path: &str,
            max_bytes: u64,
        ) -> Result<SliceBlob>;
    }

    impl RestoreTestSupport for ShadowGit {
        async fn restore_preview(
            &self,
            workspace_id: &str,
            slice_ref: &str,
        ) -> Result<RestorePreview> {
            self.restore_preview_for_root(workspace_id, workspace_id, slice_ref)
                .await
        }

        async fn restore_execute(
            &self,
            workspace_id: &str,
            slice_ref: &str,
            acknowledge_type_changes: &[String],
        ) -> Result<RestoreResult> {
            self.restore_execute_for_root(
                workspace_id,
                workspace_id,
                slice_ref,
                acknowledge_type_changes,
                false,
                &[],
            )
            .await
        }

        async fn slice_blob(
            &self,
            workspace_id: &str,
            slice_ref: &str,
            path: &str,
            max_bytes: u64,
        ) -> Result<SliceBlob> {
            self.slice_blob_for_root(workspace_id, workspace_id, slice_ref, path, max_bytes)
                .await
        }
    }

    struct Fixture {
        temp: TempDir,
        engine: ShadowGit,
    }

    impl Fixture {
        async fn new() -> Self {
            let temp = TempDir::new().expect("fixture tempdir");
            std::fs::create_dir_all(temp.path().join(WS)).expect("fixture workspace dir");
            let engine = ShadowGit::new(temp.path());
            engine.set_declared_roots(
                WS,
                vec![(WS.to_string(), temp.path().join(WS).to_string_lossy().into_owned())],
            );
            let capability = engine.probe().await;
            assert!(
                capability.available,
                "restore tests require a real host git >= 2.20: {capability:?}"
            );
            Self { temp, engine }
        }

        fn root(&self) -> &Path {
            self.temp.path()
        }

        fn ws(&self) -> PathBuf {
            self.root().join(WS)
        }

        fn write(&self, relative: &str, content: &str) {
            let absolute = self.ws().join(relative);
            if let Some(parent) = absolute.parent() {
                std::fs::create_dir_all(parent).expect("fixture dirs");
            }
            std::fs::write(&absolute, content).expect("fixture write");
        }

        fn read(&self, relative: &str) -> String {
            std::fs::read_to_string(self.ws().join(relative)).expect("fixture read")
        }

        fn exists(&self, relative: &str) -> bool {
            self.ws().join(relative).exists()
        }

        fn remove(&self, relative: &str) {
            std::fs::remove_file(self.ws().join(relative)).expect("fixture remove");
        }

        fn mtime_ms(&self, relative: &str) -> u64 {
            let metadata = std::fs::metadata(self.ws().join(relative)).expect("fixture metadata");
            metadata
                .modified()
                .expect("fixture mtime")
                .duration_since(std::time::UNIX_EPOCH)
                .expect("mtime after epoch")
                .as_millis() as u64
        }

        async fn capture(&self, run_id: &str) -> String {
            self.engine
                .capture(WS, WS, run_id, "fixture", "call-fixture", false)
                .await
                .expect("fixture capture")
                .slice_ref
                .expect("fixture capture always writes a slice")
        }

        async fn execute(&self, slice_ref: &str) -> RestoreResult {
            self.engine
                .restore_execute(WS, slice_ref, &[])
                .await
                .expect("fixture restore")
        }

        /// PLAN-0641 M3: the dirty-nested-repo gate refuses an undeclared dirty repo by
        /// default. The 0361 fixtures below create that exact state on purpose, so they take
        /// the same explicit override a user confirms (force=true).
        async fn execute_forced(&self, slice_ref: &str) -> RestoreResult {
            self.engine
                .restore_execute_for_root(WS, WS, slice_ref, &[], true, &[])
                .await
                .expect("fixture forced restore")
        }
    }

    #[test]
    fn checkpoint_restore_path_validation_and_literal_pathspec() {
        assert!(validate_relative_path("dir/file.txt").is_ok());
        assert!(validate_relative_path("we ird[1].txt").is_ok());
        assert_eq!(literal_pathspec("we ird[1].txt"), ":(literal)we ird[1].txt");
        for bad in [
            "",
            "../escape.txt",
            "dir/../../escape",
            "/abs.txt",
            "dir/./file",
            "dir/",
            "a//b",
            "dir\\file",
            "..",
        ] {
            assert!(
                validate_relative_path(bad).is_err(),
                "{bad:?} must be rejected"
            );
        }
        assert!(join_worktree_path(Path::new("/tmp/ws"), "../x").is_err());
        #[cfg(windows)]
        assert!(validate_relative_path("C:/abs.txt").is_err());
    }

    #[test]
    fn checkpoint_restore_type_change_ack_gate_requires_exact_paths() {
        let entry = |path: &str, state: RestoreEntryState| PlannedEntry {
            path: path.to_string(),
            action: RestoreAction::Restore,
            state,
            reason: (state == RestoreEntryState::TypeConflict)
                .then(|| TYPE_CHANGE_REASON.to_string()),
        };
        let planned = vec![
            entry("a/b.txt", RestoreEntryState::TypeConflict),
            entry("ok.txt", RestoreEntryState::Execute),
        ];
        match ensure_type_changes_acknowledged(&planned, &[]) {
            Err(RestoreError::TypeChangesUnacknowledged { paths }) => {
                assert_eq!(paths, vec!["a/b.txt".to_string()]);
            }
            other => panic!("expected TypeChangesUnacknowledged, got {other:?}"),
        }
        // Windows separators and `./` prefixes are normalized before matching.
        assert!(ensure_type_changes_acknowledged(&planned, &["./a\\b.txt".to_string()]).is_ok());
        // Acknowledging unrelated paths does not satisfy the gate.
        assert!(matches!(
            ensure_type_changes_acknowledged(&planned, &["other.txt".to_string()]),
            Err(RestoreError::TypeChangesUnacknowledged { .. })
        ));
        // Execute entries never need an acknowledgement.
        assert!(
            ensure_type_changes_acknowledged(&planned[1..], &[]).is_ok(),
            "only type conflicts are gated"
        );
    }

    #[test]
    fn checkpoint_restore_counts_keep_suspects_out_of_restored_and_deleted() {
        let results = vec![
            RestoreItemResult {
                path: "a.txt".to_string(),
                action: RestoreAction::Restore,
                outcome: RestoreItemOutcome::Restored,
                reason: None,
            },
            RestoreItemResult {
                path: "b.txt".to_string(),
                action: RestoreAction::Delete,
                outcome: RestoreItemOutcome::Suspect,
                reason: None,
            },
            RestoreItemResult {
                path: "c.txt".to_string(),
                action: RestoreAction::Delete,
                outcome: RestoreItemOutcome::Failed,
                reason: Some("io".to_string()),
            },
        ];
        let counts = result_counts(&results);
        assert_eq!(counts.restored, 1);
        assert_eq!(counts.deleted, 0);
        assert_eq!(counts.failed, 1);

        let entries = [
            RestorePreviewEntry {
                path: "a.txt".to_string(),
                action: RestoreAction::Restore,
                state: RestoreEntryState::Execute,
                reason: None,
            },
            RestorePreviewEntry {
                path: "b.txt".to_string(),
                action: RestoreAction::Delete,
                state: RestoreEntryState::Execute,
                reason: None,
            },
            RestorePreviewEntry {
                path: "p".to_string(),
                action: RestoreAction::Restore,
                state: RestoreEntryState::TypeConflict,
                reason: Some(TYPE_CHANGE_REASON.to_string()),
            },
        ];
        let preview = preview_counts(&entries);
        assert_eq!(preview.restore, 2, "action counts include type conflicts");
        assert_eq!(preview.delete, 1);
        assert_eq!(preview.type_conflict, 1);
    }

    #[tokio::test]
    async fn checkpoint_restore_preview_and_execute_are_git_native() {
        let fixture = Fixture::new().await;
        fixture.write("a.txt", "a-base");
        fixture.write("b.txt", "b-base");
        fixture.write("dir/c.txt", "c-base");
        let slice = fixture.capture("run-1").await;

        // The run (or later writes) changed M, D and A paths.
        fixture.write("a.txt", "a-changed");
        fixture.remove("b.txt");
        fixture.write("dir/c.txt", "c-changed");
        fixture.write("new/deep.txt", "new");

        let preview = fixture
            .engine
            .restore_preview(WS, &slice)
            .await
            .expect("preview");
        assert_eq!(preview.commit.len(), 40);
        assert_eq!(preview.counts.restore, 3, "M/M/D are restores");
        assert_eq!(preview.counts.delete, 1, "A is a delete");
        assert_eq!(preview.counts.type_conflict, 0);
        let mut entries: Vec<(String, String, String)> = preview
            .entries
            .iter()
            .map(|entry| {
                (
                    entry.path.clone(),
                    entry.action.as_str().to_string(),
                    entry.state.as_str().to_string(),
                )
            })
            .collect();
        entries.sort();
        assert_eq!(
            entries,
            vec![
                (
                    "a.txt".to_string(),
                    "restore".to_string(),
                    "execute".to_string()
                ),
                (
                    "b.txt".to_string(),
                    "restore".to_string(),
                    "execute".to_string()
                ),
                (
                    "dir/c.txt".to_string(),
                    "restore".to_string(),
                    "execute".to_string()
                ),
                (
                    "new/deep.txt".to_string(),
                    "delete".to_string(),
                    "execute".to_string()
                ),
            ]
        );

        let result = fixture.execute(&slice).await;
        assert_eq!(result.counts.restored, 3);
        assert_eq!(result.counts.deleted, 1);
        assert_eq!(result.counts.failed, 0);
        assert!(result.suspects.is_empty());
        assert_eq!(fixture.read("a.txt"), "a-base");
        assert_eq!(fixture.read("b.txt"), "b-base");
        assert_eq!(fixture.read("dir/c.txt"), "c-base");
        assert!(!fixture.exists("new/deep.txt"));
        assert!(
            !fixture.ws().join("new").exists(),
            "empty directories left by the restore are pruned"
        );

        // A replay finds an empty plan: the workspace already matches the slice.
        let replay_preview = fixture
            .engine
            .restore_preview(WS, &slice)
            .await
            .expect("replay preview");
        assert!(replay_preview.entries.is_empty());
        assert_eq!(replay_preview.counts.restore, 0);
        assert_eq!(replay_preview.counts.delete, 0);
        let replay = fixture.execute(&slice).await;
        assert!(replay.entries.is_empty());
        assert_eq!(replay.counts.restored, 0);
        assert_eq!(replay.counts.deleted, 0);
        assert_eq!(replay.counts.failed, 0);
    }

    fn nested_git(dir: &Path, args: &[&str]) {
        let status = std::process::Command::new("git")
            .current_dir(dir)
            .args(args)
            .status()
            .expect("nested git spawn");
        assert!(status.success(), "nested git {args:?} failed");
    }

    /// PLAN-0361 L1: a nested repository's files are ordinary blobs, so restore
    /// recovers them file-by-file while leaving the nested `.git` (never captured)
    /// untouched and the nested repository usable.
    #[tokio::test]
    async fn checkpoint_restore_recovers_flattened_nested_repository_content() {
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

        // M3: the post-capture drift inside the nested repo makes it dirty, so the restore
        // must be the explicit force path (the behavior under test is 0361 flatten recovery).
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

    /// PLAN-0361 V5: a per-path failure inside a nested repository is reported per
    /// path and never masked as overall success; the sibling nested path still
    /// restores (partial success stays attributable). Windows-only: it needs a
    /// no-share file handle (the platform these suites run on).
    #[cfg(windows)]
    #[tokio::test]
    async fn checkpoint_restore_reports_a_failed_nested_path_without_masking_partial_success() {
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
        // M3: the nested repo is dirty (rewritten directory shadow), so the restore has to
        // take the explicit force override; the behavior under test is the 0361 per-path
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
    async fn checkpoint_restore_never_touches_excluded_paths() {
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
    async fn checkpoint_restore_lock_rejects_a_second_restore_and_recovers() {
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
    async fn checkpoint_restore_flags_suspects_for_paths_written_after_the_operation() {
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
    async fn checkpoint_restore_type_conflict_requires_ack_and_executes_after_deletes() {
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
    async fn checkpoint_restore_slice_blob_reads_text_and_rejects_caps_and_non_files() {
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
    async fn checkpoint_restore_unknown_and_malformed_slice_refs_are_not_found() {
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
    async fn checkpoint_restore_probe_failure_maps_git_unavailable() {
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
