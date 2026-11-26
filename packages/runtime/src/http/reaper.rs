//! Idle reaper: 3-tier lifecycle ladder, job-file cleanup cadence and
//! late-termination callbacks (PLAN-0317 / PLAN-0345 / PLAN-0347 T1.4).
//!
//! 自 `main.rs` 原样搬移（task-1262），函数体零改动。

use std::sync::Arc;
use std::time::Duration;

use tokio::sync::Mutex;
use tokio::time::interval;

use xihe_runtime::executor::WorkspaceExecutionRouter;
use xihe_runtime::gateway::{InstanceState, WorkspaceRegistry};
use xihe_runtime::lifecycle::LifecycleState;
use xihe_runtime::mcp_session::McpSessionManager;
use xihe_runtime::workspace::WorkspaceManager;

use crate::workspace_events::WorkspaceEventWatchers;

/// Job cleanup cadence: the idle reaper ticks every minute; job-file cleanup
/// runs on the first tick and then every 5th (PLAN-0317 decision #3, J-1).
const JOB_CLEANUP_EVERY_TICKS: u64 = 5;

/// Report a confirmed late termination to the CP owner of the MCP invocation.
fn late_termination_url(cp_url: &str, late: &xihe_runtime::executor::LateTermination) -> String {
    format!(
        "{cp_url}/internal/v1/mcp/invocations/{}/late-termination",
        late.invocation_id
    )
}

async fn report_late_termination(
    cp_url: &str,
    api_token: &str,
    late: &xihe_runtime::executor::LateTermination,
) {
    let url = late_termination_url(cp_url, late);
    let target = late.invocation_id.clone();
    let Ok(client) = reqwest::Client::builder()
        .timeout(Duration::from_secs(5))
        .build()
    else {
        tracing::warn!(tool_call_id = %late.tool_call_id, "late-termination: HTTP client build failed");
        return;
    };
    match client
        .post(&url)
        .bearer_auth(api_token)
        .json(&serde_json::json!({"confirmed": late.confirmed}))
        .send()
        .await
    {
        Ok(response) if response.status().is_success() => {
            tracing::info!(
                target = %target,
                workspace_id = %late.workspace_id,
                "late-termination reported to CP"
            );
        }
        Ok(response) => {
            tracing::warn!(
                target = %target,
                status = %response.status(),
                "late-termination report rejected by CP"
            );
        }
        Err(error) => {
            tracing::warn!(
                target = %target,
                error = %error,
                "late-termination report failed"
            );
        }
    }
}

fn should_cleanup_jobs(ticks: u64) -> bool {
    ticks == 1 || ticks.is_multiple_of(JOB_CLEANUP_EVERY_TICKS)
}

/// PLAN-0347 T1.4: idle reaper dependency bundle (keeps the loop signature sane).
pub(crate) struct ReaperContext {
    pub(crate) registry: Arc<WorkspaceRegistry>,
    pub(crate) lifecycle: Arc<xihe_runtime::lifecycle::Lifecycle>,
    pub(crate) sessions: Arc<McpSessionManager>,
    pub(crate) manager: Arc<Mutex<WorkspaceManager>>,
    pub(crate) router: Arc<WorkspaceExecutionRouter>,
    pub(crate) job_engine: Arc<xihe_runtime::job_engine::JobEngine>,
    pub(crate) workspace_event_watchers: WorkspaceEventWatchers,
    pub(crate) cp_url: String,
    pub(crate) api_token: String,
}

