/// The field is optional on the wire.
#[test]
fn test_file_tool_requests_still_parse_without_root_id() {
    let parsed: ListDirectoryRequest = serde_json::from_value(serde_json::json!({"path": "p"}))
        .expect("a legacy caller sends no rootId and must keep working");
    assert!(parsed.root_id.is_none());
    let parsed: ReadFileRangeRequest =
        serde_json::from_value(serde_json::json!({"path": "p", "offset": null, "limit": null}))
            .expect("legacy ranged read");
    assert!(parsed.root_id.is_none());
}

/// Behavioral coverage for the remaining rootId-aware tools. Each asserts the
/// ROOT-SELECTION effect (root B content, never the primary root), so a future
/// edit that drops the rootId branch in that specific tool turns that tool's
/// own test red.
#[tokio::test]
async fn test_mcp_get_file_info_known_second_root_reads_that_root() {
    let primary = tempfile::tempdir().expect("primary root");
    let second = tempfile::tempdir().expect("second root");
    std::fs::write(primary.path().join("only-primary.txt"), "p").unwrap();
    std::fs::write(second.path().join("only-second.txt"), "s").unwrap();
    let rooted = rooted_app(
        &primary.path().to_string_lossy(),
        Some(&second.path().to_string_lossy()),
    )
    .await;
    let tool = XiheRuntime::new(
        &rooted.ws_id,
        "",
        SecurityProfile::Strict,
        rooted.app.router.clone(),
    );
    let info = tool
        .get_file_info(Parameters(GetFileInfoRequest {
            path: "only-second.txt".into(),
            root_id: Some("root-b".into()),
        }))
        .await
        .expect("root-b stat must succeed");
    assert_eq!(info.0.name, "only-second.txt");
    assert!(!info.0.is_dir);
}

#[tokio::test]
async fn test_mcp_glob_known_second_root_matches_that_root() {
    let primary = tempfile::tempdir().expect("primary root");
    let second = tempfile::tempdir().expect("second root");
    std::fs::write(primary.path().join("alpha-primary.md"), "p").unwrap();
    std::fs::write(second.path().join("beta-second.md"), "s").unwrap();
    let rooted = rooted_app(
        &primary.path().to_string_lossy(),
        Some(&second.path().to_string_lossy()),
    )
    .await;
    let tool = XiheRuntime::new(
        &rooted.ws_id,
        "",
        SecurityProfile::Strict,
        rooted.app.router.clone(),
    );
    let results = tool
        .glob(Parameters(GlobRequest {
            pattern: "**/*.md".into(),
            path: ".".into(),
            root_id: Some("root-b".into()),
        }))
        .await
        .expect("root-b glob must succeed");
    let joined = results.0.matches.join(",");
    assert!(
        joined.contains("beta-second.md"),
        "root-b glob must see root B: {joined}"
    );
    assert!(
        !joined.contains("alpha-primary.md"),
        "root-b glob must not be served from the primary root: {joined}"
    );
}

#[tokio::test]
async fn test_mcp_grep_known_second_root_searches_that_root() {
    let primary = tempfile::tempdir().expect("primary root");
    let second = tempfile::tempdir().expect("second root");
    std::fs::write(primary.path().join("p.txt"), "needle-in-primary").unwrap();
    std::fs::write(second.path().join("s.txt"), "needle-in-second").unwrap();
    let rooted = rooted_app(
        &primary.path().to_string_lossy(),
        Some(&second.path().to_string_lossy()),
    )
    .await;
    let tool = XiheRuntime::new(
        &rooted.ws_id,
        "",
        SecurityProfile::Strict,
        rooted.app.router.clone(),
    );
    let results = tool
        .grep(Parameters(GrepRequest {
            pattern: "needle-in-second".into(),
            path: ".".into(),
            root_id: Some("root-b".into()),
        }))
        .await
        .expect("root-b grep must succeed");
    assert!(
        results
            .0
            .matches
            .iter()
            .any(|m| m.content.contains("needle-in-second")),
        "root-b grep must search root B: {:?}",
        results.0.matches
    );
}

