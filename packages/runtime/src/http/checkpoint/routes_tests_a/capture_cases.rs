use super::super::checkpoint_problem_response;
use super::super::support::*;
use axum::http::{Method, StatusCode};
use tempfile::TempDir;

use xihe_runtime::checkpoint::CheckpointStorageMode;
use xihe_runtime::checkpoint_api::CheckpointService;
use xihe_runtime::sandbox::SecurityProfile;

#[tokio::test]
pub(crate) async fn checkpoint_capture_returns_slice_shape_no_change_and_replays_idempotently() {
    let temp = workspace_root();
    let service = CheckpointService::new(temp.path());
    if !require_git(&service).await {
        return;
    }
    let state = state_with(service).await;
    declare_primary_root(&state, WS, &temp.path().join(WS));

    let capture_uri = format!("/internal/v1/runtime/workspaces/{WS}/checkpoints/capture");
    let (status, body) = send(
        &state,
        Method::POST,
        &capture_uri,
        Some(serde_json::json!({
            "runId": "run-1",
            "actor": "tester",
            "callId": "call-1",
            "abnormal": false,
            "rootId": WS,
        })),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "capture must return 200: {body}");
    assert_eq!(body["runId"], "run-1");
    assert_eq!(body["noChange"], false);
    assert_eq!(body["state"], "captured");
    assert_eq!(body["changedFiles"], serde_json::json!([]));
    assert_eq!(body["opaqueNestedRepos"], serde_json::json!([]));
    assert!(body["predecessor"].is_null());
    let slice_ref = body["sliceRef"].as_str().expect("sliceRef is a string");
    assert!(
        slice_ref.starts_with("refs/xihe/slices/"),
        "slice ref namespace: {slice_ref}"
    );
    let leaf = slice_ref.trim_start_matches("refs/xihe/slices/");
    let (epoch, hash) = leaf.split_once('-').expect("epochMs-hash leaf");
    assert!(
        epoch.chars().all(|c| c.is_ascii_digit()) && !epoch.is_empty(),
        "epochMs leaf: {leaf}"
    );
    assert_eq!(hash.len(), 40, "full commit hash: {leaf}");
    assert_eq!(body["commit"].as_str().expect("commit"), hash);
    let captured_at = body["capturedAt"].as_str().expect("capturedAt");
    assert!(
        captured_at.ends_with('Z') && chrono::DateTime::parse_from_rfc3339(captured_at).is_ok(),
        "capturedAt must be RFC3339 UTC (CP Instant.parse): {captured_at}"
    );

    // Same-run replay within this process returns the identical slice.
    let (replay_status, replay) = capture_checkpoint(&state, WS, "run-1", false).await;
    assert_eq!(replay_status, StatusCode::OK);
    assert_eq!(replay["sliceRef"], body["sliceRef"]);
    assert_eq!(replay["commit"], body["commit"]);
    assert_eq!(replay["capturedAt"], body["capturedAt"]);

    // An unchanged workspace captured under another run id writes no ref.
    let (no_change_status, no_change) = capture_checkpoint(&state, WS, "run-2", false).await;
    assert_eq!(no_change_status, StatusCode::OK, "{no_change}");
    assert_eq!(no_change["noChange"], true);
    assert!(no_change["sliceRef"].is_null());
    assert!(no_change["commit"].is_null());
    assert!(no_change["capturedAt"].is_null());
    assert_eq!(no_change["state"], "captured");
    assert_eq!(no_change["changedFiles"], serde_json::json!([]));
    assert_eq!(no_change["predecessor"], body["sliceRef"]);
}

#[tokio::test]
pub(crate) async fn checkpoint_capture_reports_changes_abnormal_state_and_accepts_c0() {
    let temp = workspace_root();
    let service = CheckpointService::new(temp.path());
    if !require_git(&service).await {
        return;
    }
    let state = state_with(service).await;
    let ws_root = temp.path().join(WS);
    declare_primary_root(&state, WS, &ws_root);

    let (_, first) = capture_checkpoint(&state, WS, "c0", false).await;
    assert_eq!(first["runId"], "c0", "{first}");
    let first_ref = first["sliceRef"].as_str().expect("slice ref").to_string();

    std::fs::create_dir_all(ws_root.join("src")).expect("fixture dirs");
    std::fs::write(ws_root.join("src/new.txt"), "created during the run\n").expect("fixture write");
    let (status, second) = capture_checkpoint(&state, WS, "run-write", true).await;
    assert_eq!(status, StatusCode::OK, "{second}");
    assert_eq!(second["noChange"], false);
    assert_eq!(second["state"], "abnormal-captured");
    assert_eq!(second["predecessor"], first_ref);
    assert_eq!(
        second["changedFiles"],
        serde_json::json!([{"status": "A", "path": "src/new.txt"}]),
        "the change set is the diff against the chain tail"
    );
}

