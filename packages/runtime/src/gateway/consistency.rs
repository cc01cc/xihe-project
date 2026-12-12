use super::*;

pub(crate) fn collect_consistency_issues(
    instances: &HashMap<String, XiheRuntimeInstance>,
    statuses: &HashMap<String, WorkspaceStatus>,
) -> Vec<String> {
    let mut issues = Vec::new();

    for (ws_id, instance) in instances {
        if let Some(status) = statuses.get(ws_id) {
            // Active instance with Failed status is contradictory
            if instance.state == InstanceState::Active
                && status.state == MaterializationState::Failed
            {
                issues.push(format!(
                    "{ws_id}: InstanceState::Active but MaterializationState::Failed"
                ));
            }
            // Suspended/Released instance with Ready status is contradictory
            if matches!(
                instance.state,
                InstanceState::Suspended | InstanceState::Released
            ) && status.state == MaterializationState::Ready
            {
                issues.push(format!(
                    "{}: InstanceState::{:?} but MaterializationState::Ready",
                    ws_id, instance.state
                ));
            }
        }
    }

    // Check for statuses without corresponding instances (orphaned status entries)
    for ws_id in statuses.keys() {
        if !instances.contains_key(ws_id)
            && statuses
                .get(ws_id)
                .is_some_and(|s| !matches!(s.state, MaterializationState::Released))
        {
            issues.push(format!(
                "{}: MaterializationState::{:?} but no instance entry",
                ws_id,
                statuses.get(ws_id).map(|s| s.state)
            ));
        }
    }
    issues
}

/// Route an MCP request to the correct workspace instance.
///
/// Looks up the workspace by the ID extracted from the request
/// header (e.g. `X-Workspace-Id`). Updates the last-active
/// timestamp so idle tracking is accurate.
#[cfg(test)]
pub async fn get_instance_for_request(
    registry: &WorkspaceRegistry,
    workspace_id: &str,
) -> Result<XiheRuntimeInstance, String> {
    let instance = registry.get(workspace_id).await.ok_or_else(|| {
        format!("workspace not registered: {workspace_id} (WORKSPACE_NOT_REGISTERED)")
    })?;
    registry.update_last_active(workspace_id).await;
    Ok(instance)
}
