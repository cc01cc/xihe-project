//! Single authoritative workspace lifecycle.
//!
//! Six canonical states (`creating/ready/paused/stopped/failed/destroying`);
//! `Suspended`/`Released`/`Materializing` never enter the public enum.
//! Every transition goes through [`Lifecycle`]; `WorkspaceRegistry` write
//! methods are demoted to `pub(crate)` and only this module (plus the ensurer's
//! materialize path, physically in the same crate) may call them.

pub(crate) use std::collections::HashMap;
pub(crate) use std::sync::{Arc, Mutex as StdMutex, PoisonError};
pub(crate) use std::time::Duration;

pub(crate) use tokio::sync::{Mutex, MutexGuard, OwnedMutexGuard};
pub(crate) use tracing::{info, warn};

pub(crate) use crate::error::RuntimeError;
pub(crate) use crate::gateway::{InstanceState, MaterializationState, WorkspaceRegistry};
pub(crate) use crate::sandbox::SecurityProfile;
mod derive;
mod impls;
mod state;
pub use derive::*;
pub use state::*;

/// Idle reaper thresholds.
pub mod reaper {
    use super::*;

    pub const TIER1_PAUSE: Duration = Duration::from_secs(900);
    pub const TIER2_STOP: Duration = Duration::from_secs(7200);
    pub const TIER3_EVICT: Duration = Duration::from_secs(86400);

    /// Three reap tiers. Evict already unregisters the instance, so there is no
    /// separate tier left to mark a long-idle released state.
    pub fn target_tier(idle: Duration) -> Option<ReapTier> {
        if idle >= TIER3_EVICT {
            Some(ReapTier::Evict)
        } else if idle >= TIER2_STOP {
            Some(ReapTier::Stop)
        } else if idle >= TIER1_PAUSE {
            Some(ReapTier::Pause)
        } else {
            None
        }
    }

    #[derive(Debug, Clone, Copy, PartialEq, Eq)]
    pub enum ReapTier {
        Pause,
        Stop,
        Evict,
    }

    impl ReapTier {
        pub fn target(self) -> LifecycleState {
            match self {
                Self::Pause => LifecycleState::Paused,
                Self::Stop => LifecycleState::Stopped,
                Self::Evict => LifecycleState::Stopped,
            }
        }
    }

    /// Structured transition log fields (event names are part of the contract).
    pub fn log_transition(event: &str, ws_id: &str, from: &str, to: &str, error: &str) {
        if error.is_empty() {
            info!(
                event = event,
                workspace_id = ws_id,
                from = from,
                to = to,
                "workspace lifecycle event"
            );
        } else {
            warn!(
                event = event,
                workspace_id = ws_id,
                from = from,
                to = to,
                error = error,
                "workspace lifecycle event"
            );
        }
    }

    #[cfg(test)]
    mod tests {
        use super::*;

        #[test]
        fn tier_ladder_matches_legacy_thresholds() {
            assert_eq!(target_tier(Duration::from_secs(0)), None);
            assert_eq!(target_tier(Duration::from_secs(899)), None);
            assert_eq!(target_tier(Duration::from_secs(900)), Some(ReapTier::Pause));
            assert_eq!(
                target_tier(Duration::from_secs(7199)),
                Some(ReapTier::Pause)
            );
            assert_eq!(target_tier(Duration::from_secs(7200)), Some(ReapTier::Stop));
            assert_eq!(
                target_tier(Duration::from_secs(86399)),
                Some(ReapTier::Stop)
            );
            assert_eq!(
                target_tier(Duration::from_secs(86400)),
                Some(ReapTier::Evict)
            );
        }

        #[test]
        fn tier4_is_deleted() {
            // 7d idle maps to Evict, not to a dedicated Released tier.
            assert_eq!(
                target_tier(Duration::from_secs(604800)),
                Some(ReapTier::Evict)
            );
        }

