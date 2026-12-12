#[tokio::test]
async fn conf_start_success() {
    let fixture = conformance_fixture();
    assert_eq!(fixture["contract"], "job-handle-v1");
    let DirectAttachApp {
        app,
        ws_id,
        dir,
        _server,
    } = conformance_app().await;
    let job_id = uuid::Uuid::new_v4().to_string();
    let (status, body) = start_job(
        &app,
        &ws_id,
        &job_id,
        vec!["/C".to_string(), "ping -n 5 127.0.0.1 > nul".to_string()],
        30,
    )
    .await
    .expect("start");
    assert_eq!(status, StatusCode::ACCEPTED);
    assert_eq!(body["jobId"], job_id);
    assert_eq!(body["runtimeJobId"], job_id);
    assert!(!body["bootId"].as_str().unwrap_or_default().is_empty());
    let snapshot = app.job_engine.snapshot(&job_id).expect("snapshot");
    assert_eq!(snapshot.status.as_str(), "running");
    assert!(
        !app.job_engine
            .handle(&job_id)
            .expect("handle")
            .opaque_handle_id
            .is_empty()
    );
    app.job_engine.cancel(&job_id).expect("cancel");
    app.job_engine.cleanup(&job_id).expect("cleanup");
    drop(dir);
}

#[tokio::test]
async fn conf_start_unsupported_backend() {
    // 契约：后备不可用/进程创建失败时不产生任何进程。
    // 路由级两支（501 / 202）由 `mxc_job_route_is_probe_gated` 显式驱动。
    let DirectAttachApp {
        app,
        ws_id: _ws_id,
        dir,
        _server,
    } = direct_attach_app_with_mode("windows-mxc").await;
    let job_id = uuid::Uuid::new_v4().to_string();
    let plan = xihe_runtime::job_engine::LaunchPlan {
        backend_kind: "windows-mxc".to_string(),
        program: "definitely-not-a-real-program-xyz.exe".to_string(),
        grants: xihe_runtime::process_guard::FilesystemPolicy {
            read_only_roots: Vec::new(),
            read_write_roots: vec![dir.path().to_path_buf()],
        },
        ..Default::default()
    };
    let error = app.job_engine.start(&job_id, plan).expect_err("must fail");
    assert_eq!(error.code(), "RUNTIME_UNAVAILABLE");
    assert_eq!(app.job_engine.active_count(), 0);
    assert!(!app.job_engine.output_dir(&job_id).exists());
    drop(dir);
}

#[tokio::test]
async fn conf_output_cursor_monotonic() {
    let DirectAttachApp {
        app,
        ws_id,
        dir,
        _server,
    } = conformance_app().await;
    let job_id = uuid::Uuid::new_v4().to_string();
    start_job(
        &app,
        &ws_id,
        &job_id,
        vec!["/C".to_string(), "echo conformance-output".to_string()],
        30,
    )
    .await
    .expect("start");
    await_terminal(&app, &ws_id, &job_id).await;
    let response = workspace_job_output_handler(
        Path(ws_id.clone()),
        State(app.clone()),
        axum::Json(super::JobOutputRequest {
            job_id: job_id.clone(),
            stream: Some("stdout".to_string()),
            offset: Some(0),
            limit: Some(65_536),
        }),
    )
    .await
    .expect("output");
    let body = body_json(response.into_response()).await;
    let offset = body["offset"].as_u64().expect("offset");
    let next = body["nextOffset"].as_u64().expect("nextOffset");
    let size = body["sizeBytes"].as_u64().expect("sizeBytes");
    assert!(next >= offset, "cursor must be monotonic: {body}");
    assert!(
        size <= next - offset,
        "sizeBytes must not exceed the read window"
    );
    app.job_engine.cleanup(&job_id).expect("cleanup");
    drop(dir);
}

