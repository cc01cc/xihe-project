#[tokio::test]
pub(crate) async fn test_workspace_not_found() {
    let (app, _own_ws_id, _dir, _cp) = setup_ws().await;

    let state = State(app);
    let path = Path("ws-nonexistent".to_string());
    let json = Json(ReadFileRestRequest {
        path: "x.txt".into(),
        max_bytes: None,
        root_id: Some("root-test".into()),
    });
    let result = handle_read_file(state, path, json).await;
    match result {
        Err((status, _)) => assert_eq!(status, StatusCode::NOT_FOUND),
        Ok(_) => panic!("expected 404 but got OK"),
    }
}

#[tokio::test]
pub(crate) async fn test_write_binary_handler() {
    let (app, ws_id, _dir, _cp) = setup_ws().await;

    // URL-encoded path "test/hello.txt"
    let state = State(app);
    let query = Query(WriteBinaryQuery {
        root_id: Some(ws_id.clone()),
    });
    let path = Path((ws_id, "test%2Fhello.txt".to_string()));
    let body = Body::from("Hello, Binary!");
    let result = handle_write_binary(state, path, query, body).await.unwrap();
    assert!(
        result
            .get("message")
            .and_then(|v| v.as_str())
            .unwrap()
            .contains("Written")
    );
}

#[tokio::test]
pub(crate) async fn test_write_binary_without_root_id_fails_closed() {
    let (app, ws_id, _dir, _cp) = setup_ws().await;
    let state = State(app);
    let path = Path((ws_id, "rootless.txt".to_string()));
    let query = Query(WriteBinaryQuery { root_id: None });

    let error = handle_write_binary(state, path, query, Body::from("nope"))
        .await
        .expect_err("a rootless binary write must fail closed");

    assert_eq!(error.0, StatusCode::BAD_REQUEST);
    assert_eq!(error.1.0["code"], "ROOT_ID_REQUIRED");
}

#[tokio::test]
pub(crate) async fn test_write_binary_rejects_parent_traversal_inside_explicit_root() {
    let (app, ws_id, _dir, _cp) = setup_ws().await;
    let state = State(app);
    let path = Path((ws_id.clone(), "..%2Fescape.txt".to_string()));
    let query = Query(WriteBinaryQuery {
        root_id: Some(ws_id),
    });

    let error = handle_write_binary(state, path, query, Body::from("nope"))
        .await
        .expect_err("parent traversal must stay outside the declared root");

    assert_eq!(error.0, StatusCode::FORBIDDEN);
    assert_eq!(error.1.0["code"], "FORBIDDEN");
}

#[tokio::test]
pub(crate) async fn test_max_bytes_truncation() {
    let (app, ws_id, _dir, _cp) = setup_ws().await;

    // Write a 100-byte file via fs
    let ws = app.registry.get(&ws_id).await.unwrap();
    let content = "A".repeat(100);
    fs::write_file_binary("large.txt", content.as_bytes(), &ws.workspace_path)
        .await
        .unwrap();

    // Read with max_bytes=10
    let state = State(app);
    let path = Path(ws_id.clone());
    let json = Json(ReadFileRestRequest {
        path: "large.txt".into(),
        max_bytes: Some(10),
        root_id: Some(ws_id),
    });
    let result = handle_read_file(state, path, json).await.unwrap();
    assert_eq!(result.content.len(), 10);
    assert!(result.truncated);
}

#[tokio::test]
pub(crate) async fn test_list_directory_handler() {
    let (app, ws_id, _dir, _cp) = setup_ws().await;

    // Write two files via fs
    let ws = app.registry.get(&ws_id).await.unwrap();
    fs::write_file_binary("a.txt", b"data", &ws.workspace_path)
        .await
        .unwrap();
    fs::write_file_binary("b.txt", b"data", &ws.workspace_path)
        .await
        .unwrap();

    // List via handler
    let state = State(app);
    let path = Path(ws_id.clone());
    let json = Json(RootFileRequest {
        path: ".".into(),
        root_id: Some(ws_id),
    });
    let result = handle_list_directory(state, path, json).await.unwrap();
    let names: Vec<&str> = result.entries.iter().map(|e| e.name.as_str()).collect();
    assert!(names.contains(&"a.txt"));
    assert!(names.contains(&"b.txt"));
}

// Mutations share the Sandbox executor. Without a Docker
// container these handlers fail closed (503); success is covered by
// Docker-backed Host E2E, not by host-direct unit tests.
#[tokio::test]
pub(crate) async fn test_delete_file_handler() {
    let (app, ws_id, _dir, _cp) = setup_ws().await;

    // Write via fs so the file exists on the host.
    let ws = app.registry.get(&ws_id).await.unwrap();
    fs::write_file_binary("del.txt", b"to delete", &ws.workspace_path)
        .await
        .unwrap();

    // The delete path goes through the Sandbox executor; the
    // test sandbox container is running, so the delete must succeed and the
    // file be gone afterwards (no host-direct fallback exists).
    let state = State(app);
    let path = Path(ws_id.clone());
    let json = Json(RootFileRequest {
        path: "del.txt".into(),
        root_id: Some(ws_id),
    });
    let _ = handle_delete_file(state, path, json)
        .await
        .expect("executor delete must succeed with the test container running");
    assert!(
        fs::read_file("del.txt", &ws.workspace_path).await.is_err(),
        "deleted file must be gone from WorkspaceStorage"
    );
}