#[tokio::test]
pub(crate) async fn off_table_store_reason_survives_problem_json() {
    let response = checkpoint_problem_response(
        StatusCode::SERVICE_UNAVAILABLE,
        "CHECKPOINT_UNAVAILABLE",
        Some("VENDOR_STORE_NEW_REASON"),
        "adapter detail",
    );
    let body = axum::body::to_bytes(response.into_body(), usize::MAX)
        .await
        .expect("body bytes");
    let value: serde_json::Value = serde_json::from_slice(&body).expect("json");
    assert_eq!(value["code"], "CHECKPOINT_UNAVAILABLE");
    assert_eq!(value["reason"], "VENDOR_STORE_NEW_REASON");
    assert_ne!(value["reason"], "GIT_FAILED");
}

#[tokio::test]
pub(crate) async fn checkpoint_capture_probe_failure_returns_503_git_unavailable() {
    let temp = workspace_root();
    let ws_root = temp.path().join(WS);
    let service =
        CheckpointService::new(temp.path()).with_git_binary("xihe-runtime-missing-git-binary");
    let state = state_with(service).await;
    // The declared root is registered but the host-git probe must answer first;
    // this keeps the 503 GIT_UNAVAILABLE contract rather than a fixture 400.
    declare_primary_root(&state, WS, &ws_root);

    let (status, body) = capture_checkpoint(&state, WS, "run-1", false).await;
    assert_eq!(status, StatusCode::SERVICE_UNAVAILABLE);
    assert_eq!(body["code"], "CHECKPOINT_UNAVAILABLE");
    assert_eq!(body["reason"], "GIT_UNAVAILABLE");
    assert!(!body["detail"].as_str().unwrap_or("").is_empty());

    let (diag_status, diagnostics) = send(&state, Method::GET, DIAGNOSTICS_URI, None).await;
    assert_eq!(diag_status, StatusCode::OK);
    assert_eq!(diagnostics["checkpoint"]["capable"], false);
    assert!(diagnostics["checkpoint"]["gitVersion"].is_null());
    assert_eq!(diagnostics["checkpoint"]["activeCaptureLocks"], 0);
    assert_eq!(diagnostics["checkpoint"]["activeRestoreLocks"], 0);
}

#[tokio::test]
pub(crate) async fn checkpoint_capture_unknown_workspace_returns_503_workspace_unknown() {
    let temp = TempDir::new().expect("fixture tempdir");
    let service = CheckpointService::new(temp.path());
    if !require_git(&service).await {
        return;
    }
    let state = state_with(service).await;

    let (status, body) = capture_checkpoint(&state, WS, "run-1", false).await;
    assert_eq!(status, StatusCode::SERVICE_UNAVAILABLE);
    assert_eq!(body["code"], "CHECKPOINT_UNAVAILABLE");
    assert_eq!(body["reason"], "WORKSPACE_UNKNOWN");
}

#[tokio::test]
pub(crate) async fn checkpoint_capture_uses_registered_workspace_path() {
    let temp = TempDir::new().expect("fixture tempdir");
    let direct = temp.path().join("direct-attach-ws");
    std::fs::create_dir_all(&direct).expect("fixture direct-attach dir");
    std::fs::write(direct.join("a.txt"), "one").expect("seed workspace file");
    let service = CheckpointService::new(temp.path());
    if !require_git(&service).await {
        return;
    }
    let shadow = service.engine().shadow_git_dir(WS).expect("shadow dir");
    let state = state_with_root(service, &direct).await;
    state
        .lifecycle
        .register_ready(
            WS,
            direct.to_str().expect("utf8 path"),
            SecurityProfile::Strict,
            1,
            &"0".repeat(64),
        )
        .await
        .expect("register direct-attach workspace");

    // No `<hostRoot>/<workspaceId>` directory exists, so only the registered
    // direct-attach path can produce a slice.
    assert!(!temp.path().join(WS).is_dir());
    let (status, body) = capture_checkpoint(&state, WS, "run-1", false).await;
    assert_eq!(status, StatusCode::OK, "{body}");
    assert!(shadow.is_dir(), "shadow repo is keyed by workspace id");
    assert!(
        direct.join("a.txt").is_file(),
        "capture did not touch the workspace"
    );
}

