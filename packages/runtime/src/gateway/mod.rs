pub(crate) use std::collections::HashMap;
pub(crate) use std::sync::Arc;
pub(crate) use std::time::{Duration, SystemTime};

pub(crate) use serde::Serialize;
pub(crate) use tokio::sync::RwLock;

pub(crate) use crate::sandbox::SecurityProfile;
mod consistency;
mod instance;
mod registry;
mod states;
pub(crate) use consistency::collect_consistency_issues;
#[cfg(test)]
pub use consistency::get_instance_for_request;
pub use instance::*;
pub use registry::*;
pub use states::*;

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Duration;

    #[tokio::test]
    async fn test_register_and_get() {
        let registry = WorkspaceRegistry::new();
        registry.register("ws-1", "/tmp/ws-1").await;
        let instance = registry.get("ws-1").await.unwrap();
        assert_eq!(instance.ws_id, "ws-1");
        assert_eq!(instance.workspace_path, "/tmp/ws-1");
        assert_eq!(instance.state, InstanceState::Active);
    }

    #[tokio::test]
    async fn test_register_with_profile() {
        let registry = WorkspaceRegistry::new();
        registry
            .register_with_spec("ws-2", "/tmp/ws-2", SecurityProfile::Isolated, 0, "")
            .await;
        let instance = registry.get("ws-2").await.unwrap();
        assert_eq!(instance.profile, SecurityProfile::Isolated);
    }

    #[tokio::test]
    async fn test_contains() {
        let registry = WorkspaceRegistry::new();
        registry.register("ws-1", "/tmp/ws-1").await;
        assert!(registry.contains("ws-1").await);
        assert!(!registry.contains("ws-nonexistent").await);
    }

    #[tokio::test]
    async fn test_unregister() {
        let registry = WorkspaceRegistry::new();
        registry.register("ws-1", "/tmp/ws-1").await;
        registry.unregister("ws-1").await;
        assert!(!registry.contains("ws-1").await);
    }

    #[tokio::test]
    async fn test_get_returns_none_for_unknown() {
        let registry = WorkspaceRegistry::new();
        assert!(registry.get("ws-unknown").await.is_none());
    }

    #[tokio::test]
    async fn test_update_last_active_refreshes_timestamp() {
        let registry = WorkspaceRegistry::new();
        registry.register("ws-1", "/tmp/ws-1").await;

        let before = registry.get("ws-1").await.unwrap().last_active;

        // Force a small delay so the timestamp differs
        tokio::time::sleep(Duration::from_millis(5)).await;

        registry.update_last_active("ws-1").await;
        let after = registry.get("ws-1").await.unwrap().last_active;
        assert!(after > before);
    }

    #[tokio::test]
    async fn test_is_idle() {
        let registry = WorkspaceRegistry::new();
        registry.register("ws-1", "/tmp/ws-1").await;

        // Immediately after registration, the instance should not be idle
        // for any reasonable threshold since last_active was just set.
        assert!(!registry.is_idle("ws-1", Duration::from_secs(3600)).await);
    }

    #[tokio::test]
    async fn test_is_idle_unknown_ws() {
        let registry = WorkspaceRegistry::new();
        assert!(
            !registry
                .is_idle("ws-nonexistent", Duration::from_secs(10))
                .await
        );
    }

    #[tokio::test]
    async fn test_set_state() {
        let registry = WorkspaceRegistry::new();
        registry.register("ws-1", "/tmp/ws-1").await;
        registry.set_state("ws-1", InstanceState::Paused).await;
        let instance = registry.get("ws-1").await.unwrap();
        assert_eq!(instance.state, InstanceState::Paused);
    }

    #[tokio::test]
    async fn test_get_instance_for_request_ok() {
        let registry = WorkspaceRegistry::new();
        registry.register("ws-1", "/tmp/ws-1").await;

        let instance = get_instance_for_request(&registry, "ws-1").await.unwrap();
        assert_eq!(instance.ws_id, "ws-1");
    }

    #[tokio::test]
    async fn test_get_instance_for_request_not_found() {
        let registry = WorkspaceRegistry::new();
        let err = get_instance_for_request(&registry, "ws-nonexistent")
            .await
            .unwrap_err();
        assert!(err.contains("WORKSPACE_NOT_REGISTERED"));
    }

    #[tokio::test]
    async fn test_get_instance_for_request_updates_last_active() {
        let registry = WorkspaceRegistry::new();
        registry.register("ws-1", "/tmp/ws-1").await;

        let before = registry.get("ws-1").await.unwrap().last_active;
        tokio::time::sleep(Duration::from_millis(5)).await;

        let _ = get_instance_for_request(&registry, "ws-1").await.unwrap();
        let after = registry.get("ws-1").await.unwrap().last_active;
        assert!(after > before);
    }

    #[test]
    fn test_instance_state_is_running() {
        assert!(InstanceState::Active.is_running());
        assert!(!InstanceState::Paused.is_running());
        assert!(!InstanceState::Stopped.is_running());
        assert!(!InstanceState::Suspended.is_running());
        assert!(!InstanceState::Released.is_running());
    }

    #[tokio::test]
    async fn test_status_tracks_failure_without_global_hydration_flag() {
        let registry = WorkspaceRegistry::new();
        registry.mark_materializing("ws-1").await;
        assert_eq!(
            registry.status("ws-1").await.unwrap().state,
            MaterializationState::Materializing
        );

        registry
            .mark_failed("ws-1", "execution spec not found")
            .await;
        let status = registry.status("ws-1").await.unwrap();
        assert_eq!(status.state, MaterializationState::Failed);
        assert_eq!(
            status.last_error.as_deref(),
            Some("execution spec not found")
        );
    }

    #[tokio::test]
    async fn test_check_consistency_reports_active_failed_pair() {
        let registry = WorkspaceRegistry::new();
        registry.register("ws-1", "/tmp/ws-1").await;
        registry.mark_failed("ws-1", "execution failed").await;

        let issues = registry.check_consistency().await;

        assert_eq!(issues.len(), 1);
        assert_eq!(
            issues[0],
            "ws-1: InstanceState::Active but MaterializationState::Failed"
        );
    }

    #[tokio::test]
    async fn test_check_consistency_is_empty_for_ready_pair() {
        let registry = WorkspaceRegistry::new();
        registry.register("ws-1", "/tmp/ws-1").await;

        assert!(registry.check_consistency().await.is_empty());
    }

    #[tokio::test]
    async fn test_check_workspace_consistency_is_fail_closed_per_workspace() {
        let registry = WorkspaceRegistry::new();
        registry.register("ws-1", "/tmp/ws-1").await;
        registry.register("ws-2", "/tmp/ws-2").await;
        registry.mark_failed("ws-1", "execution failed").await;

        let ws1_issues = registry.check_workspace_consistency("ws-1").await;
        assert_eq!(ws1_issues.len(), 1);
        assert!(ws1_issues[0].starts_with("ws-1:"));
        assert!(
            registry
                .check_workspace_consistency("ws-2")
                .await
                .is_empty()
        );
    }

    #[test]
    fn test_instance_update_last_active() {
        let mut instance = XiheRuntimeInstance::new("ws-1", "/tmp/ws-1", SecurityProfile::Strict);
        let before = instance.last_active;
        instance.update_last_active();
        assert!(instance.last_active >= before);
    }

    #[test]
    fn test_instance_is_idle() {
        let mut instance = XiheRuntimeInstance::new("ws-1", "/tmp/ws-1", SecurityProfile::Strict);
        // Immediately after creation, should not be idle
        assert!(!instance.is_idle(Duration::from_secs(3600)));
        // Fake the last_active to be far in the past
        instance.last_active = SystemTime::now()
            .checked_sub(Duration::from_secs(7200))
            .unwrap();
        assert!(instance.is_idle(Duration::from_secs(3600)));
    }
}
