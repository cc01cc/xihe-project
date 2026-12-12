pub(crate) use std::collections::HashMap;
pub(crate) use std::path::PathBuf;
pub(crate) use std::time::{Duration, Instant};

pub(crate) use bollard::Docker;
pub(crate) use bollard::exec::{CreateExecOptions, StartExecOptions, StartExecResults};
pub(crate) use bollard::models::{ContainerCreateBody, HostConfig};
pub(crate) use bollard::query_parameters::{
    CreateContainerOptions, ListContainersOptions, RemoveContainerOptions, StartContainerOptions,
    StopContainerOptions,
};
pub(crate) use tokio::fs;
pub(crate) use tokio_stream::StreamExt;
pub(crate) use tracing::{info, warn};

pub(crate) use crate::error::{Result, RuntimeError};
pub(crate) use crate::sandbox::SecurityProfile;
mod limits;
mod naming;
mod state;
pub use limits::*;
pub(crate) use naming::*;
pub use state::*;
mod manager_a;
mod manager_b;

#[cfg(test)]
mod sandbox_resource_limits_tests {
    use super::*;
    use std::collections::HashMap;

    fn lookup<'a>(pairs: &'a [(&'a str, &'a str)]) -> impl Fn(&str) -> Option<String> + 'a {
        let map: HashMap<String, String> = pairs
            .iter()
            .map(|(key, value)| ((*key).to_string(), (*value).to_string()))
            .collect();
        move |key: &str| map.get(key).cloned()
    }

    #[test]
    fn defaults_keep_the_documented_profile() {
        let limits = SandboxResourceLimits::default();
        assert_eq!(limits.memory_bytes, 512 * 1024 * 1024);
        assert_eq!(limits.memory_swap_bytes, 512 * 1024 * 1024);
        assert_eq!(limits.nano_cpus, 2_000_000_000);
        assert_eq!(limits.pids_limit, 100);

        let resolved = SandboxResourceLimits::from_lookup(|_| None);
        assert_eq!(resolved, limits);
    }

    #[test]
    fn env_overrides_each_field_and_keeps_swap_equal_to_memory() {
        let limits = SandboxResourceLimits::from_lookup(lookup(&[
            ("XIHE_SANDBOX_MEMORY_MB", "2048"),
            ("XIHE_SANDBOX_CPUS", "6"),
            ("XIHE_SANDBOX_PIDS_LIMIT", "512"),
        ]));
        assert_eq!(limits.memory_bytes, 2048 * 1024 * 1024);
        assert_eq!(limits.memory_swap_bytes, 2048 * 1024 * 1024);
        assert_eq!(limits.nano_cpus, 6_000_000_000);
        assert_eq!(limits.pids_limit, 512);
    }

    #[test]
    fn malformed_or_out_of_range_values_fall_back_per_field() {
        let defaults = SandboxResourceLimits::default();

        let zero_and_garbage = SandboxResourceLimits::from_lookup(lookup(&[
            ("XIHE_SANDBOX_MEMORY_MB", "0"),
            ("XIHE_SANDBOX_CPUS", "not-a-number"),
            ("XIHE_SANDBOX_PIDS_LIMIT", "99999999999"),
        ]));
        assert_eq!(zero_and_garbage, defaults);

        let negative_cpus =
            SandboxResourceLimits::from_lookup(lookup(&[("XIHE_SANDBOX_CPUS", "-4")]));
        assert_eq!(negative_cpus, defaults);

        let oversized_memory =
            SandboxResourceLimits::from_lookup(lookup(&[("XIHE_SANDBOX_MEMORY_MB", "2097152")]));
        assert_eq!(oversized_memory, defaults);
    }

    #[test]
    fn stack_prefix_and_label_default_to_stack_1() {
        assert_eq!(container_prefix_from(|_| None), CONTAINER_PREFIX_DEFAULT);
        assert_eq!(sandbox_stack_id_from(|_| None), "stack-1");
        assert_eq!(
            container_prefix_from(|_| Some("  ".to_string())),
            CONTAINER_PREFIX_DEFAULT
        );
    }

    #[test]
    fn stack_prefix_and_label_come_from_derived_env_only() {
        let prefix = container_prefix_from(|key| {
            (key == "XIHE_SANDBOX_CONTAINER_PREFIX").then(|| "xihe-ws-s2-ws_".to_string())
        });
        assert_eq!(prefix, "xihe-ws-s2-ws_");

        let stack = sandbox_stack_id_from(|key| {
            (key == "XIHE_SANDBOX_STACK_ID").then(|| "stack-2".to_string())
        });
        assert_eq!(stack, "stack-2");
    }

    #[test]
    fn ownership_requires_prefix_and_matching_label() {
        let mut labels = HashMap::new();
        labels.insert(STACK_LABEL.to_string(), "stack-2".to_string());

        assert!(is_stack_container(
            "/xihe-ws-s2-ws_ws_1",
            Some(&labels),
            "xihe-ws-s2-ws_",
            "stack-2"
        ));
        assert!(!is_stack_container(
            "/xihe-ws-s2-ws_ws_1",
            Some(&labels),
            "xihe-workspace-ws_",
            "stack-2"
        ));
        assert!(!is_stack_container(
            "/xihe-ws-s2-ws_ws_1",
            Some(&labels),
            "xihe-ws-s2-ws_",
            "stack-1"
        ));

        // A container without the label belongs to stack-1 only.
        assert!(is_stack_container(
            "/xihe-workspace-ws_ws_1",
            None,
            CONTAINER_PREFIX_DEFAULT,
            "stack-1"
        ));
        assert!(!is_stack_container(
            "/xihe-workspace-ws_ws_1",
            None,
            CONTAINER_PREFIX_DEFAULT,
            "stack-2"
        ));
    }

    #[test]
    fn container_name_implementation_is_shared_with_executor() {
        // Both call sites must build the container name from one implementation.
        assert_eq!(
            crate::executor::WorkspaceExecutionRouter::container_name("ws_test"),
            container_name("ws_test")
        );
    }
}
