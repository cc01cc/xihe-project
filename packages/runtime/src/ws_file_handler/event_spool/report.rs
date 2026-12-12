use super::*;

pub(crate) async fn start_workspace_event_spool() {
    let spool = workspace_event_spool();
    if WORKSPACE_EVENT_RETRY_STARTED.set(()).is_ok() {
        let endpoint = WorkspaceEventEndpoint::from_env();
        tokio::spawn(async move {
            let mut ticker = tokio::time::interval(WORKSPACE_EVENT_RETRY_INTERVAL);
            ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
            loop {
                ticker.tick().await;
                match spool.due().await {
                    Ok(events) => {
                        for event in events {
                            deliver_spooled_event(&spool, &endpoint, &event).await;
                        }
                    }
                    Err(error) => warn!(
                        "workspace event spool scan failed errorCode=SPOOL_SCAN_FAILED reason={}",
                        error
                    ),
                }
            }
        });
    }
}

/// Best-effort Runtime -> CP notification. File operations stay successful
/// when the event surface is unavailable; UI will recover through snapshot
/// refresh after reconnect or a sequence gap.
///
/// `root_id` is the declared root that owns this path. A blank id is dropped;
/// the event surface never substitutes the workspace id.
pub(crate) async fn report_workspace_event(
    workspace_id: &str,
    root_id: &str,
    path: &str,
    change_type: &str,
) {
    let root_id = root_id.trim();
    if root_id.is_empty() {
        warn!(
            "workspace event skipped due to missing root attribution workspaceId={} errorCode=ROOT_ID_REQUIRED",
            workspace_id
        );
        return;
    }
    let endpoint = WorkspaceEventEndpoint::from_env();
    let spool = workspace_event_spool();
    report_workspace_event_with(&spool, &endpoint, workspace_id, root_id, path, change_type).await;
}

pub(crate) async fn report_workspace_event_with(
    spool: &WorkspaceEventSpool,
    endpoint: &WorkspaceEventEndpoint,
    workspace_id: &str,
    root_id: &str,
    path: &str,
    change_type: &str,
) {
    let Some(normalized_path) = normalized_relative_path(path) else {
        warn!(
            "workspace event skipped due to invalid relative path workspaceId={} errorCode=INVALID_WORKSPACE_PATH",
            workspace_id
        );
        return;
    };
    match spool
        .enqueue(workspace_id, root_id, &normalized_path, change_type)
        .await
    {
        Ok(event) => {
            deliver_spooled_event(spool, endpoint, &event).await;
        }
        Err(WorkspaceEventSpoolError::Overflow) => {
            warn!(
                "workspace event spool overflow workspaceId={} errorCode=WORKSPACE_EVENT_SPOOL_OVERFLOW",
                workspace_id
            );
            report_workspace_snapshot_required_with(endpoint, workspace_id).await;
        }
        Err(WorkspaceEventSpoolError::Io(error)) => {
            warn!(
                "workspace event spool write failed workspaceId={} errorCode=WORKSPACE_EVENT_SPOOL_WRITE_FAILED reason={}",
                workspace_id, error
            );
            report_workspace_snapshot_required_with(endpoint, workspace_id).await;
        }
    }
}

pub(crate) async fn report_workspace_snapshot_required_with(
    endpoint: &WorkspaceEventEndpoint,
    workspace_id: &str,
) {
    let result = post_workspace_event(endpoint, workspace_id, snapshot_required_payload()).await;
    match result {
        Ok(status) if status.is_success() => {}
        Ok(status) => warn!(
            "workspace snapshot_required publish rejected workspaceId={} status={}",
            workspace_id, status
        ),
        Err(error) => warn!(
            "workspace snapshot_required publish failed workspaceId={} errorCode=WORKSPACE_EVENT_PUBLISH_FAILED reason={}",
            workspace_id, error
        ),
    }
}

/// Report a file event with deepest-root attribution.
///
/// The workspace watcher is installed on one root (normally the primary one) but a
/// declared root may be **nested** inside it. Emitting such a path as a change of
/// the parent root would (a) route the UI refresh to the wrong tree group and
/// (b) claim files the parent root's slice deliberately excludes. So the
/// absolute host path is matched against every declared root and the **longest**
/// match wins; the emitted `path` is then relative to that root, which is the
/// only shape CP accepts (`report_workspace_event` validates it as relative).
///
/// `fallback_root` is the watcher's own declared root, used when no deeper
/// declared root contains the changed path.
pub(crate) async fn report_workspace_event_attributed(
    workspace_id: &str,
    spec_roots: &[(String, PathBuf)],
    fallback_root: (&str, &FsPath),
    absolute_path: &FsPath,
    change_type: &str,
) {
    let target = normalized_host_path(absolute_path);
    let (root_id, relative) = match deepest_declared_root(spec_roots, &target) {
        Some(attributed) => attributed,
        None => {
            let fallback = normalized_host_path(fallback_root.1);
            match path_relative_to(&fallback, &target) {
                Some(relative) => (fallback_root.0.to_string(), relative),
                None => {
                    warn!(
                        "workspace event dropped: no matching declared root workspaceId={} path={}",
                        workspace_id, target
                    );
                    return;
                }
            }
        }
    };
    report_workspace_event(workspace_id, &root_id, &relative, change_type).await;
}
