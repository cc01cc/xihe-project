use super::*;

/// Derive the canonical state from the instance and status maps.
pub fn derive_state(
    instance: Option<InstanceState>,
    status: Option<MaterializationState>,
) -> Option<LifecycleState> {
    match (instance, status) {
        (Some(_), Some(MaterializationState::Materializing)) => Some(LifecycleState::Creating),
        (Some(InstanceState::Stopped), Some(MaterializationState::Destroying)) => {
            Some(LifecycleState::Destroying)
        }
        (Some(InstanceState::Stopped), Some(MaterializationState::Failed)) => {
            Some(LifecycleState::Failed)
        }
        (Some(InstanceState::Active), _) => Some(LifecycleState::Ready),
        (Some(InstanceState::Paused), _) => Some(LifecycleState::Paused),
        (Some(InstanceState::Stopped), _) => Some(LifecycleState::Stopped),
        (Some(InstanceState::Suspended) | Some(InstanceState::Released), _) => {
            Some(LifecycleState::Stopped)
        }
        (None, Some(MaterializationState::Released)) => Some(LifecycleState::Stopped),
        // Failed on the status map only surfaces when the instance entry is
        // gone (the ensurer unregisters on failure).
        (None, Some(MaterializationState::Failed)) => Some(LifecycleState::Failed),
        (None, Some(MaterializationState::Destroying)) => Some(LifecycleState::Destroying),
        _ => None,
    }
}
