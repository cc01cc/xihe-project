//! Runtime 启动序列（自 `main.rs` 原样搬移，task-1262 刀 9）。
//!
//! `main()` 只保留参数解析、dotenv 加载与 tokio runtime 构建；
//! 监听、状态装配、后台任务与优雅停机都在本模块。函数体零改动。

use crate::*;

pub(crate) async fn run() -> anyhow::Result<()> {
    // CP configuration is optional at startup. Keep readiness independent from CP and
    // refresh the optional config client after the HTTP listener is available.
    let log_dir = std::env::var("XIHE_LOG_DIR").unwrap_or_else(|_| "logs".to_string());
    let log_level = std::env::var("XIHE_LOG_LEVEL").ok();
    let runtime_log_level = std::env::var("XIHE_LOG_LEVEL_RUNTIME").ok();
    let runtime_log_filter = std::env::var("XIHE_RUNTIME_LOG_FILTER").ok();
    let log_path = PathBuf::from(&log_dir).join("runtime.log");
    if let Some(parent) = log_path.parent() {
        std::fs::create_dir_all(parent).ok();
    }
    let file_appender = tracing_appender::rolling::daily(log_dir, "runtime.log");
    let (non_blocking_file, _guard) = tracing_appender::non_blocking(file_appender);

    tracing_subscriber::registry()
        .with(resolve_runtime_log_filter_with(
            runtime_log_filter.as_deref(),
            runtime_log_level.as_deref(),
            log_level.as_deref(),
        ))
        .with(
            tracing_subscriber::fmt::layer()
                .with_writer(|| xihe_runtime::log_redact::RedactingWriter::new(std::io::stdout())),
        )
        .with(
            tracing_subscriber::fmt::layer()
                .with_writer(xihe_runtime::log_redact::RedactingMakeWriter::new(
                    non_blocking_file,
                ))
                .with_ansi(false)
                .json(),
        )
        .init();

    let runtime_host = std::env::var("XIHE_RUNTIME_HOST").unwrap_or_else(|_| "0.0.0.0".to_string());
    let runtime_port = std::env::var("XIHE_RUNTIME_PORT")
        .ok()
        .and_then(|value| value.parse::<u16>().ok())
        .unwrap_or(12633);
    let bind_addr = format!("{runtime_host}:{runtime_port}");

    let registry = Arc::new(WorkspaceRegistry::new());
    let manager = Arc::new(Mutex::new(WorkspaceManager::new()));
    let lifecycle = Arc::new(xihe_runtime::lifecycle::Lifecycle::new(
        registry.clone(),
        Arc::new(xihe_runtime::lifecycle::WorkspaceOperationLock::new()),
    ));
    let workspace_ensurer = Arc::new(WorkspaceEnsurer::from_env(
        lifecycle.clone(),
        manager.clone(),
    ));
    let router = Arc::new(WorkspaceExecutionRouter::new(
        workspace_ensurer.clone(),
        manager.clone(),
        registry.clone(),
        Arc::new(xihe_runtime::job_engine::JobEngine::new(
            "test-boot",
            std::env::temp_dir().join("xihe-runtime-router-job-output"),
        )),
    ));
    // PLAN-0347 T1.3: stdio MCP sessions (exec attach directly into the
    // workspace container; no in-container HTTP bridge).
    let mcp_sessions = Arc::new(
        McpSessionManager::new()
            .map_err(|error| anyhow::anyhow!("mcp session manager init failed: {error}"))?,
    );
    // PLAN-0347 T1.1/T1.2: execution seam object (single Docker implementation).
    let sandbox_backend: Arc<dyn SandboxBackend> = Arc::new(DockerBackend::new(
        workspace_ensurer.clone(),
        manager.clone(),
        router.clone(),
    ));
    // M2-3.1: device_id persistence (grill A random UUID file)
    let state_dir = device::resolve_state_dir();
    let device_id = match device::ensure_device_id(&state_dir).await {
        Ok(id) => id,
        Err(e) => {
            tracing::warn!(
                "device_id init failed (state_dir={:?}): {}, using ephemeral",
                state_dir,
                e
            );
            uuid::Uuid::new_v4().to_string()
        }
    };

    // A previous Runtime process may have exited before its graceful shutdown
    // handler ran. Remove only stale workspace containers owned by this run (or
    // unlabelled dev containers when no isolated E2E run is active); never touch
    // another isolated E2E run's containers.
    {
        let mut manager = manager.lock().await;
        if let Err(error) = manager.cleanup_orphans().await {
            tracing::warn!("runtime orphan cleanup failed: {}", error);
        }
    }

    let readiness = Arc::new(AtomicBool::new(true));
    // PLAN-0393: job output lives under the Runtime state dir; a previous
    // process's directories are unreachable (handles are not persisted), so
    // they are reaped on startup.
    let job_boot_id = uuid::Uuid::new_v4().to_string();
    let job_engine = Arc::new(xihe_runtime::job_engine::JobEngine::new(
        job_boot_id.clone(),
        device::resolve_state_dir().join("job-output"),
    ));
    let orphan_job_dirs = job_engine.reap_orphan_output_dirs();
    if orphan_job_dirs > 0 {
        tracing::info!(
            dirs = orphan_job_dirs,
            "PLAN-0393: reclaimed orphan job output directories"
        );
    }
    let checkpoint_host_root = runtime_checkpoint_host_root();
    let (checkpoint_storage, checkpoint_store_path) =
        runtime_checkpoint_storage(&checkpoint_host_root)?;
    let checkpoint_gc_enabled = runtime_checkpoint_gc_enabled()?;
    let checkpoint_service = CheckpointService::new(checkpoint_host_root)
        .with_nested_repo_policy(runtime_checkpoint_nested_repo_policy())
        .with_checkpoint_storage(checkpoint_storage, checkpoint_store_path)?
        .with_gc_enabled(checkpoint_gc_enabled);
    if checkpoint_storage == CheckpointStorageMode::Self_ {
        checkpoint_service
            .validate_self_startup()
            .map_err(anyhow::Error::msg)?;
    }
    let lease_revocations = Arc::new(
        xihe_runtime::run_lease::RevocationStore::from_state_dir(&state_dir)
            .map_err(|error| anyhow::anyhow!("run-lease revocation store: {error}"))?,
    );
    let app_state = Arc::new(AppState {
        registry: registry.clone(),
        manager: manager.clone(),
        device_id: device_id.clone(),
        boot_id: job_boot_id,
        workspace_ensurer: workspace_ensurer.clone(),
        router: router.clone(),
        job_engine: job_engine.clone(),
        mcp_sessions: mcp_sessions.clone(),
        terminals: Arc::new(xihe_runtime::terminal::TerminalManager::new()),
        sandbox_backend: sandbox_backend.clone(),
        lifecycle: lifecycle.clone(),
        checkpoints: Arc::new(checkpoint_service),
        ready: readiness.clone(),
        imports: Arc::new(ImportManager::new()),
        workspace_event_watchers: WorkspaceEventWatchers::default(),
        lease_revocations,
    });
    // `readiness` and `workspace_ensurer` are consumed by `app_state`; clone first
    // so the background loops can observe them without taking references into
    // `app_state` (which would require a second Arc to be cheap).
    let hb_ready = readiness.clone();
    let reaper_ready_marker = readiness.clone();
    let cp_poll_ensurer = workspace_ensurer.clone();

    tracing::info!(
        "Starting xihe Runtime MCP Server (Gateway mode) on {} (device_id={})",
        bind_addr,
        device_id
    );
    tracing::info!("readiness: true; Workspace Sandbox materialization is lazy");

    let ct = tokio_util::sync::CancellationToken::new();

    // XH Channel (PLAN-245): when XIHE_CHANNEL_URL is set, run the outbound
    // WebSocket control channel. Connection liveness drives the single-sink
    // rule (channel up → HTTP heartbeat idle; down → HTTP fallback).
    let channel_client =
        xihe_runtime::channel::ChannelClient::from_env(device_id.clone()).map(Arc::new);
    if let Some(channel) = channel_client.clone() {
        tracing::info!("channel: enabled url={}", channel.url);
        let channel_ct = ct.child_token();
        let channel_registry = registry.clone();
        tokio::spawn(async move {
            channel.run(channel_registry, channel_ct).await;
        });
    } else {
        tracing::info!("channel: disabled (XIHE_CHANNEL_URL not set); using HTTP heartbeat");
    }

    let reaper_registry = registry.clone();
    let reaper_lifecycle = lifecycle.clone();
    let reaper_sessions = mcp_sessions.clone();
    let reaper_manager = manager.clone();
    let reaper_router = router.clone();
    let reaper_workspace_event_watchers = app_state.workspace_event_watchers.clone();
    let reaper_cp_url =
        std::env::var("XIHE_CP_URL").unwrap_or_else(|_| "http://127.0.0.1:12631".to_string());
    let reaper_api_token = xihe_runtime::runtime_auth::service_token().unwrap_or_default();
    let reaper_ct = ct.child_token();
    tokio::spawn(async move {
        idle_reaper_loop(
            ReaperContext {
                registry: reaper_registry,
                lifecycle: reaper_lifecycle,
                sessions: reaper_sessions,
                manager: reaper_manager,
                router: reaper_router,
                job_engine: job_engine.clone(),
                workspace_event_watchers: reaper_workspace_event_watchers,
                cp_url: reaper_cp_url,
                api_token: reaper_api_token,
            },
            reaper_ct,
        )
        .await;
    });

    let cp_poll_registry = registry.clone();
    let cp_poll_lifecycle = lifecycle.clone();
    let cp_poll_sessions = mcp_sessions.clone();
    let poll_ct = ct.child_token();
    tokio::spawn(async move {
        mcp_config_poll_loop(
            cp_poll_sessions,
            cp_poll_registry,
            cp_poll_lifecycle,
            cp_poll_ensurer,
            poll_ct,
        )
        .await;
    });

    let _hb_ready = hb_ready.clone();
    let hb_cp_url =
        std::env::var("XIHE_CP_URL").unwrap_or_else(|_| "http://127.0.0.1:12631".to_string());
    let hb_api_token = xihe_runtime::runtime_auth::service_token().unwrap_or_default();
    let hb_device_id = device_id.clone();
    let hb_ct = ct.child_token();
    tokio::spawn(async move {
        heartbeat::heartbeat_loop(
            hb_ready,
            hb_cp_url,
            hb_api_token,
            hb_device_id,
            hb_ct,
            channel_client,
        )
        .await;
    });
    let _ = reaper_ready_marker;

    let service_ensurer = workspace_ensurer;
    let service_workspace_event_watchers = app_state.workspace_event_watchers.clone();
    let mcp_app_state = Arc::clone(&app_state);
    let service = StreamableHttpService::new(
        move || {
            let ws_id = CURRENT_WS_ID
                .try_with(|id| id.clone())
                .unwrap_or_else(|_| "default".to_string());
            // Lazy, per-workspace materialization. Errors are surfaced through the
            // rmcp service handler so the caller observes a structured Problem+JSON.
            // block_in_place: rmcp invokes this closure from async worker threads;
            // a bare block_on panics with "Cannot start a runtime from within a runtime".
            let materialized = tokio::task::block_in_place(|| {
                tokio::runtime::Handle::current().block_on(async {
                    let instance = service_ensurer
                        .ensure_workspace_materialized(&ws_id)
                        .await?;
                    let declared_roots = service_ensurer
                        .declared_roots(&ws_id)
                        .await
                        .unwrap_or_default();
                    let declared_paths = declared_roots.paths();
                    for (root_id, host_path) in &declared_paths {
                        if root_id.ends_with(":git") {
                            continue;
                        }
                        if let Err(error) = service_workspace_event_watchers
                            .ensure(
                                &ws_id,
                                root_id,
                                host_path,
                                declared_paths.clone(),
                            )
                            .await
                        {
                            tracing::warn!(
                                "workspace filesystem watcher unavailable workspaceId={} rootId={} error={}",
                                ws_id,
                                root_id,
                                error
                            );
                        }
                    }
                    Ok::<_, xihe_runtime::error::RuntimeError>(instance)
                })
            });
            let instance = match materialized {
                Ok(instance) => instance,
                Err(error) => {
                    return Err(std::io::Error::other(format!(
                        "workspace materialization failed: {error}"
                    )));
                }
            };
            let profile = instance.profile;
            // task-1008: share one page per (workspace, Xihe session) across every MCP
            // protocol session — CP opens a fresh one per tool call (decision #34).
            let session_id = CURRENT_SESSION_ID
                .try_with(|id| id.clone())
                .unwrap_or_default();
            let browser = Arc::new(browser_tools::browser_sessions().tools_for(
                browser_tools::BrowserSessionKey::new(&ws_id, &session_id),
                || browser_tools::BrowserTools::new(&instance.workspace_path),
            ));
            let runtime = XiheRuntime::with_browser(
                &ws_id,
                &instance.workspace_path,
                profile,
                router.clone(),
                browser,
                mcp_app_state.terminals.clone(),
            );
            Ok(runtime)
        },
        LocalSessionManager::default().into(),
        StreamableHttpServerConfig::default()
            .with_cancellation_token(ct.child_token())
            .with_allowed_hosts(["localhost", "127.0.0.1", "runtime", "runtime:8001"]),
    );
    let _ = MCP_SERVICE.set(service);
    // Drop the registry handle for clarity; the Streamable service keeps its own
    // references via `service_ensurer` which is cloned below if needed.
    drop(registry);

    let router = build_app_router(&app_state);

    let tcp_listener = match tokio::net::TcpListener::bind(&bind_addr).await {
        Ok(listener) => listener,
        Err(error) => {
            tracing::error!(
                "Failed to bind runtime server to {}: {}. \
                 Override with XIHE_RUNTIME_PORT or free the port.",
                bind_addr,
                error
            );
            return Err(error.into());
        }
    };

    tracing::info!("Runtime MCP Server listening on {}", bind_addr);

    axum::serve(
        tcp_listener,
        router.into_make_service_with_connect_info::<std::net::SocketAddr>(),
    )
    .with_graceful_shutdown(async move {
        if let Err(e) = tokio::signal::ctrl_c().await {
            tracing::warn!("Failed to listen for shutdown signal: {}", e);
        }
        ct.cancel();
    })
    .await?;

    // Cold shutdown: stop all managed sandboxes (keep host storage). PLAN-201 M2.6 / M3.6.
    // This is bounded: each stop has 10s timeout inside WorkspaceManager::stop_container.
    tracing::info!("runtime_shutdown_started: draining and stopping managed sandboxes");
    app_state.mcp_sessions.shutdown_all().await;
    let terminals = app_state.terminals.shutdown_all();
    tracing::info!("runtime_shutdown_terminals_closed: {}", terminals);
    {
        let ids: Vec<String> = {
            let mgr = app_state.manager.lock().await;
            mgr.list_workspaces()
                .iter()
                .map(|s| s.ws_id.clone())
                .collect()
        };
        if ids.is_empty() {
            tracing::info!("runtime_shutdown_draining: no managed sandboxes");
        } else {
            tracing::info!(
                "runtime_shutdown_draining: stopping {} sandbox(es)",
                ids.len()
            );
        }
        for ws_id in ids {
            let res = {
                let mut mgr = app_state.manager.lock().await;
                mgr.delete_workspace(&ws_id).await
            };
            match res {
                Ok(_) => tracing::info!("sandbox_deleted: ws_id={} storage_preserved=true", ws_id),
                Err(e) => {
                    let msg = e.to_string();
                    if msg.contains("SandboxNotFound") || msg.contains("not found") {
                        tracing::info!("sandbox_delete_skipped: ws_id={} not tracked", ws_id);
                    } else {
                        tracing::warn!("sandbox_delete_failed: ws_id={} err={}", ws_id, msg);
                    }
                }
            }
        }
    }
    tracing::info!("runtime_shutdown_finished: managed sandboxes drained, host storage preserved");

    Ok(())
}
