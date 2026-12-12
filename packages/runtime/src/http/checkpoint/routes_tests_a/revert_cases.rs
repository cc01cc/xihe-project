use super::super::support::*;

use tempfile::TempDir;

use xihe_runtime::checkpoint_api::CheckpointService;

#[tokio::test]
pub(crate) async fn restore_unknown_slice_maps_404_and_unavailable_maps_503() {
    let temp = workspace_root();
    let ws_root = temp.path().join(WS);
    let service = CheckpointService::new(temp.path());
    if !require_git(&service).await {
        return;
    }
    let state = state_with(service).await;
    declare_primary_root(&state, WS, &ws_root);
    let unknown = "refs/xihe/slices/1700000000000-0123456789abcdef0123456789abcdef01234567";

    let (preview_status, preview) = restore_preview(&state, WS, unknown).await;
    assert_eq!(preview_status, StatusCode::NOT_FOUND);
    assert_eq!(preview["code"], "CHECKPOINT_NOT_FOUND");
    let (execute_status, execute) = restore_execute(&state, WS, unknown, Vec::new()).await;
    assert_eq!(execute_status, StatusCode::NOT_FOUND);
    assert_eq!(execute["code"], "CHECKPOINT_NOT_FOUND");

    let broken =
        CheckpointService::new(temp.path()).with_git_binary("xihe-runtime-missing-git-binary");
    let broken_state = state_with(broken).await;
    declare_primary_root(&broken_state, WS, &ws_root);
    let (broken_status, broken_body) = restore_preview(&broken_state, WS, unknown).await;
    assert_eq!(broken_status, StatusCode::SERVICE_UNAVAILABLE);
    assert_eq!(broken_body["code"], "CHECKPOINT_UNAVAILABLE");
    assert_eq!(broken_body["reason"], "GIT_UNAVAILABLE");

    let missing = TempDir::new().expect("fixture tempdir");
    let missing_state = state_with(CheckpointService::new(missing.path())).await;
    let (missing_status, missing_body) = restore_preview(&missing_state, WS, unknown).await;
    assert_eq!(missing_status, StatusCode::SERVICE_UNAVAILABLE);
    assert_eq!(missing_body["code"], "CHECKPOINT_UNAVAILABLE");
    assert_eq!(missing_body["reason"], "WORKSPACE_UNKNOWN");
}

#[tokio::test]
pub(crate) async fn restore_type_change_requires_acknowledgement() {
    let temp = workspace_root();
    let ws_root = temp.path().join(WS);
    std::fs::write(ws_root.join("p"), "p-base").expect("fixture file");
    let service = CheckpointService::new(temp.path());
    if !require_git(&service).await {
        return;
    }
    let state = state_with(service).await;
    declare_primary_root(&state, WS, &ws_root);
    let (_, first) = capture_checkpoint(&state, WS, "run-1", false).await;
    let slice = first["sliceRef"].as_str().expect("slice ref").to_string();

    // The file became a directory containing a file (file → directory).
    std::fs::remove_file(ws_root.join("p")).expect("remove file");
    std::fs::create_dir_all(ws_root.join("p")).expect("create dir");
    std::fs::write(ws_root.join("p/child.txt"), "child").expect("write child");

    let (preview_status, preview) = restore_preview(&state, WS, &slice).await;
    assert_eq!(preview_status, StatusCode::OK, "{preview}");
    assert_eq!(
        preview["counts"],
        serde_json::json!({"restore": 1, "delete": 1, "typeConflict": 1})
    );
    let conflict = preview["entries"]
        .as_array()
        .expect("entries")
        .iter()
        .find(|entry| entry["state"] == "type_conflict")
        .expect("type conflict entry");
    assert_eq!(conflict["path"], "p");
    assert_eq!(conflict["reason"], "TYPE_CHANGE");

    let (blocked_status, blocked) = restore_execute(&state, WS, &slice, Vec::new()).await;
    assert_eq!(blocked_status, StatusCode::CONFLICT, "{blocked}");
    assert_eq!(blocked["code"], "CHECKPOINT_TYPE_CHANGES_UNACKNOWLEDGED");
    assert_eq!(blocked["paths"], serde_json::json!(["p"]));
    assert_eq!(
        std::fs::read_to_string(ws_root.join("p/child.txt")).expect("child"),
        "child",
        "the gate must precede mutation"
    );

    let (status, executed) = restore_execute(&state, WS, &slice, vec!["p".to_string()]).await;
    assert_eq!(status, StatusCode::OK, "{executed}");
    assert_eq!(
        executed["counts"],
        serde_json::json!({"restored": 1, "deleted": 1, "failed": 0})
    );
    assert!(!ws_root.join("p/child.txt").exists());
    assert_eq!(
        std::fs::read_to_string(ws_root.join("p")).expect("restored file"),
        "p-base"
    );
}