#[tokio::test]
async fn test_mcp_read_file_range_known_second_root_reads_that_root() {
    let primary = tempfile::tempdir().expect("primary root");
    let second = tempfile::tempdir().expect("second root");
    std::fs::write(primary.path().join("ranged.txt"), "primary-line\n").unwrap();
    std::fs::write(second.path().join("ranged.txt"), "second-line\n").unwrap();
    let rooted = rooted_app(
        &primary.path().to_string_lossy(),
        Some(&second.path().to_string_lossy()),
    )
    .await;
    let tool = XiheRuntime::new(
        &rooted.ws_id,
        "",
        SecurityProfile::Strict,
        rooted.app.router.clone(),
    );
    let read = tool
        .read_file_range(Parameters(ReadFileRangeRequest {
            path: "ranged.txt".into(),
            offset: None,
            limit: None,
            root_id: Some("root-b".into()),
        }))
        .await
        .expect("root-b ranged read must succeed");
    // read_file_range renders line numbers ("1 | second-line"), so assert on
    // the selected root's CONTENT rather than on the exact wire rendering.
    assert!(
        read.0.content.contains("second-line"),
        "rootId=root-b must read root B for ranged reads too: {:?}",
        read.0.content
    );
    assert!(
        !read.0.content.contains("primary-line"),
        "ranged read must not be served from the primary root: {:?}",
        read.0.content
    );
}

async fn body_json(response: axum::response::Response) -> serde_json::Value {
    let bytes = axum::body::to_bytes(response.into_body(), usize::MAX)
        .await
        .expect("read body");
    serde_json::from_slice(&bytes).expect("json body")
}

#[test]
fn snapshot_projection_keeps_cp_keys_and_hides_transport_details() {
    let snapshot = xihe_runtime::job_engine::JobSnapshot {
        status: JobStatus::TimedOut,
        exit_code: Some(1),
        started_at: Some("2026-09-21T10:00:00.000Z".to_string()),
        finished_at: Some("2026-09-21T10:01:00.000Z".to_string()),
        stdout_bytes: 12,
        stderr_bytes: 3,
        truncated: true,
        cleanup_status: "not_started".to_string(),
    };
    let projected = job_snapshot_projection("job-1", &snapshot);
    assert_eq!(projected["jobId"], "job-1");
    assert_eq!(projected["status"], "timeout", "timed_out folds to timeout");
    assert_eq!(projected["exitCode"], 1);
    assert_eq!(projected["createdAt"], projected["startedAt"]);
    assert_eq!(projected["truncated"], true);
    assert_eq!(projected["cleanupStatus"], "not_started");
    for forbidden in [
        "pid",
        "wrapperPid",
        "policyPath",
        "mxcTier",
        "policyArtifact",
    ] {
        assert!(
            projected.get(forbidden).is_none(),
            "projection leaked {forbidden}"
        );
    }
}

#[test]
fn output_and_problem_projection_shapes() {
    let chunk = xihe_runtime::job_engine::OutputChunk {
        stream: "stdout".to_string(),
        offset: 0,
        next_offset: 4,
        size_bytes: 4,
        truncated: false,
        data: "data".to_string(),
    };
    let projected = job_output_projection(&chunk);
    assert_eq!(projected["available"], true);
    assert_eq!(projected["nextOffset"], 4);
    assert_eq!(projected["data"], "data");

    let (status, _) = job_engine_problem(xihe_runtime::job_engine::JobEngineError::NotFound);
    assert_eq!(status, StatusCode::NOT_FOUND);
    let (status, _) = job_engine_problem(xihe_runtime::job_engine::JobEngineError::InvalidPath(
        "outside grants".to_string(),
    ));
    assert_eq!(status, StatusCode::BAD_GATEWAY);
}

