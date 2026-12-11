//! capture / gc / cleanup / revert / blob 的端点级用例（自 `checkpoint_handler_tests` 原样搬移，task-1262 刀 5）。
#![allow(dead_code)]

use super::checkpoint_problem_response;
use super::support::*;
use axum::http::{Method, StatusCode};
use tempfile::TempDir;
use xihe_runtime::checkpoint::{CheckpointStorageMode, NestedRepoPolicy};
use xihe_runtime::checkpoint_api::CheckpointService;
use xihe_runtime::sandbox::SecurityProfile;

#[tokio::test]
async fn checkpoint_capture_returns_slice_shape_no_change_and_replays_idempotently() {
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
async fn checkpoint_capture_reports_changes_abnormal_state_and_accepts_c0() {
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
async fn off_table_store_reason_survives_problem_json() {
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
async fn checkpoint_capture_probe_failure_returns_503_git_unavailable() {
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
async fn checkpoint_capture_unknown_workspace_returns_503_workspace_unknown() {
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
async fn checkpoint_capture_uses_registered_workspace_path() {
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

    // The legacy `<hostRoot>/<workspaceId>` directory intentionally does not
    // exist, so only the registered direct-attach path can produce a slice.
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
async fn checkpoint_validation_rejects_unsafe_identifiers() {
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
async fn checkpoint_cleanup_removes_shadow_repo_and_next_capture_bootstraps() {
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
async fn checkpoint_cleanup_is_rejected_while_a_lock_is_held() {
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
async fn checkpoint_cleanup_removes_all_declared_roots_and_keeps_manifests() {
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
async fn checkpoint_cleanup_counts_freed_bytes_across_shadow_and_store() {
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

#[tokio::test]
async fn checkpoint_cleanup_busy_root_does_not_partially_delete() {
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
async fn checkpoint_cleanup_busy_restore_does_not_partially_delete() {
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
async fn checkpoint_capture_nested_repo_policy_is_explicit() {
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
async fn checkpoint_gc_counts_slices_and_keeps_the_newest() {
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
async fn checkpoint_diagnostics_reports_locks_and_shadow_root() {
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
async fn restore_preview_and_execute_round_trip() {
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

#[tokio::test]
async fn restore_unknown_slice_maps_404_and_unavailable_maps_503() {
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
async fn restore_type_change_requires_acknowledgement() {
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
async fn restore_lock_maps_409_checkpoint_restore_locked() {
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
async fn checkpoint_blob_serves_slice_text_and_rejects_caps_paths_and_binary() {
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
