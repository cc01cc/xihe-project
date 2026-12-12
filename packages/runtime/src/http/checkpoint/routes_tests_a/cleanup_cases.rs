use super::super::support::*;
use axum::http::{Method, StatusCode};

use xihe_runtime::checkpoint::{CheckpointStorageMode, NestedRepoPolicy};
use xihe_runtime::checkpoint_api::CheckpointService;

#[tokio::test]
pub(crate) async fn checkpoint_cleanup_busy_root_does_not_partially_delete() {
    let temp = workspace_root();
    let store_root = temp.path().join("store");
    let service = CheckpointService::new(temp.path())
        .with_auto_gc(false)
        .with_checkpoint_storage(CheckpointStorageMode::Self_, &store_root)
        .expect("store");
    let store = service
        .engine()
        .store_root()
        .expect("configured store")
        .to_path_buf();
    let state = state_with(service).await;
    let roots = [WS.to_string(), "root-b".to_string()];
    for root in &roots {
        let shadow = state
            .checkpoints
            .engine()
            .shadow_git_dir(root)
            .expect("shadow path");
        std::fs::create_dir_all(&shadow).expect("shadow dir");
        std::fs::create_dir_all(store.join("slices").join(root)).expect("slice dir");
        std::fs::write(
            store
                .join("index")
                .join("stat")
                .join(format!("{root}.json")),
            "{}",
        )
        .expect("stat file");
    }

    let guard = state.checkpoints.engine().lock_capture("root-b").await;
    let uri = format!("/internal/v1/runtime/workspaces/{WS}/checkpoints/cleanup");
    let (busy_status, busy_body) = send(
        &state,
        Method::POST,
        &uri,
        Some(serde_json::json!({ "rootIds": roots })),
    )
    .await;
    assert_eq!(busy_status, StatusCode::CONFLICT, "{busy_body}");
    assert_eq!(busy_body["code"], "CHECKPOINT_BUSY");
    for root in &roots {
        assert!(
            state
                .checkpoints
                .engine()
                .shadow_git_dir(root)
                .expect("shadow path")
                .exists(),
            "busy cleanup must not delete {root}"
        );
        assert!(store.join("slices").join(root).exists());
    }
    drop(guard);

    let (released_status, released_body) = send(
        &state,
        Method::POST,
        &uri,
        Some(serde_json::json!({ "rootIds": roots })),
    )
    .await;
    assert_eq!(released_status, StatusCode::OK, "{released_body}");
    assert_eq!(released_body["removed"], true);
}

#[tokio::test]
pub(crate) async fn checkpoint_cleanup_busy_restore_does_not_partially_delete() {
    let temp = workspace_root();
    let service = CheckpointService::new(temp.path()).with_auto_gc(false);
    let shadow = service.engine().shadow_git_dir(WS).expect("shadow path");
    std::fs::create_dir_all(&shadow).expect("shadow dir");
    let state = state_with(service).await;
    let guard = state
        .checkpoints
        .engine()
        .try_lock_restore(WS)
        .expect("restore lock");

    let uri = format!("/internal/v1/runtime/workspaces/{WS}/checkpoints/cleanup");
    let (status, body) = send(
        &state,
        Method::POST,
        &uri,
        Some(serde_json::json!({ "rootIds": [WS] })),
    )
    .await;
    assert_eq!(status, StatusCode::CONFLICT, "{body}");
    assert_eq!(body["code"], "CHECKPOINT_BUSY");
    assert!(shadow.exists(), "busy restore must not delete the shadow");
    drop(guard);
}