pub(crate) async fn idle_reaper_loop(ctx: ReaperContext, ct: tokio_util::sync::CancellationToken) {
    let ReaperContext {
        registry,
        lifecycle,
        sessions,
        manager,
        router,
        job_engine,
        workspace_event_watchers,
        cp_url,
        api_token,
    } = ctx;
    let mut ticker = interval(Duration::from_secs(60));
    let mut ticks: u64 = 0;

    loop {
        tokio::select! {
            _ = ct.cancelled() => {
                tracing::info!("Idle reaper cancelled");
                break;
            }
            _ = ticker.tick() => {
                ticks += 1;
                // Periodic cross-map consistency check
                let consistency_issues = registry.check_consistency().await;
                if !consistency_issues.is_empty() {
                    tracing::error!(
                        error_code = "RUNTIME_CROSS_MAP_INCONSISTENCY",
                        consistency_issue_count = consistency_issues.len(),
                        consistency_issues = ?consistency_issues,
                        "cross-map consistency check reported errors; continuing idle reaper"
                    );
                }

                let instances = registry.all_instances().await;
                for instance in &instances {
                    let elapsed = match instance.last_active.elapsed() {
                        Ok(d) => d,
                        Err(e) => {
                            tracing::warn!("Clock error for {}: {}", instance.ws_id, e);
                            continue;
                        }
                    };
                    let ws_id = &instance.ws_id;

                    // PLAN-0345 T1.4 (decision #17/F4): 3-tier ladder. The
                    // legacy Tier 4 (7d `Released`) is deleted — Tier 3 already
                    // unregisters, so no Suspended/Released value is ever
                    // written. `reaper::target_tier` is the tested SSOT.
                    use xihe_runtime::lifecycle::reaper::{target_tier, ReapTier};
                    let tier = match target_tier(elapsed) {
                        Some(t) => t,
                        None => continue,
                    };

                    // Stop & pause must reflect the current Docker state, otherwise a Sandbox
                    // restarted out of band (already exited) would never enter a clean state.
                    if tier != ReapTier::Evict
                        && matches!(
                            instance.state,
                            InstanceState::Stopped | InstanceState::Suspended | InstanceState::Released
                        )
                    {
                        tracing::debug!(
                            "Idle reaper: workspace {} container already non-running (state={:?}); skipping active tier",
                            ws_id, instance.state
                        );
                        continue;
                    }

                    // Direct-attach workspaces have no Docker container to
                    // stop or pause. Their host watcher and registry entry
                    // still need the same eviction boundary.
                    if instance.execution_mode != "docker" {
                        if tier == ReapTier::Evict {
                            workspace_event_watchers.stop_workspace(ws_id).await;
                            lifecycle.evict(ws_id).await;
                            sessions.cleanup_workspace(ws_id).await;
                            tracing::info!(
                                workspace_id = %ws_id,
                                execution_mode = %instance.execution_mode,
                                event = "reap_evict",
                                "Idle reaper: evicted direct-attach runtime entry"
                            );
                        }
                        continue;
                    }

                    match tier {
                        // Tier 3: 24 hours idle — remove ephemeral container,
                        // unregister, keep WorkspaceStorage. Statuses keep the
                        // last entry for presentation ("已释放" derivation).
                        ReapTier::Evict => {
                            let mut mgr = manager.lock().await;
                            match mgr.delete_workspace(ws_id).await {
                                Ok(_) => {
                                    workspace_event_watchers.stop_workspace(ws_id).await;
                                    lifecycle.evict(ws_id).await;
                                    sessions.cleanup_workspace(ws_id).await;
                                    tracing::info!(
                                        workspace_id = %ws_id,
                                        event = "reap_evict",
                                        "Idle reaper: evicted workspace (idle >24h); cache invalidated, WorkspaceStorage preserved"
                                    );
                                }
                                Err(e) => {
                                    tracing::warn!(
                                        "Idle reaper: failed to remove container {}: {}; retaining state",
                                        ws_id, e
                                    );
                                }
                            }
                        }
                        // Tier 2: 2 hours idle — Active/Paused → Stopped
                        ReapTier::Stop => {
                            let mgr = manager.lock().await;
                            match mgr.stop_container(ws_id).await {
                                Ok(_) => {
                                    if let Err(error) = lifecycle
                                        .transition(ws_id, LifecycleState::Stopped, None)
                                        .await
                                    {
                                        tracing::warn!(
                                            workspace_id = %ws_id,
                                            error = %error,
                                            "Idle reaper: stop transition rejected"
                                        );
                                    }
                                    sessions.cleanup_workspace(ws_id).await;
                                    xihe_runtime::lifecycle::reaper::log_transition(
                                        "reap_stop", ws_id, "active", "stopped", "",
                                    );
                                    tracing::info!("Idle reaper: stopped container {} (idle >2h)", ws_id);
                                }
                                Err(e) => {
                                    tracing::warn!(
                                        "Idle reaper: failed to stop container {}: {}; retaining state",
                                        ws_id, e
                                    );
                                }
                            }
                        }
                        // Tier 1: 15 minutes idle — Active → Paused
                        ReapTier::Pause => {
                            if instance.state == InstanceState::Active {
                                // PLAN-0344 T1.3（决策 #3）：暂停生效前登记 job 暂停
                                // 起点，恢复后折算进累计运行时间（避免解冻即 timeout）。
                                if let Err(error) = router.mark_jobs_paused(ws_id).await {
                                    tracing::warn!(
                                        workspace_id = %ws_id,
                                        error = %error,
                                        "Idle reaper: job pause marking failed; timeout budget keeps wall clock"
                                    );
                                }
                                let mgr = manager.lock().await;
                                match mgr.pause_container(ws_id).await {
                                    Ok(_) => {
                                        if let Err(error) = lifecycle
                                            .transition(ws_id, LifecycleState::Paused, None)
                                            .await
                                        {
                                            tracing::warn!(
                                                workspace_id = %ws_id,
                                                error = %error,
                                                "Idle reaper: pause transition rejected"
                                            );
                                        }
                                        xihe_runtime::lifecycle::reaper::log_transition(
                                            "reap_pause", ws_id, "active", "paused", "",
                                        );
                                        tracing::info!("Idle reaper: paused container {} (idle >15m)", ws_id);
                                    }
                                    Err(e) => {
                                        tracing::warn!(
                                            "Idle reaper: failed to pause container {}: {}; retaining state",
                                            ws_id, e
                                        );
                                    }
                                }
                            }
                        }
                    }
                }

                // J-1 (PLAN-0317 T1.1): reclaim expired job files inside
                // already-active containers only. `cleanup_jobs` deliberately
                // skips materialization and the activity timestamp, so this
                // maintenance pass cannot start or keep alive an idle
                // workspace.
                if should_cleanup_jobs(ticks) {
                    // PLAN-0393: engine jobs live outside containers; their
                    // output TTL is reclaimed independently of Docker.
                    let reclaimed = job_engine.reap_expired();
                    if reclaimed > 0 {
                        tracing::info!(
                            reclaimed,
                            "PLAN-0393: reclaimed expired process job outputs"
                        );
                    }
                    for instance in &instances {
                        if instance.state != InstanceState::Active {
                            continue;
                        }
                        if instance.execution_mode != "docker" {
                            // Engine jobs are covered by `reap_expired` above.
                            continue;
                        }
                        match router.cleanup_jobs(&instance.ws_id).await {
                            Ok(value) => {
                                let cleaned = value
                                    .get("cleaned")
                                    .and_then(|v| v.as_u64())
                                    .unwrap_or(0);
                                xihe_runtime::observability::record_jobs_cleaned(cleaned);
                                if cleaned > 0 {
                                    tracing::info!(
                                        workspace_id = %instance.ws_id,
                                        cleaned,
                                        "job cleanup reclaimed expired jobs"
                                    );
                                }
                            }
                            Err(e) => {
                                tracing::debug!(
                                    workspace_id = %instance.ws_id,
                                    error = %e,
                                    "job cleanup skipped"
                                );
                            }
                        }
                    }
                }

                // PLAN-0317 T2.9（决策 #14）：追偿未确认终止的执行；确认结束
                // 后回调 CP 追加 item.terminated.late（账本不改终态）。
                for late in router.retry_unconfirmed_terminations().await {
                    report_late_termination(&cp_url, &api_token, &late).await;
                }
            }
        }
    }
}

#[cfg(test)]
mod late_termination_route_tests {
    use super::late_termination_url;
    use xihe_runtime::executor::LateTermination;

    fn late(invocation_id: &str) -> LateTermination {
        LateTermination {
            tool_call_id: "tool-call-1".to_string(),
            workspace_id: "ws-1".to_string(),
            confirmed: true,
            invocation_id: invocation_id.to_string(),
        }
    }

    #[test]
    fn late_termination_targets_only_the_mcp_invocation() {
        assert_eq!(
            late_termination_url("http://cp", &late("inv-1")),
            "http://cp/internal/v1/mcp/invocations/inv-1/late-termination"
        );
    }
}

#[cfg(test)]
mod reaper_tests {
    use super::should_cleanup_jobs;

    #[test]
    fn job_cleanup_runs_on_first_tick_and_every_five() {
        assert!(should_cleanup_jobs(1), "startup tick must attempt cleanup");
        assert!(!should_cleanup_jobs(2));
        assert!(!should_cleanup_jobs(4));
        assert!(should_cleanup_jobs(5));
        assert!(!should_cleanup_jobs(6));
        assert!(should_cleanup_jobs(10));
    }
}