#[tokio::test]
pub(crate) async fn checkpoint_validation_rejects_unsafe_identifiers() {
    let temp = workspace_root();
    let ws_root = temp.path().join(WS);
    let state = state_with(CheckpointService::new(temp.path())).await;
    declare_primary_root(&state, WS, &ws_root);

    let (status, body) = capture_checkpoint(&state, WS, "../evil", false).await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    assert_eq!(body["code"], "CHECKPOINT_INVALID_REQUEST");

    let (ws_status, ws_body) = capture_checkpoint(&state, "bad.id", "run-1", false).await;
    assert_eq!(ws_status, StatusCode::BAD_REQUEST, "{ws_body}");

    let (gc_status, gc_body) = send(
        &state,
        Method::POST,
        "/internal/v1/runtime/workspaces/bad.id/checkpoints/gc",
        None,
    )
    .await;
    assert_eq!(gc_status, StatusCode::BAD_REQUEST, "{gc_body}");

    let (cleanup_status, cleanup_body) = send(
        &state,
        Method::POST,
        "/internal/v1/runtime/workspaces/bad.id/checkpoints/cleanup",
        None,
    )
    .await;
    assert_eq!(cleanup_status, StatusCode::BAD_REQUEST, "{cleanup_body}");
}

#[tokio::test]
pub(crate) async fn checkpoint_cleanup_removes_shadow_repo_and_next_capture_bootstraps() {
    let temp = workspace_root();
    let ws_root = temp.path().join(WS);
    std::fs::write(ws_root.join("a.txt"), "one").expect("seed workspace file");
    let service = CheckpointService::new(temp.path()).with_auto_gc(false);
    if !require_git(&service).await {
        return;
    }
    let shadow = service.engine().shadow_git_dir(WS).expect("shadow path");
    service.set_declared_roots(
        WS,
        vec![(WS.to_string(), ws_root.to_string_lossy().into_owned())],
    );
    let first = service
        .capture(WS, WS, "run-1", "tester", "call-1", false)
        .await
        .expect("capture bootstraps the shadow repository");
    assert!(!first.no_change);
    assert!(shadow.is_dir(), "capture bootstraps the shadow repository");
    let state = state_with(service).await;

    let cleanup_uri = format!("/internal/v1/runtime/workspaces/{WS}/checkpoints/cleanup");
    let (cleanup_status, cleanup_body) = send(&state, Method::POST, &cleanup_uri, None).await;
    assert_eq!(cleanup_status, StatusCode::OK, "{cleanup_body}");
    assert_eq!(cleanup_body["removed"], true);
    assert!(
        !shadow.exists(),
        "cleanup removes the whole shadow repository"
    );

    let (again_status, again_body) = send(&state, Method::POST, &cleanup_uri, None).await;
    assert_eq!(again_status, StatusCode::OK, "{again_body}");
    assert_eq!(again_body["removed"], false, "cleanup is idempotent");
    assert!(
        ws_root.join("a.txt").exists(),
        "workspace files are untouched"
    );

    let recapture = state
        .checkpoints
        .capture(WS, WS, "run-2", "tester", "call-1", false)
        .await
        .expect("capture after cleanup bootstraps a fresh shadow");
    assert!(!recapture.no_change);
    assert!(
        recapture
            .slice_ref
            .as_deref()
            .unwrap_or("")
            .starts_with("refs/xihe/slices/"),
        "{recapture:?}"
    );
}

#[tokio::test]
pub(crate) async fn checkpoint_cleanup_is_rejected_while_a_lock_is_held() {
    let temp = workspace_root();
    let service = CheckpointService::new(temp.path()).with_auto_gc(false);
    require_git(&service).await;
    let state = state_with(service).await;

    let guard = state.checkpoints.engine().lock_capture(WS).await;
    let uri = format!("/internal/v1/runtime/workspaces/{WS}/checkpoints/cleanup");
    let (status, body) = send(&state, Method::POST, &uri, None).await;
    assert_eq!(status, StatusCode::CONFLICT, "{body}");
    assert_eq!(body["code"], "CHECKPOINT_BUSY");
    drop(guard);

    let (released_status, released_body) = send(&state, Method::POST, &uri, None).await;
    assert_eq!(released_status, StatusCode::OK, "{released_body}");
    assert_eq!(released_body["removed"], false);
}