#[tokio::test]
pub(crate) async fn checkpoint_capture_nested_repo_policy_is_explicit() {
    let temp = workspace_root();
    let ws_root = temp.path().join(WS);
    let nested = ws_root.join("sub-repo");
    std::fs::create_dir_all(&nested).expect("nested dir");
    let initialized = std::process::Command::new("git")
        .args([
            "-c",
            "user.email=fixture@xihe.local",
            "-c",
            "user.name=fixture",
            "init",
            "-q",
        ])
        .current_dir(&nested)
        .status()
        .map(|status| status.success())
        .unwrap_or(false);
    if !initialized {
        return;
    }
    // A real nested repository has a commit; without one `git add -A` refuses
    // the gitlink with exit 128 (documented edge, explicit GIT_FAILED).
    let committed = std::process::Command::new("git")
        .args([
            "-c",
            "user.email=fixture@xihe.local",
            "-c",
            "user.name=fixture",
            "commit",
            "-q",
            "--allow-empty",
            "-m",
            "nested baseline",
        ])
        .current_dir(&nested)
        .status()
        .map(|status| status.success())
        .unwrap_or(false);
    if !committed {
        return;
    }
    std::fs::write(nested.join("inner.txt"), "inner").expect("nested file");

    let rejecting = CheckpointService::new(temp.path())
        .with_nested_repo_policy(NestedRepoPolicy::Reject)
        .with_auto_gc(false);
    if !require_git(&rejecting).await {
        return;
    }
    let reject_state = state_with(rejecting).await;
    declare_primary_root(&reject_state, WS, &ws_root);
    let (status, body) = capture_checkpoint(&reject_state, WS, "run-1", false).await;
    assert_eq!(status, StatusCode::SERVICE_UNAVAILABLE, "{body}");
    assert_eq!(body["code"], "CHECKPOINT_UNAVAILABLE");
    assert_eq!(body["reason"], "NESTED_REPO_LIMIT", "{body}");
    assert!(
        body["detail"].as_str().unwrap_or("").contains("sub-repo"),
        "{body}"
    );

    let opaque_state = state_with(
        CheckpointService::new(temp.path())
            .with_nested_repo_policy(NestedRepoPolicy::Opaque)
            .with_auto_gc(false),
    )
    .await;
    declare_primary_root(&opaque_state, WS, &ws_root);
    let (ok_status, ok_body) = capture_checkpoint(&opaque_state, WS, "run-1", false).await;
    assert_eq!(ok_status, StatusCode::OK, "{ok_body}");
    assert_eq!(
        ok_body["opaqueNestedRepos"],
        serde_json::json!(["sub-repo"])
    );

    let (diag_status, diagnostics) = send(&opaque_state, Method::GET, DIAGNOSTICS_URI, None).await;
    assert_eq!(diag_status, StatusCode::OK);
    assert_eq!(diagnostics["checkpoint"]["nestedRepoPolicy"], "opaque");
}

#[tokio::test]
pub(crate) async fn checkpoint_gc_counts_slices_and_keeps_the_newest() {
    let temp = workspace_root();
    let ws_root = temp.path().join(WS);
    let service = CheckpointService::new(temp.path())
        .with_retention(1, 30)
        .with_auto_gc(false);
    if !require_git(&service).await {
        return;
    }
    let state = state_with(service).await;
    declare_primary_root(&state, WS, &ws_root);
    for index in 1..=3 {
        std::fs::write(ws_root.join("file.txt"), format!("version {index}\n"))
            .expect("fixture write");
        let (status, body) =
            capture_checkpoint(&state, WS, &format!("run-{index:02}"), false).await;
        assert_eq!(status, StatusCode::OK, "{body}");
    }

    let (status, body) = send(
        &state,
        Method::POST,
        &format!("/internal/v1/runtime/workspaces/{WS}/checkpoints/gc"),
        None,
    )
    .await;
    assert_eq!(status, StatusCode::OK, "gc must return 200: {body}");
    assert_eq!(body["counts"]["deleted"], 2, "{body}");
    assert_eq!(body["counts"]["kept"], 1, "{body}");
    assert_eq!(body.as_object().expect("object").len(), 1, "counts only");
}

#[tokio::test]
pub(crate) async fn checkpoint_diagnostics_reports_locks_and_shadow_root() {
    let temp = workspace_root();
    let service = CheckpointService::new(temp.path());
    if !require_git(&service).await {
        return;
    }
    let state = state_with(service).await;

    let (status, body) = send(&state, Method::GET, DIAGNOSTICS_URI, None).await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(body["status"], "ok");
    let checkpoint = &body["checkpoint"];
    assert_eq!(checkpoint["capable"], true);
    assert!(
        checkpoint["gitVersion"]
            .as_str()
            .is_some_and(|value| value.starts_with("git version")),
        "gitVersion must be the probed version string: {checkpoint}"
    );
    assert!(
        checkpoint["shadowRoot"]
            .as_str()
            .is_some_and(|value| value.ends_with("/.xihe-shadow")),
        "shadowRoot must point at the shadow directory: {checkpoint}"
    );
    assert_eq!(checkpoint["activeCaptureLocks"], 0);
    assert_eq!(checkpoint["activeRestoreLocks"], 0);
    assert!(checkpoint.get("activeLeaseWorkspaces").is_none());

    // A held capture lock shows up and is released with its guard.
    let capture = state.checkpoints.engine().lock_capture(WS).await;
    let (_, held) = send(&state, Method::GET, DIAGNOSTICS_URI, None).await;
    assert_eq!(held["checkpoint"]["activeCaptureLocks"], 1);
    drop(capture);
    let (_, released) = send(&state, Method::GET, DIAGNOSTICS_URI, None).await;
    assert_eq!(released["checkpoint"]["activeCaptureLocks"], 0);
}

