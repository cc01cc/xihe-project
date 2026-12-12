#[tokio::test]
async fn direct_attach_registration_sets_work_tree_and_detects_nested_repo() {
    let state = test_state("http://127.0.0.1:9").await;
    let dir = tempfile::tempdir().expect("workspace dir");
    let primary = dir.path().to_string_lossy().to_string();
    let nested = dir.path().join("vendor").join("lib");
    std::fs::create_dir_all(&nested).expect("nested dir");
    std::fs::write(nested.join("README.md"), "nested\n").expect("nested file");
    for args in [
        vec!["init", "-q"],
        vec!["config", "user.email", "test@test.local"],
        vec!["config", "user.name", "test"],
        vec!["add", "-A"],
        vec!["commit", "-q", "-m", "nested base"],
    ] {
        std::process::Command::new("git")
            .args(&args)
            .current_dir(&nested)
            .status()
            .expect("git command");
    }
    let request = registration_request(
        "ws-direct-reg",
        Some(primary.clone()),
        None,
        Some("windows-host"),
        Some(vec![RegisterRoot {
            root_id: "ws-direct-reg".to_string(),
            host_path: primary.clone(),
        }]),
    );
    let response = create_workspace_handler(State(state.clone()), AxumJson(request))
        .await
        .expect("registration accepted");
    assert_eq!(response.0.status, "ok");
    let instance = state
        .registry
        .get("ws-direct-reg")
        .await
        .expect("registered instance");
    assert_eq!(instance.workspace_path, primary);
    state.refresh_checkpoint_work_tree("ws-direct-reg").await;
    let detected = state
        .checkpoints
        .detect_nested_repos("ws-direct-reg")
        .await
        .expect("nested discovery");
    assert!(
        detected.iter().any(|item| item.path == "vendor/lib"),
        "nested repo must be discoverable after registration, got {detected:?}"
    );
}

#[tokio::test]
async fn direct_attach_registration_rejects_inconsistent_requests() {
    let state = test_state("http://127.0.0.1:9").await;
    let dir = tempfile::tempdir().expect("workspace dir");
    let primary = dir.path().to_string_lossy().to_string();
    let relative = "relative/workspace".to_string();
    let missing = dir.path().join("missing").to_string_lossy().to_string();
    let cases = vec![
        registration_request(
            "ws-reject",
            Some(primary.clone()),
            Some("ws-reject"),
            None,
            None,
        ),
        registration_request("ws-reject", Some(relative), None, None, None),
        registration_request("ws-reject", Some(missing), None, None, None),
        registration_request("ws-reject", Some(primary), None, Some("docker"), None),
    ];
    for request in cases {
        match create_workspace_handler(State(state.clone()), AxumJson(request)).await {
            Ok(_) => panic!("inconsistent registration must be rejected"),
            Err(error) => assert_eq!(error.0, StatusCode::BAD_REQUEST, "unexpected {error:?}"),
        }
    }
}

#[tokio::test]
async fn direct_attach_registration_is_overwrite_idempotent() {
    let state = test_state("http://127.0.0.1:9").await;
    let first = tempfile::tempdir().expect("first dir");
    let second = tempfile::tempdir().expect("second dir");
    let child = second.path().join("vendor").join("lib");
    std::fs::create_dir_all(&child).expect("child dir");
    let first_path = first.path().to_string_lossy().to_string();
    let second_path = second.path().to_string_lossy().to_string();
    let child_path = child.to_string_lossy().to_string();

    let first_request = registration_request(
        "ws-idem",
        Some(first_path.clone()),
        None,
        Some("windows-host"),
        Some(vec![RegisterRoot {
            root_id: "ws-idem".to_string(),
            host_path: first_path.clone(),
        }]),
    );
    let _ = create_workspace_handler(State(state.clone()), AxumJson(first_request))
        .await
        .expect("first registration");

    let roots = vec![
        RegisterRoot {
            root_id: "ws-idem".to_string(),
            host_path: second_path.clone(),
        },
        RegisterRoot {
            root_id: "root-child".to_string(),
            host_path: child_path.clone(),
        },
    ];
    let second_request = registration_request(
        "ws-idem",
        Some(second_path.clone()),
        None,
        Some("windows-host"),
        Some(roots),
    );
    let _ = create_workspace_handler(State(state.clone()), AxumJson(second_request))
        .await
        .expect("second registration");

    let instance = state
        .registry
        .get("ws-idem")
        .await
        .expect("single overwritten instance");
    assert_eq!(instance.workspace_path, second_path);
    // A real declaring root is listed and stale work-tree overrides leak:
    // every declared root (including the primary) must be a routable root,
    // so the re-registration must keep both entries.
    assert_eq!(
        state.checkpoints.declared_roots("ws-idem"),
        vec![
            ("ws-idem".to_string(), second_path.clone()),
            ("root-child".to_string(), child_path)
        ]
    );
}

