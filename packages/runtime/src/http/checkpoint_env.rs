//! checkpoint 启动期环境解析（自 `main.rs` 原样搬移，task-1262 刀 8）。
//!
//! 含宿主根、存储模式、GC 开关与嵌套仓策略四个 `run()` 启动期读取器。
//! 只是 env → 配置的映射，不承载路由；函数体零改动。

use std::path::PathBuf;

use xihe_runtime::checkpoint::{CheckpointStorageMode, NestedRepoPolicy};
use xihe_runtime::storage;

/// Host root for the Run-checkpoint shadow repositories. Mirrors the hydrate
/// contract: `XIHE_WORKSPACE_HOST_ROOT` is the only source; a relative legacy
/// value is absolutized once, and the fallback keeps a misconfigured process
/// from writing to an absolute system path.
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

/// P1 dual-write configuration. `git` is the default and must not create a
/// store; `dual` requires a valid store and fails startup on bad VERSION.
pub(crate) fn runtime_checkpoint_storage(
    host_root: &std::path::Path,
) -> anyhow::Result<(CheckpointStorageMode, PathBuf)> {
    let raw = std::env::var("XIHE_CHECKPOINT_STORAGE").unwrap_or_else(|_| "git".to_string());
    let mode = CheckpointStorageMode::parse(&raw)
        .map_err(|error| anyhow::anyhow!("invalid XIHE_CHECKPOINT_STORAGE: {error}"))?;
    if mode == CheckpointStorageMode::Self_ {
        let environment = std::env::var("XIHE_ENV")
            .unwrap_or_default()
            .to_ascii_lowercase();
        if environment != "dev" && environment != "staging" {
            anyhow::bail!("SELF_MODE_FORBIDDEN: self mode requires XIHE_ENV=dev|staging");
        }
        if std::env::var("XIHE_CHECKPOINT_SELF_ACK").as_deref() != Ok("1") {
            anyhow::bail!("SELF_ACK_REQUIRED: set XIHE_CHECKPOINT_SELF_ACK=1 to enable self mode");
        }
    }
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

/// Nested-repository capture policy (PLAN-0361). Default `flatten` (L1): nested
/// repositories are captured file-by-file and restorable. `opaque` restores the
/// legacy PLAN-0338 gitlink behavior; `reject` refuses such captures with an
/// explicit `NESTED_REPO_LIMIT` degraded reason.
///
/// `XIHE_CHECKPOINT_NESTED_POLICY` is the only selector. The retired
/// `XIHE_CHECKPOINT_REJECT_NESTED_REPOS` is warned about once and then ignored;
/// it must never override the new policy.
pub(crate) fn runtime_checkpoint_nested_repo_policy() -> NestedRepoPolicy {
    warn_retired_reject_nested_repos();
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

/// Emits exactly one deprecation warning per process when the retired switch is
/// still present, then ignores its value.
fn warn_retired_reject_nested_repos() {
    static WARNED: std::sync::Once = std::sync::Once::new();
    let present = std::env::var_os("XIHE_CHECKPOINT_REJECT_NESTED_REPOS").is_some();
    if present {
        WARNED.call_once(|| {
            tracing::warn!(
                "XIHE_CHECKPOINT_REJECT_NESTED_REPOS is retired; set XIHE_CHECKPOINT_NESTED_POLICY=reject|flatten|opaque instead"
            );
        });
    }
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
    fn retired_reject_switch_is_ignored_and_new_policy_wins() {
        let retired_only = with_env(
            &[
                ("XIHE_CHECKPOINT_REJECT_NESTED_REPOS", Some("true")),
                ("XIHE_CHECKPOINT_NESTED_POLICY", None),
            ],
            runtime_checkpoint_nested_repo_policy,
        );
        assert_eq!(retired_only, NestedRepoPolicy::Flatten);

        let new_wins = with_env(
            &[
                ("XIHE_CHECKPOINT_REJECT_NESTED_REPOS", Some("true")),
                ("XIHE_CHECKPOINT_NESTED_POLICY", Some("opaque")),
            ],
            runtime_checkpoint_nested_repo_policy,
        );
        assert_eq!(new_wins, NestedRepoPolicy::Opaque);

        let reject = with_env(
            &[
                ("XIHE_CHECKPOINT_REJECT_NESTED_REPOS", None),
                ("XIHE_CHECKPOINT_NESTED_POLICY", Some("reject")),
            ],
            runtime_checkpoint_nested_repo_policy,
        );
        assert_eq!(reject, NestedRepoPolicy::Reject);
    }
}