#[tokio::test]
async fn direct_attach_job_routes_use_the_engine_end_to_end() {
    let DirectAttachApp {
        app,
        ws_id,
        dir,
        _server,
    } = direct_attach_app().await;
    let job_id = uuid::Uuid::new_v4().to_string();

    let started = workspace_job_start_handler(
        Path(ws_id.clone()),
        State(app.clone()),
        axum::Json(JobStartRequest {
            job_id: job_id.clone(),
            command: "cmd".to_string(),
            args: vec!["/C".to_string(), "echo engine-route & exit 0".to_string()],
            timeout_secs: 30,
            cwd: None,
            env: None,
            env_allowlist: Vec::new(),
            root_grants: None,
            working_root_id: Some(ws_id.clone()),
        }),
    )
    .await
    .expect("start job");
    assert_eq!(started.0, StatusCode::ACCEPTED);
    let start_body = body_json(started.1.into_response()).await;
    assert_eq!(start_body["jobId"], job_id);
    assert_eq!(start_body["runtimeJobId"], job_id);
    assert_eq!(start_body["bootId"], "test-boot");

    // Idempotent re-start must not spawn a second process.
    let again = workspace_job_start_handler(
        Path(ws_id.clone()),
        State(app.clone()),
        axum::Json(JobStartRequest {
            job_id: job_id.clone(),
            command: "cmd".to_string(),
            args: vec!["/C".to_string(), "exit 0".to_string()],
            timeout_secs: 30,
            cwd: None,
            env: None,
            env_allowlist: Vec::new(),
            root_grants: None,
            working_root_id: Some(ws_id.clone()),
        }),
    )
    .await
    .expect("re-start job");
    assert_eq!(again.0, StatusCode::ACCEPTED);

    // Poll status until terminal; the wire status must be a CP-recognised
    // literal (succeeded/cancelled/timeout/orphaned).
    let mut status = String::new();
    for _ in 0..200 {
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
        status = body["status"].as_str().unwrap_or_default().to_string();
        if matches!(
            status.as_str(),
            "succeeded" | "failed" | "cancelled" | "timeout"
        ) {
            break;
        }
        tokio::time::sleep(std::time::Duration::from_millis(25)).await;
    }
    assert_eq!(status, "succeeded");

    let output = workspace_job_output_handler(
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
    let output_body = body_json(output.into_response()).await;
    assert_eq!(output_body["available"], true);
    assert!(
        output_body["data"]
            .as_str()
            .unwrap_or_default()
            .contains("engine-route"),
        "captured stdout: {output_body}"
    );

    let cancelled = workspace_job_cancel_handler(
        Path(ws_id.clone()),
        State(app.clone()),
        axum::Json(JobStatusRequest {
            job_id: job_id.clone(),
        }),
    )
    .await
    .expect("cancel");
    let cancel_body = body_json(cancelled.into_response()).await;
    assert_eq!(cancel_body["outcome"], "already_terminal");
    assert_eq!(cancel_body["changed"], false);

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
            .output_root()
            .join(job_id.replace(['/', '\\', ':'], "_"))
            .exists()
    );

    let missing = workspace_job_status_handler(
        Path(ws_id),
        State(app),
        axum::Json(JobStatusRequest {
            job_id: "missing".to_string(),
        }),
    )
    .await
    .expect_err("missing job must 404");
    assert_eq!(missing.0, StatusCode::NOT_FOUND);
    drop(dir);
}

#[tokio::test]
async fn run_scoped_job_requires_a_frozen_working_root() {
    let DirectAttachApp {
        app,
        ws_id,
        dir: _dir,
        _server,
    } = direct_attach_app().await;

    let error = workspace_job_start_handler(
        Path(ws_id.clone()),
        State(app),
        axum::Json(JobStartRequest {
            job_id: uuid::Uuid::new_v4().to_string(),
            command: "cmd".to_string(),
            args: vec!["/C".to_string(), "exit 0".to_string()],
            timeout_secs: 30,
            cwd: None,
            env: None,
            env_allowlist: Vec::new(),
            root_grants: Some(vec![RootGrant {
                root_id: ws_id.clone(),
                access: RootAccess::Write,
            }]),
            working_root_id: None,
        }),
    )
    .await
    .expect_err("a run-scoped job without a working root must fail closed");

    assert_eq!(error.0, StatusCode::BAD_REQUEST);
    let body = &error.1.0;
    let code = body["code"].as_str().unwrap_or_default();
    let detail = body["detail"].as_str().unwrap_or_default();
    assert!(
        code == "ROOT_ID_REQUIRED" || detail.contains("ROOT_ID_REQUIRED"),
        "missing working root must be explicit: {body}"
    );
}

#[tokio::test]
async fn run_scoped_job_executes_with_a_frozen_working_root() {
    let DirectAttachApp {
        app,
        ws_id,
        dir: _dir,
        _server,
    } = direct_attach_app().await;
    let job_id = uuid::Uuid::new_v4().to_string();

    let started = workspace_job_start_handler(
        Path(ws_id.clone()),
        State(app.clone()),
        axum::Json(JobStartRequest {
            job_id: job_id.clone(),
            command: "cmd".to_string(),
            args: vec![
                "/C".to_string(),
                "echo run-scoped-root & exit 0".to_string(),
            ],
            timeout_secs: 30,
            cwd: None,
            env: None,
            env_allowlist: Vec::new(),
            root_grants: Some(vec![RootGrant {
                root_id: ws_id.clone(),
                access: RootAccess::Write,
            }]),
            working_root_id: Some(ws_id.clone()),
        }),
    )
    .await
    .expect("run-scoped job with a frozen working root must start");
    assert_eq!(started.0, StatusCode::ACCEPTED);

    let mut status = String::new();
    for _ in 0..200 {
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
        status = body["status"].as_str().unwrap_or_default().to_string();
        if matches!(
            status.as_str(),
            "succeeded" | "failed" | "cancelled" | "timeout"
        ) {
            break;
        }
        tokio::time::sleep(std::time::Duration::from_millis(25)).await;
    }
    assert_eq!(status, "succeeded");
}
