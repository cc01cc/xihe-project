use super::*;
use tempfile::TempDir;

pub(crate) const WS: &str = "ws1";

#[allow(async_fn_in_trait)]
trait RestoreTestSupport {
    async fn restore_preview(&self, workspace_id: &str, slice_ref: &str) -> Result<RestorePreview>;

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
    async fn restore_preview(&self, workspace_id: &str, slice_ref: &str) -> Result<RestorePreview> {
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

pub(crate) struct Fixture {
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
            vec![(
                WS.to_string(),
                temp.path().join(WS).to_string_lossy().into_owned(),
            )],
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

    /// The dirty-nested-repo gate refuses an undeclared dirty repo by default.
    /// The nested-repo fixtures below create that exact state on purpose, so
    /// they take the same explicit override a user confirms (force=true).
    async fn execute_forced(&self, slice_ref: &str) -> RestoreResult {
        self.engine
            .restore_execute_for_root(WS, WS, slice_ref, &[], true, &[])
            .await
            .expect("fixture forced restore")
    }
}

#[test]
pub(crate) fn checkpoint_restore_path_validation_and_literal_pathspec() {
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
pub(crate) fn checkpoint_restore_type_change_ack_gate_requires_exact_paths() {
    let entry = |path: &str, state: RestoreEntryState| PlannedEntry {
        path: path.to_string(),
        action: RestoreAction::Restore,
        state,
        reason: (state == RestoreEntryState::TypeConflict).then(|| TYPE_CHANGE_REASON.to_string()),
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
pub(crate) fn checkpoint_restore_counts_keep_suspects_out_of_restored_and_deleted() {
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
pub(crate) async fn checkpoint_restore_preview_and_execute_are_git_native() {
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