#[tokio::test]
pub(crate) async fn test_mkdir_handler() {
    let (app, ws_id, _dir, _cp) = setup_ws().await;
    let ws = app.registry.get(&ws_id).await.unwrap();

    let state = State(app);
    let path = Path(ws_id.clone());
    let json = Json(RootFileRequest {
        path: "sub/dir".into(),
        root_id: Some(ws_id),
    });
    let _ = handle_mkdir(state, path, json)
        .await
        .expect("executor mkdir must succeed with the test container running");
    let info = fs::get_file_info("sub/dir", &ws.workspace_path).unwrap();
    assert!(
        info.is_dir,
        "created directory must exist in WorkspaceStorage"
    );
}

#[tokio::test]
pub(crate) async fn test_stat_handler() {
    let (app, ws_id, _dir, _cp) = setup_ws().await;

    // Write via fs
    let ws = app.registry.get(&ws_id).await.unwrap();
    fs::write_file_binary("metrics.txt", b"metrics data", &ws.workspace_path)
        .await
        .unwrap();

    // Stat via handler
    let state = State(app);
    let path = Path(ws_id.clone());
    let json = Json(RootFileRequest {
        path: "metrics.txt".into(),
        root_id: Some(ws_id),
    });
    let result = handle_stat(state, path, json).await.unwrap();
    assert_eq!(result.name, "metrics.txt");
    assert!(!result.is_dir);
}

#[tokio::test]
pub(crate) async fn test_binary_write_and_stat() {
    let (app, ws_id, _dir, _cp) = setup_ws().await;

    // Write via handler
    let state = State(app.clone());
    let path = Path((ws_id.clone(), "binary.bin".to_string()));
    let query = Query(WriteBinaryQuery {
        root_id: Some(ws_id.clone()),
    });
    let bin_data: Vec<u8> = vec![0x00, 0x01, 0x02, 0xFF, 0xFE];
    let body = Body::from(bin_data.clone());
    let _ = handle_write_binary(state, path, query, body).await.unwrap();

    // Stat via handler
    let state = State(app);
    let path = Path(ws_id.clone());
    let json = Json(RootFileRequest {
        path: "binary.bin".into(),
        root_id: Some(ws_id),
    });
    let result = handle_stat(state, path, json).await.unwrap();
    assert_eq!(result.size as usize, bin_data.len());
}

// ---- rootId on REST file endpoints ----

/// Unknown rootId fails closed with 400 before any filesystem access —
/// 先定根 never guesses a boundary.
#[tokio::test]
pub(crate) async fn test_read_unknown_root_id_fails_closed_400() {
    let primary = TempDir::new().unwrap();
    let (app, ws_id, _dir, _cp) = setup_ws_light(serde_json::json!([
        {"rootId": "ws-primary", "hostPath": primary.path().to_string_lossy()},
    ]))
    .await;

    let state = State(app);
    let path = Path(ws_id);
    let json = Json(ReadFileRestRequest {
        path: "x.txt".into(),
        max_bytes: None,
        root_id: Some("root-unknown".into()),
    });
    let result = handle_read_file(state, path, json).await;
    match result {
        Err((status, Json(body))) => {
            assert_eq!(status, StatusCode::BAD_REQUEST);
            assert_eq!(body["code"], "INVALID_REQUEST");
        }
        Ok(_) => panic!("unknown rootId must fail closed, not resolve"),
    }
}

/// A well-known non-primary root resolves its boundary and
/// is **served** for reads; the other 501 is the
/// execution-mode gate (`PER_ROOT_READ_UNSUPPORTED`, e.g. docker), which is
/// a different code on purpose so the two failures stay distinguishable.
#[tokio::test]
pub(crate) async fn test_read_non_primary_root_is_routed_not_write_gated() {
    let primary = TempDir::new().unwrap();
    let root_b = TempDir::new().unwrap();
    let (app, ws_id, _dir, _cp) = setup_ws_light(serde_json::json!([
        {"rootId": "ws-primary", "hostPath": primary.path().to_string_lossy()},
        {"rootId": "root-b", "hostPath": root_b.path().to_string_lossy()},
    ]))
    .await;

    let state = State(app);
    let path = Path(ws_id);
    let json = Json(ReadFileRestRequest {
        path: "x.txt".into(),
        max_bytes: None,
        root_id: Some("root-b".into()),
    });
    match handle_read_file(state, path, json).await {
        Err((status, Json(body))) => {
            assert_eq!(status, StatusCode::NOT_IMPLEMENTED);
            assert_eq!(
                body["code"], "PER_ROOT_READ_UNSUPPORTED",
                "reads must not fall back to the write gate: {body}"
            );
        }
        Ok(Json(result)) => assert!(
            !result.found,
            "a served non-primary read must answer found:false for a missing file"
        ),
    }
}