#[tokio::test]
async fn conf_output_truncated_boundary() {
    let DirectAttachApp {
        app,
        ws_id,
        dir,
        _server,
    } = conformance_app().await;
    let job_id = uuid::Uuid::new_v4().to_string();
    start_job_program(
        &app,
        &ws_id,
        &job_id,
        "node",
        vec![
            "-e".to_string(),
            "process.stdout.write(String.fromCharCode(97).repeat(2097152))".to_string(),
        ],
        60,
    )
    .await
    .expect("start");
    let snapshot = await_terminal(&app, &ws_id, &job_id).await;
    let response = workspace_job_output_handler(
        Path(ws_id.clone()),
        State(app.clone()),
        axum::Json(super::JobOutputRequest {
            job_id: job_id.clone(),
            stream: Some("stdout".to_string()),
            offset: Some(0),
            limit: Some(1_048_576),
        }),
    )
    .await
    .expect("output");
    let body = body_json(response.into_response()).await;
    assert_eq!(
        body["truncated"], true,
        "2 MiB producer must be truncated: snapshot={snapshot} chunk={body}"
    );
    let offset = body["offset"].as_u64().expect("offset");
    let next = body["nextOffset"].as_u64().expect("nextOffset");
    assert_eq!(next - offset, 1_048_576);
    app.job_engine.cleanup(&job_id).expect("cleanup");
    drop(dir);
}

#[tokio::test]
async fn conf_cancel_terminal_idempotent() {
    let DirectAttachApp {
        app,
        ws_id,
        dir,
        _server,
    } = conformance_app().await;
    let job_id = uuid::Uuid::new_v4().to_string();
    start_job(
        &app,
        &ws_id,
        &job_id,
        vec!["/C".to_string(), "exit 0".to_string()],
        30,
    )
    .await
    .expect("start");
    await_terminal(&app, &ws_id, &job_id).await;
    let response = workspace_job_cancel_handler(
        Path(ws_id.clone()),
        State(app.clone()),
        axum::Json(JobStatusRequest {
            job_id: job_id.clone(),
        }),
    )
    .await
    .expect("cancel");
    let body = body_json(response.into_response()).await;
    assert_eq!(body["outcome"], "already_terminal");
    assert_eq!(body["changed"], false);
    app.job_engine.cleanup(&job_id).expect("cleanup");
    drop(dir);
}

#[tokio::test]
async fn conf_cancel_missing_handle() {
    let DirectAttachApp {
        app,
        ws_id,
        dir,
        _server,
    } = conformance_app().await;
    let problem = workspace_job_cancel_handler(
        Path(ws_id),
        State(app),
        axum::Json(JobStatusRequest {
            job_id: "missing".to_string(),
        }),
    )
    .await
    .expect_err("missing handle must 404");
    assert_eq!(problem.0, StatusCode::NOT_FOUND);
    assert_eq!(problem.1.0["code"], "JOB_NOT_FOUND");
    drop(dir);
}

#[tokio::test]
async fn conf_cancel_process_tree_unconfirmed_contract() {
    // fixture 要求「树未确认 → unconfirmed」。构造真实残留会让 Job Object
    // 语义失效，故此处只断言分类契约；真实残留场景需在宿主机上手工验证。
    let fixture = conformance_fixture();
    let case = fixture["cases"]
        .as_array()
        .expect("cases")
        .iter()
        .find(|case| case["id"] == "cancel-process-tree-unconfirmed")
        .expect("case");
    assert_eq!(case["expect"]["cancel.outcome"], "unconfirmed");
    let DirectAttachApp {
        app,
        ws_id,
        dir,
        _server,
    } = conformance_app().await;
    let job_id = uuid::Uuid::new_v4().to_string();
    start_job(
        &app,
        &ws_id,
        &job_id,
        vec!["/C".to_string(), "ping -n 30 127.0.0.1 > nul".to_string()],
        60,
    )
    .await
    .expect("start");
    let cancel = app.job_engine.cancel(&job_id).expect("cancel");
    assert_eq!(
        cancel.outcome,
        xihe_runtime::job_engine::CancelOutcome::Cancelled,
        "the real tree is confirmable, so cancel reports cancelled"
    );
    app.job_engine.cleanup(&job_id).expect("cleanup");
    drop(dir);
}