#[tokio::test]
async fn registration_requires_one_of_storage_ref_or_workspace_path() {
    let state = test_state("http://127.0.0.1:9").await;
    let request = registration_request("ws-empty", None, None, None, None);
    match create_workspace_handler(State(state), AxumJson(request)).await {
        Ok(_) => panic!("registration without a target must be rejected"),
        Err(error) => {
            assert_eq!(
                error.0,
                StatusCode::UNPROCESSABLE_ENTITY,
                "unexpected {error:?}"
            );
            assert_eq!(error.1.0["code"], "EXECUTION_SPEC_INVALID");
        }
    }
}

/// CP's direct_attach wire is `workspaceId + workspacePath + executionMode + roots`.
/// The response must keep the serialized field names (`status` / `workspaceId`),
/// not only the Rust struct fields.
#[tokio::test]
async fn direct_attach_registration_serializes_the_cp_wire_response() {
    let state = test_state("http://127.0.0.1:9").await;
    let dir = tempfile::tempdir().expect("workspace dir");
    let primary = dir.path().to_string_lossy().to_string();
    let request = registration_request(
        "ws-wire",
        Some(primary.clone()),
        None,
        Some("windows-host"),
        Some(vec![RegisterRoot {
            root_id: "ws-wire".to_string(),
            host_path: primary,
        }]),
    );
    let response = create_workspace_handler(State(state), AxumJson(request))
        .await
        .expect("CP direct_attach wire must be accepted");
    let body = serde_json::to_value(response.0).expect("serialize create response");
    assert_eq!(body["status"], serde_json::json!("ok"));
    assert_eq!(body["workspaceId"], serde_json::json!("ws-wire"));
}

/// `storageRef` and `workspacePath` are two different registration modes and
/// stay mutually exclusive: CP never sends both. A client that does gets a
/// typed 400, not a silent pick-one.
#[tokio::test]
async fn registration_rejects_storage_ref_alongside_workspace_path() {
    let state = test_state("http://127.0.0.1:9").await;
    let dir = tempfile::tempdir().expect("workspace dir");
    let primary = dir.path().to_string_lossy().to_string();
    let request = registration_request("ws-mixed", Some(primary), Some("ws-mixed"), None, None);
    let error = create_workspace_handler(State(state), AxumJson(request))
        .await
        .expect_err("mixed registration must be rejected");
    assert_eq!(error.0, StatusCode::BAD_REQUEST, "unexpected {error:?}");
    assert_eq!(error.1.0["code"], "INVALID_REQUEST");
    let detail = error.1.0["detail"].as_str().unwrap_or_default();
    assert!(
        detail.contains("mutually exclusive"),
        "detail must name the conflicting fields, got {detail:?}"
    );
}

/// storageRef + roots is a typed 400, not a 200 that silently drops the
/// roots. The managed storageRef branch has no host roots to apply.
#[tokio::test]
async fn registration_rejects_roots_without_workspace_path() {
    let state = test_state("http://127.0.0.1:9").await;
    let request = registration_request(
        "ws-roots-no-path",
        None,
        Some("ws-roots-no-path"),
        None,
        Some(vec![RegisterRoot {
            root_id: "ws-roots-no-path".to_string(),
            host_path: "/ignored/secondary".to_string(),
        }]),
    );
    let error = create_workspace_handler(State(state), AxumJson(request))
        .await
        .expect_err("storageRef + roots must be rejected");
    assert_eq!(error.0, StatusCode::BAD_REQUEST, "unexpected {error:?}");
    assert_eq!(error.1.0["code"], "INVALID_REQUEST");
    let detail = error.1.0["detail"].as_str().unwrap_or_default();
    assert!(
        detail.contains("roots requires workspacePath"),
        "detail must name the missing field, got {detail:?}"
    );
}

/// storageRef alone still registers with 200 and never touches roots (no
/// materialization, no declared roots).
#[tokio::test]
async fn registration_accepts_storage_ref_without_roots() {
    let _serial = PROCESS_LOCK.lock().await;
    let dir = tempfile::tempdir().expect("host root");
    let _pin = HostRootPin::set(dir.path());
    let state = test_state("http://127.0.0.1:9").await;
    let request = registration_request("ws-managed", None, Some("ws-managed"), None, None);
    let response = create_workspace_handler(State(state), AxumJson(request))
        .await
        .expect("storageRef-only registration must be accepted");
    assert_eq!(response.0.status, "ok");
    assert_eq!(response.0.ws_id, "ws-managed");
}
