#[tokio::test]
async fn conf_cleanup_explicit_result() {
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
    let response = workspace_job_cleanup_handler(
        Path(ws_id),
        State(app),
        axum::Json(JobStatusRequest {
            job_id: job_id.clone(),
        }),
    )
    .await
    .expect("cleanup");
    let body = body_json(response.into_response()).await;
    assert!(
        matches!(body["outcome"].as_str(), Some("completed") | Some("failed")),
        "explicit outcome required: {body}"
    );
    assert!(body["processes"].as_u64().is_some());
    drop(dir);
}

#[tokio::test]
async fn conf_capability_unavailable_has_reason() {
    // 不可用能力必须带原因（adapter 层构造，确定性）。
    let probe = xihe_runtime::process_guard::BackendCapabilitySnapshot::unavailable(
        "windows-mxc",
        "builtin",
        "experimental",
        "windows-mxc",
        "MXC_EXECUTABLE_MISSING",
        None,
    );
    let capability = xihe_runtime::job_mxc_adapter::mxc_capability(&probe);
    assert_eq!(capability["available"], false);
    assert_eq!(capability["unavailableReason"], "MXC_EXECUTABLE_MISSING");
    // fixture 的 error.code 是引擎侧投影；HTTP 面沿用既有的 JOB_* 码。
    assert_eq!(
        xihe_runtime::job_engine::JobEngineError::LaunchPending("probe failed".to_string()).code(),
        "PROCESS_BACKEND_LAUNCH_PENDING"
    );

    // 两支都必须真跑一次：按 "env 是否设置" 猜分支时，本机装了 MXC 后只跑得到
    // 一支，且断言的是另一支的期望 —— 于是恒红。
    let DirectAttachApp {
        app,
        ws_id,
        dir,
        _server,
    } = direct_attach_app_with_mode("windows-mxc").await;

    let sdk_available = xihe_runtime::mxc_sdk::probe_backend(
        xihe_runtime::job_engine::MxcContainment::ProcessContainer,
    )
    .is_ok();
    if !sdk_available {
        let problem = start_job(
            &app,
            &ws_id,
            &uuid::Uuid::new_v4().to_string(),
            vec!["/C".to_string(), "exit 0".to_string()],
            30,
        )
        .await
        .expect_err("must fail closed without MXC");
        assert_eq!(problem.1["code"], "JOB_BACKEND_LAUNCH_PENDING");
        assert!(
            !problem.1["detail"].as_str().unwrap_or_default().is_empty(),
            "fail-closed must explain why: {problem:?}"
        );
        drop(dir);
        return;
    }

    // The SDK probe answers ⇒ 路由接受，跑到终态再收掉。
    {
        let job_id = uuid::Uuid::new_v4().to_string();
        let (status, _) = start_job(
            &app,
            &ws_id,
            &job_id,
            vec!["/C".to_string(), "exit 0".to_string()],
            30,
        )
        .await
        .expect("mxc job start");
        assert_eq!(status, StatusCode::ACCEPTED);
        await_terminal(&app, &ws_id, &job_id).await;
    }
    drop(dir);
}

#[tokio::test]
async fn host_job_honors_env_and_readonly_cwd() {
    // 边界矩阵：env 生效；cwd 落在只读 grant 内也允许（Host 无写保护，
    // grants 只是引擎的 cwd 规则）。
    let DirectAttachApp {
        app,
        ws_id,
        dir,
        _server,
    } = direct_attach_app_with_mode("windows-host").await;
    let job_id = uuid::Uuid::new_v4().to_string();
    let mut env = std::collections::BTreeMap::new();
    env.insert("XIHE_IT_MARKER".to_string(), "boundary-42".to_string());
    let (status, _) = workspace_job_start_handler(
        Path(ws_id.clone()),
        State(app.clone()),
        axum::Json(JobStartRequest {
            job_id: job_id.clone(),
            command: "node".to_string(),
            args: vec![
                "-e".to_string(),
                "process.stdout.write(process.env.XIHE_IT_MARKER || 'missing')".to_string(),
            ],
            timeout_secs: 30,
            cwd: Some(dir.path().to_string_lossy().into_owned()),
            env: Some(env),
            env_allowlist: vec!["XIHE_IT_MARKER".to_string()],
            root_grants: None,
            working_root_id: Some(ws_id.clone()),
        }),
    )
    .await
    .expect("start");
    assert_eq!(status, StatusCode::ACCEPTED);
    await_terminal(&app, &ws_id, &job_id).await;
    let response = workspace_job_output_handler(
        Path(ws_id.clone()),
        State(app.clone()),
        axum::Json(super::JobOutputRequest {
            job_id: job_id.clone(),
            stream: Some("stdout".to_string()),
            offset: Some(0),
            limit: None,
        }),
    )
    .await
    .expect("output");
    let body = body_json(response.into_response()).await;
    assert!(
        body["data"]
            .as_str()
            .unwrap_or_default()
            .contains("boundary-42"),
        "env must reach the job: {body}"
    );
    app.job_engine.cleanup(&job_id).expect("cleanup");
    drop(dir);
}