#[tokio::test]
pub(crate) async fn restore_preview_and_execute_round_trip() {
    let temp = workspace_root();
    let ws_root = temp.path().join(WS);
    std::fs::write(ws_root.join("notes.md"), "before\n").expect("fixture notes");
    let service = CheckpointService::new(temp.path());
    if !require_git(&service).await {
        return;
    }
    let state = state_with(service).await;
    declare_primary_root(&state, WS, &ws_root);

    let (_, first) = capture_checkpoint(&state, WS, "run-1", false).await;
    let slice = first["sliceRef"].as_str().expect("slice ref").to_string();
    std::fs::create_dir_all(ws_root.join("src")).expect("fixture dirs");
    std::fs::write(ws_root.join("src/new.txt"), "created during the run\n").expect("fixture write");
    std::fs::write(ws_root.join("notes.md"), "after\n").expect("fixture modify");
    let (_, second) = capture_checkpoint(&state, WS, "run-2", false).await;
    assert_eq!(second["noChange"], false);

    let (status, preview) = restore_preview(&state, WS, &slice).await;
    assert_eq!(status, StatusCode::OK, "preview must return 200: {preview}");
    assert_eq!(preview["sliceRef"], slice);
    assert_eq!(
        preview["counts"],
        serde_json::json!({"restore": 1, "delete": 1, "typeConflict": 0}),
        "preview counts must match the target slice diff: {preview}"
    );
    assert_eq!(preview["truncated"], false);
    let entries = preview["entries"].as_array().expect("entries array");
    assert_eq!(entries.len(), 2, "{preview}");
    let restore_entry = entries
        .iter()
        .find(|entry| entry["action"] == "restore")
        .expect("restore entry");
    assert_eq!(restore_entry["path"], "notes.md");
    assert_eq!(restore_entry["state"], "execute");
    assert!(restore_entry["reason"].is_null());
    let delete_entry = entries
        .iter()
        .find(|entry| entry["action"] == "delete")
        .expect("delete entry");
    assert_eq!(delete_entry["path"], "src/new.txt");

    let (status, executed) = restore_execute(&state, WS, &slice, Vec::new()).await;
    assert_eq!(
        status,
        StatusCode::OK,
        "restore must return 200: {executed}"
    );
    assert_eq!(executed["sliceRef"], slice);
    assert_eq!(
        executed["counts"],
        serde_json::json!({"restored": 1, "deleted": 1, "failed": 0}),
        "{executed}"
    );
    assert_eq!(executed["suspects"], serde_json::json!([]));
    assert!(executed["durationMs"].as_u64().is_some());
    let results: Vec<(&str, &str)> = executed["entries"]
        .as_array()
        .expect("entries")
        .iter()
        .map(|entry| {
            (
                entry["path"].as_str().expect("path"),
                entry["outcome"].as_str().expect("outcome"),
            )
        })
        .collect();
    assert!(results.contains(&("notes.md", "restored")), "{results:?}");
    assert!(results.contains(&("src/new.txt", "deleted")), "{results:?}");
    assert_eq!(
        std::fs::read_to_string(ws_root.join("notes.md")).expect("notes read"),
        "before\n"
    );
    assert!(!ws_root.join("src/new.txt").exists());
    assert!(
        !ws_root.join("src").exists(),
        "empty directories left by the restore are pruned"
    );

    // Replaying the restore finds an empty plan (already at the slice).
    let (replay_status, replayed) = restore_execute(&state, WS, &slice, Vec::new()).await;
    assert_eq!(replay_status, StatusCode::OK, "{replayed}");
    assert_eq!(
        replayed["counts"],
        serde_json::json!({"restored": 0, "deleted": 0, "failed": 0})
    );
    assert_eq!(replayed["entries"], serde_json::json!([]));
    assert_eq!(replayed["suspects"], serde_json::json!([]));
}