#[tokio::test]
pub(crate) async fn checkpoint_cleanup_removes_all_declared_roots_and_keeps_manifests() {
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
        std::fs::write(shadow.join("HEAD"), "shadow-payload").expect("shadow file");
        std::fs::create_dir_all(store.join("slices").join(root)).expect("slice dir");
        std::fs::write(
            store.join("slices").join(root).join("slice.json"),
            "slice-payload",
        )
        .expect("slice file");
        std::fs::create_dir_all(store.join("index").join("refs").join(root)).expect("refs dir");
        std::fs::write(
            store.join("index").join("refs").join(root).join("ref.json"),
            "ref-payload",
        )
        .expect("ref file");
        std::fs::write(
            store
                .join("index")
                .join("stat")
                .join(format!("{root}.json")),
            "stat-payload",
        )
        .expect("stat file");
    }
    let kept_root = "root-keep";
    let kept_shadow = state
        .checkpoints
        .engine()
        .shadow_git_dir(kept_root)
        .expect("kept shadow");
    std::fs::create_dir_all(&kept_shadow).expect("kept shadow dir");
    std::fs::create_dir_all(store.join("slices").join(kept_root)).expect("kept slice dir");

    let manifest = store
        .join("manifests")
        .join("aa")
        .join("bb")
        .join(format!("{}.json", "a".repeat(64)));
    std::fs::create_dir_all(manifest.parent().expect("manifest parent")).expect("manifest dir");
    std::fs::write(&manifest, "{\"v\":1}").expect("manifest file");

    let uri = format!("/internal/v1/runtime/workspaces/{WS}/checkpoints/cleanup");
    let (status, body) = send(
        &state,
        Method::POST,
        &uri,
        Some(serde_json::json!({ "rootIds": roots })),
    )
    .await;

    assert_eq!(status, StatusCode::OK, "{body}");
    assert_eq!(body["removed"], true);
    for root in &roots {
        assert!(
            !state
                .checkpoints
                .engine()
                .shadow_git_dir(root)
                .expect("shadow path")
                .exists(),
            "shadow for {root} must be removed"
        );
        assert!(
            !store.join("slices").join(root).exists(),
            "slices for {root}"
        );
        assert!(
            !store.join("index").join("refs").join(root).exists(),
            "refs for {root}"
        );
        assert!(
            !store
                .join("index")
                .join("stat")
                .join(format!("{root}.json"))
                .exists(),
            "stat for {root}"
        );
    }
    assert!(kept_shadow.exists(), "other roots are untouched");
    assert!(store.join("slices").join(kept_root).exists());
    assert!(
        manifest.exists(),
        "manifests belong to the existing store GC"
    );

    let (again_status, again_body) = send(
        &state,
        Method::POST,
        &uri,
        Some(serde_json::json!({ "rootIds": roots })),
    )
    .await;
    assert_eq!(again_status, StatusCode::OK, "{again_body}");
    assert_eq!(again_body["removed"], false, "cleanup is idempotent");
}

#[tokio::test]
pub(crate) async fn checkpoint_cleanup_counts_freed_bytes_across_shadow_and_store() {
    let temp = workspace_root();
    let service = CheckpointService::new(temp.path()).with_auto_gc(false);
    let shadow = service.engine().shadow_git_dir(WS).expect("shadow path");
    std::fs::create_dir_all(&shadow).expect("shadow dir");
    std::fs::write(shadow.join("payload"), "12345").expect("payload");

    let first = service
        .cleanup(WS, &[WS.to_string()])
        .await
        .expect("cleanup");

    assert!(first.removed);
    assert!(first.bytes_freed >= 5, "bytes_freed={}", first.bytes_freed);
    assert!(!shadow.exists());

    let second = service
        .cleanup(WS, &[WS.to_string()])
        .await
        .expect("idempotent cleanup");
    assert!(!second.removed);
    assert_eq!(0, second.bytes_freed);
}