#[tokio::test]
async fn oneshot_command_runs_through_the_engine_with_the_same_contract() {
    // 直连 execute_command 走引擎，返回契约与容器路径保持同一形状。
    let DirectAttachApp {
        app,
        ws_id,
        dir,
        _server,
    } = direct_attach_app_with_mode("windows-host").await;
    let result = app
        .router
        .execute_command(
            &ws_id,
            "cmd",
            vec!["/C".to_string(), "echo oneshot-engine & exit 3".to_string()],
            Some(30),
            None,
        )
        .await;
    let value = result.expect("one-shot command");
    assert_eq!(value["exit_code"], 3, "{value}");
    assert_eq!(value["success"], false);
    assert!(
        value["stdout"]
            .as_str()
            .unwrap_or_default()
            .contains("oneshot-engine"),
        "{value}"
    );
    assert_eq!(value["stdout_truncated"], false);
    assert_eq!(value["stderr_truncated"], false);
    // 跑完即回收：不留下任何 job 目录，也不残留活跃句柄。
    assert_eq!(app.job_engine.active_count(), 0);
    let out = app.job_engine.output_root();
    let leftovers = std::fs::read_dir(out)
        .map(|entries| entries.flatten().count())
        .unwrap_or(0);
    assert_eq!(leftovers, 0, "one-shot jobs must be reclaimed immediately");

    // 取消请求经 in-flight token 命中直连命令。
    let registrations = app.router.in_flight();
    let tool_call_id = "oneshot-cancel-call".to_string();
    let signal_tool_call = tool_call_id.clone();
    let signal_ws = ws_id.clone();
    let canceller = tokio::spawn(async move {
        for _ in 0..200 {
            tokio::time::sleep(std::time::Duration::from_millis(10)).await;
            if registrations
                .request_termination(&signal_ws, &signal_tool_call)
                .is_some()
            {
                break;
            }
        }
    });
    let cancelled = app
        .router
        .execute_op(
            &ws_id,
            "execute_command",
            serde_json::json!({
                "command": "cmd",
                "args": ["/C", "ping -n 30 127.0.0.1 > nul"],
                "toolCallId": tool_call_id,
            }),
        )
        .await;
    let _ = canceller.await;
    assert!(
        matches!(
            cancelled,
            Err(xihe_runtime::error::RuntimeError::Cancelled {
                confirmed: true,
                ..
            })
        ),
        "expected a confirmed cancel, got {cancelled:?}"
    );
    assert_eq!(app.job_engine.active_count(), 0);

    // 超时由引擎终止并映射回既有错误面。
    let timeout = app
        .router
        .execute_command(
            &ws_id,
            "cmd",
            vec!["/C".to_string(), "ping -n 30 127.0.0.1 > nul".to_string()],
            Some(1),
            None,
        )
        .await;
    assert!(
        matches!(
            timeout,
            Err(xihe_runtime::error::RuntimeError::ProcessTimeout { .. })
        ),
        "expected ProcessTimeout, got {timeout:?}"
    );
    assert_eq!(app.job_engine.active_count(), 0);

    drop(dir);
}

#[tokio::test]
async fn conf_no_transport_detail_leak() {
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
        vec!["/C".to_string(), "ping -n 5 127.0.0.1 > nul".to_string()],
        30,
    )
    .await
    .expect("start");
    let response = workspace_job_status_handler(
        Path(ws_id.clone()),
        State(app.clone()),
        axum::Json(JobStatusRequest {
            job_id: job_id.clone(),
        }),
    )
    .await
    .expect("status");
    let body = body_json(response.into_response()).await;
    let object = body.as_object().expect("object");
    for forbidden in [
        "containerPath",
        "containerIp",
        "networkMode",
        "sandboxUrl",
        "policyPath",
        "wrapperPid",
        "containerId",
        "pid",
    ] {
        assert!(
            !object.contains_key(forbidden),
            "status leaked {forbidden}: {body}"
        );
    }
    app.job_engine.cancel(&job_id).expect("cancel");
    app.job_engine.cleanup(&job_id).expect("cleanup");
    drop(dir);
}