        #[test]
        fn structured_log_fields_do_not_panic() {
            log_transition("ensure_ready", "ws-1", "creating", "ready", "");
            log_transition("ensure_failed", "ws-1", "creating", "failed", "docker down");
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn registry() -> Arc<WorkspaceRegistry> {
        Arc::new(WorkspaceRegistry::new())
    }

    async fn seeded() -> (Arc<WorkspaceRegistry>, Lifecycle) {
        let registry = registry();
        registry.register("ws-1", "/tmp/ws-1").await;
        let lifecycle = Lifecycle::new(registry.clone(), Arc::new(WorkspaceOperationLock::new()));
        (registry, lifecycle)
    }

    #[tokio::test]
    async fn transition_creates_then_fails_closed_on_illegal() {
        let (registry, lifecycle) = seeded().await;
        // Seeded as Active/Ready via register(); walk the legal pause/resume loop.
        assert_eq!(lifecycle.current("ws-1").await, Some(LifecycleState::Ready));
        lifecycle
            .transition("ws-1", LifecycleState::Paused, None)
            .await
            .unwrap();
        assert_eq!(
            lifecycle.current("ws-1").await,
            Some(LifecycleState::Paused)
        );
        lifecycle
            .transition("ws-1", LifecycleState::Ready, None)
            .await
            .unwrap();
        assert_eq!(lifecycle.current("ws-1").await, Some(LifecycleState::Ready));
        // `ready -> creating` is the illegal jump here; pausing and destroying are legal
        // from ready, so this pins the creating edge specifically.
        registry.set_state("ws-1", InstanceState::Active).await;
        let err = lifecycle
            .transition("ws-1", LifecycleState::Creating, None)
            .await;
        assert!(
            matches!(err, Err(RuntimeError::InvalidTransition { .. })),
            "ready -> creating must be rejected, got {err:?}"
        );
    }

    #[tokio::test]
    async fn illegal_transition_is_rejected() {
        let (registry, lifecycle) = seeded().await;
        registry.set_state("ws-1", InstanceState::Active).await;
        // destroying IS legal from ready; instead test ready -> creating.
        let err = lifecycle
            .transition("ws-1", LifecycleState::Creating, None)
            .await;
        assert!(
            matches!(err, Err(RuntimeError::InvalidTransition { .. })),
            "ready -> creating must be rejected, got {err:?}"
        );
    }

    #[tokio::test]
    async fn complete_destroy_unregisters_and_marks_released() {
        let (registry, lifecycle) = seeded().await;
        lifecycle
            .transition("ws-1", LifecycleState::Destroying, None)
            .await
            .unwrap();
        lifecycle.complete_destroy("ws-1").await;
        assert!(
            registry.get("ws-1").await.is_none(),
            "no destroyed residency"
        );
        let status = registry.status("ws-1").await.expect("status marker kept");
        assert_eq!(status.state, MaterializationState::Released);
        assert_eq!(status.release_reason.as_deref(), Some("DESTROYED"));
    }

    #[tokio::test]
    async fn release_unregisters_and_records_user_released_reason() {
        let (registry, lifecycle) = seeded().await;
        lifecycle.release("ws-1", "USER_RELEASED").await;
        assert!(
            registry.get("ws-1").await.is_none(),
            "release reclaims the in-memory instance"
        );
        let status = registry.status("ws-1").await.expect("status marker kept");
        assert_eq!(status.state, MaterializationState::Released);
        assert_eq!(status.release_reason.as_deref(), Some("USER_RELEASED"));
    }

    #[tokio::test]
    async fn evict_records_auto_evict_reason() {
        let (registry, lifecycle) = seeded().await;
        lifecycle.evict("ws-1").await;
        let status = registry.status("ws-1").await.expect("status marker kept");
        assert_eq!(status.state, MaterializationState::Released);
        assert_eq!(status.release_reason.as_deref(), Some("AUTO_EVICT"));
    }

    #[tokio::test]
    async fn workspace_operation_lock_is_exclusive_and_releases_on_drop() {
        let lock = WorkspaceOperationLock::new();
        let guard = lock.lock("ws-1").await;

        assert!(matches!(
            lock.try_lock("ws-1"),
            Err(RuntimeError::WorkspaceBusy { .. })
        ));
        assert!(
            lock.try_lock("ws-2").is_ok(),
            "other workspaces remain independent"
        );

        drop(guard);
        assert!(
            lock.try_lock("ws-1").is_ok(),
            "drop must release the operation lock"
        );
    }

    #[tokio::test]
    async fn workspace_operation_lock_releases_when_holder_task_is_cancelled() {
        let lock = Arc::new(WorkspaceOperationLock::new());
        let (started_tx, started_rx) = tokio::sync::oneshot::channel();
        let holder = tokio::spawn({
            let lock = lock.clone();
            async move {
                let _guard = lock.lock("ws-1").await;
                let _ = started_tx.send(());
                std::future::pending::<()>().await;
            }
        });

        started_rx.await.unwrap();
        holder.abort();
        assert!(holder.await.unwrap_err().is_cancelled());
        assert!(
            lock.try_lock("ws-1").is_ok(),
            "cancelled task must release its guard"
        );
    }

    #[test]
    fn derive_maps_legacy_pairs() {
        assert_eq!(
            derive_state(
                Some(InstanceState::Active),
                Some(MaterializationState::Ready)
            ),
            Some(LifecycleState::Ready)
        );
        assert_eq!(
            derive_state(
                Some(InstanceState::Active),
                Some(MaterializationState::Materializing)
            ),
            Some(LifecycleState::Creating)
        );
        assert_eq!(
            derive_state(
                Some(InstanceState::Paused),
                Some(MaterializationState::Ready)
            ),
            Some(LifecycleState::Paused)
        );
        assert_eq!(
            derive_state(
                Some(InstanceState::Stopped),
                Some(MaterializationState::Destroying)
            ),
            Some(LifecycleState::Destroying)
        );
        assert_eq!(
            derive_state(
                Some(InstanceState::Stopped),
                Some(MaterializationState::Failed)
            ),
            Some(LifecycleState::Failed)
        );
        assert!(LifecycleState::Destroying.allows(LifecycleState::Failed));
        assert!(LifecycleState::Failed.allows(LifecycleState::Destroying));
        assert_eq!(
            derive_state(Some(InstanceState::Suspended), None),
            Some(LifecycleState::Stopped)
        );
        assert_eq!(
            derive_state(None, Some(MaterializationState::Released)),
            Some(LifecycleState::Stopped)
        );
        assert_eq!(
            derive_state(None, Some(MaterializationState::Failed)),
            Some(LifecycleState::Failed)
        );
        assert_eq!(derive_state(None, None), None);
    }

    #[tokio::test]
    async fn rebuild_skips_known_and_maps_live_states() {
        let registry = registry();
        let lifecycle = Lifecycle::new(registry.clone(), Arc::new(WorkspaceOperationLock::new()));
        lifecycle
            .rebuild_from_instances(vec![
                ("ws-a".to_string(), InstanceState::Active),
                ("ws-b".to_string(), InstanceState::Paused),
                ("ws-c".to_string(), InstanceState::Suspended),
            ])
            .await;
        assert_eq!(lifecycle.current("ws-a").await, Some(LifecycleState::Ready));
        assert_eq!(
            lifecycle.current("ws-b").await,
            Some(LifecycleState::Paused)
        );
        assert_eq!(
            lifecycle.current("ws-c").await,
            Some(LifecycleState::Stopped)
        );
        // Idempotent: second rebuild skips existing entries.
        lifecycle
            .rebuild_from_instances(vec![("ws-a".to_string(), InstanceState::Active)])
            .await;
        assert_eq!(lifecycle.current("ws-a").await, Some(LifecycleState::Ready));
    }

    #[tokio::test]
    async fn begin_materialize_marks_progress_and_derives_creating() {
        let (registry, lifecycle) = seeded().await;
        lifecycle.begin_materialize("ws-1").await;
        assert_eq!(
            lifecycle.current("ws-1").await,
            Some(LifecycleState::Creating)
        );
        assert_eq!(
            registry.status("ws-1").await.unwrap().state,
            MaterializationState::Materializing
        );
    }

    #[tokio::test]
    async fn register_ready_replaces_instance_with_spec() {
        let (registry, lifecycle) = seeded().await;
        lifecycle
            .transition("ws-1", LifecycleState::Failed, Some("boom"))
            .await
            .unwrap();
        lifecycle
            .register_ready("ws-1", "/tmp/ws-1", SecurityProfile::Coding, 7, "hash-7")
            .await
            .unwrap();
        assert_eq!(lifecycle.current("ws-1").await, Some(LifecycleState::Ready));
        let instance = registry.get("ws-1").await.unwrap();
        assert_eq!(instance.generation, 7);
        assert_eq!(instance.spec_hash, "hash-7");
        assert_eq!(instance.state, InstanceState::Active);
    }

    #[tokio::test]
    async fn mark_ready_flips_paused_instance_active() {
        let (registry, lifecycle) = seeded().await;
        lifecycle
            .transition("ws-1", LifecycleState::Paused, None)
            .await
            .unwrap();
        lifecycle.begin_materialize("ws-1").await;
        lifecycle.mark_ready("ws-1", 3, "hash-3").await.unwrap();
        assert_eq!(lifecycle.current("ws-1").await, Some(LifecycleState::Ready));
        let instance = registry.get("ws-1").await.unwrap();
        assert_eq!(instance.state, InstanceState::Active);
        assert_eq!(registry.status("ws-1").await.unwrap().generation, Some(3));
    }

    #[tokio::test]
    async fn fail_materialization_unregisters_and_keeps_failed_status() {
        let (registry, lifecycle) = seeded().await;
        lifecycle.begin_materialize("ws-1").await;
        lifecycle.fail_materialization("ws-1", "docker down").await;
        assert!(registry.get("ws-1").await.is_none());
        let status = registry.status("ws-1").await.unwrap();
        assert_eq!(status.state, MaterializationState::Failed);
        assert_eq!(status.last_error.as_deref(), Some("docker down"));
        assert_eq!(
            lifecycle.current("ws-1").await,
            Some(LifecycleState::Failed)
        );
    }

    #[tokio::test]
    async fn evict_unregisters_and_marks_released() {
        let (registry, lifecycle) = seeded().await;
        lifecycle.evict("ws-1").await;
        assert!(registry.get("ws-1").await.is_none());
        assert_eq!(
            registry.status("ws-1").await.unwrap().state,
            MaterializationState::Released
        );
    }

    #[tokio::test]
    async fn destroying_marker_is_visible_on_status_map() {
        let (registry, lifecycle) = seeded().await;
        lifecycle
            .transition("ws-1", LifecycleState::Destroying, None)
            .await
            .unwrap();
        assert_eq!(
            registry.status("ws-1").await.unwrap().state,
            MaterializationState::Destroying
        );
    }
}
