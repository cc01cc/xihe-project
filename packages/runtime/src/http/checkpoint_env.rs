//! checkpoint 启动期环境解析。
//!
//! 含宿主根、存储模式、GC 开关与嵌套仓策略四个 `run()` 启动期读取器。
//! 只是 env → 配置的映射，不承载路由。

use std::path::PathBuf;

use xihe_runtime::checkpoint::{CheckpointStorageMode, NestedRepoPolicy};
use xihe_runtime::storage;

/// Host root for the Run-checkpoint shadow repositories. Mirrors the hydrate
/// contract: `XIHE_WORKSPACE_HOST_ROOT` is the only source; a relative value is
/// absolutized once, and the fallback keeps a misconfigured process from
/// writing to an absolute system path.
pub(crate) fn runtime_checkpoint_host_root() -> PathBuf {
    match storage::host_root_from_env() {
        Ok(root) => root,
        Err(detail) => {
            let fallback = storage::absolutize_path(std::path::Path::new(".xihe-workspaces"));
            tracing::warn!(
                %detail,
                resolved = %fallback.display(),
                "XIHE_WORKSPACE_HOST_ROOT is not configured; Run checkpoints resolve against the process-local .xihe-workspaces"
            );
            fallback
        }
    }
}

/// Checkpoint storage selection. `self` is the default: the checkpoint store is
/// the primary path and the git shadow is a best-effort backup. `git` is the
/// explicit-only mode that never opens or creates a store (rollback or
/// inspection of history that only lives in a pre-store shadow repository).
///
/// There is deliberately no environment or acknowledgement gate on `self`: it
/// is the primary path, so a production boot must not have to opt into it twice.
pub(crate) fn runtime_checkpoint_storage(
    host_root: &std::path::Path,
) -> anyhow::Result<(CheckpointStorageMode, PathBuf)> {
    let raw = std::env::var("XIHE_CHECKPOINT_STORAGE").unwrap_or_else(|_| "self".to_string());
    let mode = CheckpointStorageMode::parse(&raw)
        .map_err(|error| anyhow::anyhow!("invalid XIHE_CHECKPOINT_STORAGE: {error}"))?;
    let store_root = match std::env::var("XIHE_CHECKPOINT_STORE_PATH") {
        Ok(value) if !value.trim().is_empty() => PathBuf::from(value),
        _ => host_root.join(".xihe-store"),
    };
    Ok((mode, store_root))
}

pub(crate) fn runtime_checkpoint_gc_enabled() -> anyhow::Result<bool> {
    match std::env::var("XIHE_CHECKPOINT_GC")
        .unwrap_or_else(|_| "auto".to_string())
        .to_ascii_lowercase()
        .as_str()
    {
        "auto" => Ok(true),
        "off" => Ok(false),
        other => anyhow::bail!("invalid XIHE_CHECKPOINT_GC: {other:?} (expected auto|off)"),
    }
}

/// Nested-repository capture policy. Default `flatten`: nested repositories are
/// captured file-by-file and restorable. `opaque` records a gitlink only;
/// `reject` refuses such captures with an explicit `NESTED_REPO_LIMIT` degraded
/// reason.
///
/// `XIHE_CHECKPOINT_NESTED_POLICY` is the only selector.
pub(crate) fn runtime_checkpoint_nested_repo_policy() -> NestedRepoPolicy {
    if let Ok(value) = std::env::var("XIHE_CHECKPOINT_NESTED_POLICY") {
        match value.trim().to_ascii_lowercase().as_str() {
            "opaque" => return NestedRepoPolicy::Opaque,
            "reject" => return NestedRepoPolicy::Reject,
            "flatten" | "" => {}
            other => {
                tracing::warn!(
                    value = other,
                    "unknown XIHE_CHECKPOINT_NESTED_POLICY; using default flatten"
                );
            }
        }
    }

    NestedRepoPolicy::Flatten
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Env mutation is serialized: set_var is unsafe in Rust 2024 and the
    /// variables are process-global.
    static ENV_LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());

    #[allow(unsafe_code)]
    fn with_env<T>(pairs: &[(&str, Option<&str>)], f: impl FnOnce() -> T) -> T {
        let _guard = ENV_LOCK.lock().expect("checkpoint env test lock");
        let mut previous = Vec::new();
        for (key, value) in pairs {
            previous.push((*key, std::env::var_os(key)));
            // SAFETY: the lock serializes all env mutation in this test module.
            unsafe {
                match value {
                    Some(value) => std::env::set_var(key, value),
                    None => std::env::remove_var(key),
                }
            }
        }
        let result = f();
        for (key, value) in previous {
            // SAFETY: same lock; restores the exact pre-test value.
            unsafe {
                match value {
                    Some(value) => std::env::set_var(key, value),
                    None => std::env::remove_var(key),
                }
            }
        }
        result
    }

    #[test]
    fn checkpoint_storage_defaults_to_self_without_env_or_ack_gate() {
        let host_root = std::path::Path::new("host-root");
        let (mode, store_root) = with_env(
            &[
                ("XIHE_CHECKPOINT_STORAGE", None),
                ("XIHE_ENV", Some("prod")),
                ("XIHE_CHECKPOINT_SELF_ACK", None),
                ("XIHE_CHECKPOINT_STORE_PATH", None),
            ],
            || runtime_checkpoint_storage(host_root).expect("default storage"),
        );
        assert_eq!(mode, CheckpointStorageMode::Self_);
        assert_eq!(store_root, host_root.join(".xihe-store"));
    }

    #[test]
    fn checkpoint_storage_git_stays_an_explicit_option_without_a_gate() {
        let (mode, _) = with_env(
            &[("XIHE_CHECKPOINT_STORAGE", Some("git")), ("XIHE_ENV", None)],
            || runtime_checkpoint_storage(std::path::Path::new("host-root")).expect("git storage"),
        );
        assert_eq!(mode, CheckpointStorageMode::Git);
    }

    #[test]
    fn checkpoint_storage_rejects_the_removed_dual_mode() {
        let error = with_env(&[("XIHE_CHECKPOINT_STORAGE", Some("dual"))], || {
            runtime_checkpoint_storage(std::path::Path::new("host-root"))
                .expect_err("dual was removed")
        });
        assert!(error.to_string().contains("git|self"), "{error}");
    }

    #[test]
    fn nested_policy_selector_wins() {
        let opaque = with_env(
            &[("XIHE_CHECKPOINT_NESTED_POLICY", Some("opaque"))],
            runtime_checkpoint_nested_repo_policy,
        );
        assert_eq!(opaque, NestedRepoPolicy::Opaque);

        let reject = with_env(
            &[("XIHE_CHECKPOINT_NESTED_POLICY", Some("reject"))],
            runtime_checkpoint_nested_repo_policy,
        );
        assert_eq!(reject, NestedRepoPolicy::Reject);
    }
}
