use super::*;

pub(crate) fn retry_delay(attempts: u32) -> Duration {
    let multiplier = 1u64 << attempts.min(6);
    Duration::from_millis((250 * multiplier).min(WORKSPACE_EVENT_RETRY_MAX.as_millis() as u64))
}

pub(crate) fn workspace_event_spool() -> Arc<WorkspaceEventSpool> {
    WORKSPACE_EVENT_SPOOL
        .get_or_init(|| {
            let capacity = std::env::var("XIHE_WORKSPACE_EVENT_SPOOL_CAPACITY")
                .ok()
                .and_then(|value| value.parse::<usize>().ok())
                .unwrap_or(WORKSPACE_EVENT_SPOOL_DEFAULT_CAPACITY);
            Arc::new(WorkspaceEventSpool::new(
                xihe_runtime::device::resolve_state_dir().join("workspace-event-spool"),
                capacity,
            ))
        })
        .clone()
}

pub(crate) fn normalized_relative_path(path: &str) -> Option<String> {
    let normalized = path.replace('\\', "/");
    if normalized.is_empty()
        || normalized.starts_with('/')
        || normalized.contains(':')
        || normalized.split('/').any(|part| part == "..")
    {
        None
    } else {
        Some(normalized)
    }
}

pub(crate) async fn deliver_spooled_event(
    spool: &WorkspaceEventSpool,
    endpoint: &WorkspaceEventEndpoint,
    event: &SpooledWorkspaceEvent,
) -> EventDelivery {
    let delivery = post_spooled_event(endpoint, event).await;
    match delivery {
        EventDelivery::Accepted => spool.remove(&event.source_event_id).await,
        EventDelivery::DeadLetter(status) => {
            spool.remove(&event.source_event_id).await;
            warn!(
                "workspace event dead-lettered sourceEventId={} workspaceId={} status={} outcome=discarded",
                event.source_event_id, event.workspace_id, status
            );
        }
        EventDelivery::Retry => {
            spool.mark_retry(&event.source_event_id).await;
        }
    }
    delivery
}

pub(crate) async fn post_spooled_event(
    endpoint: &WorkspaceEventEndpoint,
    event: &SpooledWorkspaceEvent,
) -> EventDelivery {
    let payload = serde_json::json!({
        "kind": FILE_CHANGED.key,
        "path": event.path,
        "changeType": event.change_type,
        "rootId": event.root_id,
        "source": "runtime",
        "sourceEventId": event.source_event_id,
    });
    match post_workspace_event(endpoint, &event.workspace_id, payload).await {
        Ok(status) if status.is_success() => EventDelivery::Accepted,
        Ok(status) if status.is_client_error() => EventDelivery::DeadLetter(status.as_u16()),
        Ok(status) => {
            warn!(
                "workspace event publish will retry workspaceId={} sourceEventId={} status={}",
                event.workspace_id, event.source_event_id, status
            );
            EventDelivery::Retry
        }
        Err(error) => {
            warn!(
                "workspace event publish will retry workspaceId={} sourceEventId={} errorCode=WORKSPACE_EVENT_PUBLISH_FAILED reason={}",
                event.workspace_id, event.source_event_id, error
            );
            EventDelivery::Retry
        }
    }
}

pub(crate) async fn post_workspace_event(
    endpoint: &WorkspaceEventEndpoint,
    workspace_id: &str,
    payload: serde_json::Value,
) -> Result<reqwest::StatusCode, reqwest::Error> {
    let client = EVENT_CLIENT.get_or_init(|| {
        reqwest::Client::builder()
            .timeout(Duration::from_secs(2))
            .build()
            .expect("workspace event client should build")
    });
    let response = client
        .post(format!(
            "{}/internal/v1/runtime/workspaces/{}/events",
            endpoint.base_url,
            utf8_percent_encode(workspace_id, PATH_SEGMENT_ENCODE_SET)
        ))
        .bearer_auth(&endpoint.token)
        .json(&payload)
        .send()
        .await?;
    Ok(response.status())
}

pub(crate) async fn report_workspace_snapshot_required(workspace_id: &str) {
    report_workspace_snapshot_required_with(&WorkspaceEventEndpoint::from_env(), workspace_id)
        .await;
}
