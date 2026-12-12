// job_engine_route_tests, second segment: spliced with `include!` inside the
// `mod job_engine_route_tests` block, so the scope is unchanged and `use super::*`
// still resolves to the crate root.

#[tokio::test]
async fn mxc_job_route_is_probe_gated() {
    let DirectAttachApp {
        app,
        ws_id,
        dir,
        _server,
    } = direct_attach_app_with_mode("windows-mxc").await;
    // Capability content is adapter-owned: MXC claims filesystem isolation,
    // host does not (asserted in the host route test). Env-independent.
    let capability = workspace_job_capabilities_handler(Path(ws_id.clone()), State(app.clone()))
        .await
        .expect("mxc capabilities");
    let capability_body = body_json(capability.into_response()).await;
    assert_eq!(capability_body["canIsolateFilesystem"], true);
    assert_eq!(capability_body["backendKind"], "windows-mxc");

    // Production capability is the compiled mxc-sdk probe, not
    // `XIHE_MXC_EXECUTABLE`. Assert the branch the real probe selected on this
    // host instead of pinning an exe the product never consults.
    let sdk_available = xihe_runtime::mxc_sdk::probe_backend(
        xihe_runtime::job_engine::MxcContainment::ProcessContainer,
    )
    .is_ok();
    if !sdk_available {
        let job_id = uuid::Uuid::new_v4().to_string();
        let problem = start_job(
            &app,
            &ws_id,
            &job_id,
            vec!["/C".to_string(), "exit 0".to_string()],
            30,
        )
        .await
        .expect_err("MXC must fail closed when the probe cannot run");
        assert_eq!(problem.0, StatusCode::NOT_IMPLEMENTED);
        assert_eq!(problem.1["code"], "JOB_BACKEND_LAUNCH_PENDING");
        assert!(
            !problem.1["detail"].as_str().unwrap_or_default().is_empty(),
            "fail-closed must explain why: {problem:?}"
        );
        assert!(
            !app.job_engine.output_dir(&job_id).exists(),
            "no artifact may be written when the probe fails"
        );
        drop(dir);
        return;
    }

    // The SDK probe answers ⇒ the route accepts the job and it reaches a
    // terminal state.
    let job_id = uuid::Uuid::new_v4().to_string();
    {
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
        let terminal = await_terminal(&app, &ws_id, &job_id).await;
        assert!(
            matches!(
                terminal["status"].as_str().unwrap_or_default(),
                "succeeded" | "failed" | "cancelled" | "timeout"
            ),
            "MXC job must reach a terminal state: {terminal}"
        );
        let cleanup = workspace_job_cleanup_handler(
            Path(ws_id.clone()),
            State(app.clone()),
            axum::Json(JobStatusRequest {
                job_id: job_id.clone(),
            }),
        )
        .await
        .expect("cleanup");
        let cleanup_body = body_json(cleanup.into_response()).await;
        assert_eq!(cleanup_body["outcome"], "completed");
        assert!(
            !app.job_engine
                .output_dir(&job_id)
                .join("policy.json")
                .exists(),
            "policy artifact must be reclaimed with the job output"
        );
    }
    drop(dir);
}

#[tokio::test]
async fn job_capabilities_route_reports_engine_capability() {
    let DirectAttachApp {
        app,
        ws_id,
        dir,
        _server,
    } = direct_attach_app().await;
    let response = workspace_job_capabilities_handler(Path(ws_id), State(app))
        .await
        .expect("capabilities");
    let body = body_json(response.into_response()).await;
    assert_eq!(body["backendKind"], "windows-host");
    assert_eq!(body["canCancel"], true);
    assert_eq!(body["canStreamOutput"], true);
    assert_eq!(body["canIsolateFilesystem"], false);
    assert!(body["available"].is_boolean());
    assert!(body.get("unavailableReason").is_some());
    assert!(body.get("reason").is_some(), "legacy probe key kept");
    drop(dir);
}

// Job conformance fixture: one shared case set across adapters.

/// Fixture 驱动的 10 条一致性用例；`XIHE_JOB_CONFORMANCE_BACKEND`
/// （缺省 `windows-host`）选择适配器。
///
/// 解析顺序为「仓内优先」——
/// `XIHE_JOB_CONFORMANCE_FIXTURE` → `<CARGO_MANIFEST_DIR>/fixtures/…` → 都没有则 panic。
/// 仓内那份是共享原文的逐字节副本（`fixtures/README.md` 记 sha256），
/// 这样单独 `git archive` 出来的树也能跑这条一致性面。
fn conformance_fixture() -> serde_json::Value {
    let manifest = PathBuf::from(env!("CARGO_MANIFEST_DIR"));
    let path = std::env::var("XIHE_JOB_CONFORMANCE_FIXTURE")
        .map(PathBuf::from)
        .or_else(|_| {
            let bundled = manifest.join("fixtures/job-handle-conformance.json");
            if bundled.is_file() {
                Ok(bundled)
            } else {
                Err(format!(
                    "job-handle conformance fixture was not found in {manifest:?}/fixtures"
                ))
            }
        })
        .unwrap_or_else(|detail| panic!("{detail}"));
    let bytes = std::fs::read(&path).unwrap_or_else(|error| {
        panic!(
            "cannot read conformance fixture {}: {error}",
            path.display()
        )
    });
    serde_json::from_slice(&bytes).expect("fixture json")
}

fn conformance_backend() -> String {
    std::env::var("XIHE_JOB_CONFORMANCE_BACKEND").unwrap_or_else(|_| "windows-host".to_string())
}

async fn conformance_app() -> DirectAttachApp {
    direct_attach_app_with_mode(&conformance_backend()).await
}

async fn start_job(
    app: &Arc<AppState>,
    ws_id: &str,
    job_id: &str,
    args: Vec<String>,
    timeout_secs: u64,
) -> Result<(StatusCode, serde_json::Value), (StatusCode, serde_json::Value)> {
    start_job_program(app, ws_id, job_id, "cmd", args, timeout_secs).await
}

async fn start_job_program(
    app: &Arc<AppState>,
    ws_id: &str,
    job_id: &str,
    program: &str,
    args: Vec<String>,
    timeout_secs: u64,
) -> Result<(StatusCode, serde_json::Value), (StatusCode, serde_json::Value)> {
    match workspace_job_start_handler(
        Path(ws_id.to_string()),
        State(app.clone()),
        axum::Json(JobStartRequest {
            job_id: job_id.to_string(),
            command: program.to_string(),
            args,
            timeout_secs,
            cwd: None,
            env: None,
            env_allowlist: Vec::new(),
            root_grants: None,
            working_root_id: Some(ws_id.to_string()),
        }),
    )
    .await
    {
        Ok((status, body)) => Ok((status, body_json(body.into_response()).await)),
        Err(problem) => Err((problem.0, problem.1.0)),
    }
}

async fn await_terminal(app: &Arc<AppState>, ws_id: &str, job_id: &str) -> serde_json::Value {
    for _ in 0..400 {
        let response = workspace_job_status_handler(
            Path(ws_id.to_string()),
            State(app.clone()),
            axum::Json(JobStatusRequest {
                job_id: job_id.to_string(),
            }),
        )
        .await
        .expect("status");
        let body = body_json(response.into_response()).await;
        if matches!(
            body["status"].as_str().unwrap_or_default(),
            "succeeded" | "failed" | "cancelled" | "timeout"
        ) {
            return body;
        }
        tokio::time::sleep(std::time::Duration::from_millis(25)).await;
    }
    panic!("job {job_id} never reached a terminal state");
}