/// `windows-host` has no primary/secondary split.
/// Each declared root resolves against its own host path, and the read AND
/// write round-trip must land in the selected root.
#[tokio::test]
pub(crate) async fn test_windows_host_multi_root_read_write_matrix() {
    let primary = TempDir::new().unwrap();
    let root_b = TempDir::new().unwrap();
    let (app, ws_id, _dir, _cp) = setup_ws_light_mode(
        serde_json::json!([
            {"rootId": "ws-primary", "hostPath": primary.path().to_string_lossy()},
            {"rootId": "root-b", "hostPath": root_b.path().to_string_lossy()},
        ]),
        "windows-host",
    )
    .await;

    // ---- declared root write (bytes) ----
    let state = State(app.clone());
    let path = Path((ws_id.clone(), "from-root-b.txt".to_string()));
    let query = Query(WriteBinaryQuery {
        root_id: Some("root-b".into()),
    });
    let body = Body::from("root-b-bytes");
    let _ = handle_write_binary(state, path, query, body).await.unwrap();
    assert_eq!(
        std::fs::read_to_string(root_b.path().join("from-root-b.txt")).unwrap(),
        "root-b-bytes",
        "declared-root write must land in root B, not the primary root"
    );
    assert!(!primary.path().join("from-root-b.txt").exists());

    // ---- declared root read ----
    let state = State(app.clone());
    let path = Path(ws_id.clone());
    let json = Json(ReadFileRestRequest {
        path: "from-root-b.txt".into(),
        max_bytes: None,
        root_id: Some("root-b".into()),
    });
    let result = handle_read_file(state, path, json).await.unwrap();
    assert!(result.found);
    assert_eq!(result.content, "root-b-bytes");

    // ---- declared root mkdir + delete ----
    let state = State(app.clone());
    let path = Path(ws_id.clone());
    let json = Json(RootFileRequest {
        path: "new-dir".into(),
        root_id: Some("root-b".into()),
    });
    let _ = handle_mkdir(state, path, json).await.unwrap();
    assert!(root_b.path().join("new-dir").is_dir());
    assert!(!primary.path().join("new-dir").exists());

    let state = State(app.clone());
    let path = Path(ws_id.clone());
    let json = Json(RootFileRequest {
        path: "from-root-b.txt".into(),
        root_id: Some("root-b".into()),
    });
    let _ = handle_delete_file(state, path, json).await.unwrap();
    assert!(!root_b.path().join("from-root-b.txt").exists());
}

/// A mode that still cannot address a declared root
/// (`docker`) must answer the explicit 501 code instead of silently writing
/// to the primary root. MXC is not in that set: it grants every
/// declared root and routes the file worker by `rootId`.
/// (Docker roots are not reachable here: CP refuses to declare them at all,
/// see WorkspaceBackendPolicy.requireRootCountSupported; its runtime code is
/// pinned by the unit matrix in `executor.rs`.)
#[tokio::test]
pub(crate) async fn test_declared_root_write_docker_fails_closed_501() {
    // No explicit executionMode selects the docker default; the
    // declared-root gate must still answer 501 before any dispatch.
    for mode in ["docker-default"] {
        let primary = TempDir::new().unwrap();
        let root_b = TempDir::new().unwrap();
        let (app, ws_id, _dir, _cp) = setup_ws_light(serde_json::json!([
            {"rootId": "ws-primary", "hostPath": primary.path().to_string_lossy()},
            {"rootId": "root-b", "hostPath": root_b.path().to_string_lossy()},
        ]))
        .await;

        let state = State(app);
        let path = Path(ws_id);
        let json = Json(RootFileRequest {
            path: "new-dir".into(),
            root_id: Some("root-b".into()),
        });
        match handle_mkdir(state, path, json).await {
            Err((status, Json(body))) => {
                assert_eq!(status, StatusCode::NOT_IMPLEMENTED, "mode={mode}");
                assert_eq!(
                    body["code"], "PER_ROOT_EXECUTION_UNSUPPORTED",
                    "mode={mode}"
                );
                assert!(
                    body["detail"]
                        .as_str()
                        .unwrap_or("")
                        .contains("PER_ROOT_WRITE_UNSUPPORTED"),
                    "mode={mode} body={body}"
                );
            }
            Ok(_) => panic!("declared-root writes must fail closed on mode={mode}"),
        }
        assert!(!root_b.path().join("new-dir").exists(), "mode={mode}");
    }
}