#[tokio::test]
pub(crate) async fn restore_lock_maps_409_checkpoint_restore_locked() {
    let temp = workspace_root();
    let service = CheckpointService::new(temp.path());
    if !require_git(&service).await {
        return;
    }
    let state = state_with(service).await;
    declare_primary_root(&state, WS, &temp.path().join(WS));
    let (_, first) = capture_checkpoint(&state, WS, "run-1", false).await;
    let slice = first["sliceRef"].as_str().expect("slice ref").to_string();

    let guard = state
        .checkpoints
        .engine()
        .try_lock_restore(WS)
        .expect("fixture restore lock");
    let (status, body) = restore_execute(&state, WS, &slice, Vec::new()).await;
    assert_eq!(status, StatusCode::CONFLICT, "{body}");
    assert_eq!(body["code"], "CHECKPOINT_RESTORE_LOCKED");
    drop(guard);

    // With the restore lock free the same request succeeds.
    let (status, body) = restore_execute(&state, WS, &slice, Vec::new()).await;
    assert_eq!(status, StatusCode::OK, "{body}");
}

#[tokio::test]
pub(crate) async fn checkpoint_blob_serves_slice_text_and_rejects_caps_paths_and_binary() {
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
    let first_slice = first["sliceRef"].as_str().expect("slice ref").to_string();

    std::fs::write(ws_root.join("notes.md"), "after\n").expect("fixture modify");
    std::fs::create_dir_all(ws_root.join("src")).expect("fixture dirs");
    std::fs::write(ws_root.join("src/new.txt"), "created during the run\n").expect("fixture write");
    std::fs::write(ws_root.join("big.txt"), vec![b'a'; 1024 * 1024 + 1]).expect("fixture big file");
    std::fs::write(ws_root.join("bin.dat"), [0x62_u8, 0x69, 0x6e, 0x00, 0xff])
        .expect("fixture binary");
    let (_, second) = capture_checkpoint(&state, WS, "run-2", false).await;
    let second_slice = second["sliceRef"].as_str().expect("slice ref").to_string();

    let blob_uri = |slice: &str, path: &str| {
        format!(
            "/internal/v1/runtime/workspaces/{WS}/checkpoints/blob?sliceRef={slice}&path={path}&rootId={WS}"
        )
    };
    let blob_uri_encoded = |slice: &str, path: &str| {
        let encoded = slice.replace('/', "%2F");
        format!(
            "/internal/v1/runtime/workspaces/{WS}/checkpoints/blob?sliceRef={encoded}&path={path}&rootId={WS}"
        )
    };

    let (status, content_type, body) =
        send_text(&state, &blob_uri_encoded(&first_slice, "notes.md")).await;
    assert_eq!(status, StatusCode::OK, "{body}");
    assert_eq!(content_type.as_deref(), Some("text/plain; charset=utf-8"));
    assert_eq!(body, "before\n");
    let (_, _, after_body) = send_text(&state, &blob_uri_encoded(&second_slice, "notes.md")).await;
    assert_eq!(after_body, "after\n");
    let (_, _, created_body) =
        send_text(&state, &blob_uri_encoded(&second_slice, "src%2Fnew.txt")).await;
    assert_eq!(created_body, "created during the run\n");

    // A path absent from that slice and an unknown slice are 404s.
    let (missing_path, _, _) =
        send_text(&state, &blob_uri_encoded(&first_slice, "missing.txt")).await;
    assert_eq!(missing_path, StatusCode::NOT_FOUND);
    let unknown = "refs/xihe/slices/1700000000000-0123456789abcdef0123456789abcdef01234567";
    let (missing_slice, _, _) = send_text(&state, &blob_uri_encoded(unknown, "notes.md")).await;
    assert_eq!(missing_slice, StatusCode::NOT_FOUND);

    for path in ["..%2Fevil.txt", "%2Fetc%2Fpasswd", "src", "bin.dat"] {
        let (bad, _, body) = send_text(&state, &blob_uri_encoded(&second_slice, path)).await;
        assert_eq!(bad, StatusCode::BAD_REQUEST, "{path}: {body}");
    }
    let (too_large, _, large_body) =
        send_text(&state, &blob_uri_encoded(&second_slice, "big.txt")).await;
    assert_eq!(too_large, StatusCode::PAYLOAD_TOO_LARGE, "{large_body}");
    assert!(large_body.contains("CHECKPOINT_BLOB_TOO_LARGE"));

    let (no_query, _, _) = send_text(
        &state,
        &format!("/internal/v1/runtime/workspaces/{WS}/checkpoints/blob"),
    )
    .await;
    assert_eq!(no_query, StatusCode::BAD_REQUEST);

    let (invalid_slice, _, _) =
        send_text(&state, &blob_uri("refs%2Fxihe%2Frun-1%2Fend", "notes.md")).await;
    assert_eq!(
        invalid_slice,
        StatusCode::NOT_FOUND,
        "malformed slice refs are rejected as not found"
    );
}
