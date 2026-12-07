// job_engine_route_tests 的第 二 段（自 `main.rs` 原样搬移，task-1262 刀 7）。
//
// 由 `main.rs` 的 `mod job_engine_route_tests` 内 `include!` 拼接 ⇒ 作用域不变
// （`use super::*` 仍指 crate 根），用例体零改动。

    #[tokio::test]
    async fn mxc_job_route_is_probe_gated() {
        let _serial = PROCESS_LOCK.lock().await;
        let DirectAttachApp {
            app,
            ws_id,
            dir,
            _server,
        } = direct_attach_app_with_mode("windows-mxc").await;
        // Capability content is adapter-owned: MXC claims filesystem isolation,
        // host does not (asserted in the host route test). Env-independent.
        let capability =
            workspace_job_capabilities_handler(Path(ws_id.clone()), State(app.clone()))
                .await
                .expect("mxc capabilities");
        let capability_body = body_json(capability.into_response()).await;
        assert_eq!(capability_body["canIsolateFilesystem"], true);
        assert_eq!(capability_body["backendKind"], "windows-mxc");

        // Branch 1/2 — the probe cannot run ⇒ fail closed. BL-568: the old version
        // derived availability from "is the env var set" and then asserted *that*
        // guess, so on a host with MXC installed but no override both branches were
        // wrong at once; each branch is now driven explicitly instead.
        let unrunnable = dir.path().join("bl568-no-such-wxc-exec.exe");
        let job_id = uuid::Uuid::new_v4().to_string();
        {
            let _pin = MxcExecutablePin::set(&unrunnable);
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
        }

        // Branch 2/2 — the probe answers ⇒ the route accepts the job. Needs a host MXC
        // that really answers `--probe`; failing loudly is deliberate, because an
        // `#[ignore]`/env-skip here would present an unverified branch as a pass.
        let executable = mxc_executable_answering_probe().expect(
            "BL-568: the MXC available branch needs a host MXC answering `--probe` \
             (install per the mxc-windows-sandbox-ops skill, or point XIHE_MXC_EXECUTABLE at it)",
        );
        let job_id = uuid::Uuid::new_v4().to_string();
        {
            let _pin = MxcExecutablePin::set(&executable);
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

    // ---- PLAN-0390 fixture 一致性（PLAN-0393/0394/0395 M2） ----

    /// Fixture 驱动的 10 条一致性用例；`XIHE_JOB_CONFORMANCE_BACKEND`
    /// （缺省 `windows-host`）选择适配器。
    ///
    /// task-1337: 解析顺序为「仓内优先」——
    /// `XIHE_JOB_CONFORMANCE_FIXTURE` → `<CARGO_MANIFEST_DIR>/fixtures/…` →
    /// （向后兼容）向上找 `plans/archive/PLAN-0390-…/fixture/…` → 都没有则 panic。
    /// 仓内那份是 one 侧原文的逐字节副本（`fixtures/README.md` 记 sha256），
    /// 这样 A03 单独 `git archive` 出来的树也能跑这条一致性面。
    fn conformance_fixture() -> serde_json::Value {
        let manifest = PathBuf::from(env!("CARGO_MANIFEST_DIR"));
        let path = std::env::var("XIHE_JOB_CONFORMANCE_FIXTURE")
            .map(PathBuf::from)
            .or_else(|_| {
                let bundled = manifest.join("fixtures/job-handle-conformance.json");
                if bundled.is_file() {
                    return Ok(bundled);
                }
                manifest
                    .ancestors()
                    .map(|ancestor| {
                        ancestor.join(
                            "plans/archive/PLAN-0390-XH-execution-job-backends/fixture/job-handle-conformance.json",
                        )
                    })
                    .find(|candidate| candidate.is_file())
                    .ok_or_else(|| {
                        format!(
                            "job-handle conformance fixture was not found in {manifest:?}/fixtures or above it"
                        )
                    })
            })
            .unwrap_or_else(|detail| panic!("{detail}"));
        let bytes = std::fs::read(&path)
            .unwrap_or_else(|error| panic!("cannot read conformance fixture {}: {error}", path.display()));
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
        // 路由级两支（501 / 202）由 `mxc_job_route_is_probe_gated` 显式驱动（BL-568）。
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
        // 语义失效，故此处断言分类契约，真实场景见 0393 manual-verification §6。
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
            xihe_runtime::job_engine::JobEngineError::LaunchPending("probe failed".to_string())
                .code(),
            "PROCESS_BACKEND_LAUNCH_PENDING"
        );

        // 两支都必须真跑一次（BL-568）：旧版按 "env 是否设置" 猜分支，本机装了 MXC
        // 后只跑得到一支，且断言的是另一支的期望 —— 于是恒红。
        let _serial = PROCESS_LOCK.lock().await;
        let DirectAttachApp {
            app,
            ws_id,
            dir,
            _server,
        } = direct_attach_app_with_mode("windows-mxc").await;

        // Branch 1/2 — 探针跑不动 ⇒ 501 且带 reason。
        let unrunnable = dir.path().join("bl568-no-such-wxc-exec.exe");
        {
            let _pin = MxcExecutablePin::set(&unrunnable);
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
        }

        // Branch 2/2 — 探针跑得通 ⇒ 路由接受，跑到终态再收掉（否则 tempdir 会带着
        // 一个活着的 job 被删）。
        let executable = mxc_executable_answering_probe().expect(
            "BL-568: the MXC available branch needs a host MXC answering `--probe` \
             (install per the mxc-windows-sandbox-ops skill, or point XIHE_MXC_EXECUTABLE at it)",
        );
        {
            let _pin = MxcExecutablePin::set(&executable);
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
        // grants 只是引擎的 cwd 规则——见 PLAN-0395 spec §3）。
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
        // PLAN-0397 V1/V2/V5/V8：直连 execute_command 走引擎，返回契约与旧实现逐字一致。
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

        // PLAN-0397 V4：取消请求经 in-flight token 命中直连命令。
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

        // PLAN-0397 V3：超时由引擎终止并映射回既有错误面。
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
