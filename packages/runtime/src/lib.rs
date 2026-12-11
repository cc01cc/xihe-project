pub mod backend;
pub mod build_info;
pub mod call_scope;
pub mod channel;
pub mod channel_proto;
pub mod checkpoint;
pub mod checkpoint_api;
pub mod checkpoint_revert;
pub mod checkpoint_revert_api;
pub mod checkpoint_store;
pub mod device;
pub mod dotenv_loader;
pub mod environment;
pub mod error;
pub mod event_keys;
pub mod executor;
pub mod fetch;
pub mod file_worker;
pub mod fs;
pub mod gateway;
pub mod heartbeat;
pub mod hydrate;
pub mod job_engine;
pub mod job_host_adapter;
pub mod job_mxc_adapter;
pub mod job_policy;
pub mod lifecycle;
pub mod log_redact;
pub mod mcp_protocol;
pub mod mcp_session;
pub mod mxc_install;
pub mod mxc_sdk;
pub mod nested_repo_kind;
pub mod observability;
pub mod outbound_proxy;
pub mod plugin;
pub mod process_guard;
pub mod remote_mcp;
pub mod request_id;
pub mod run_lease;
pub mod run_scope;
pub mod runtime_auth;
pub mod sandbox;
pub mod security_defaults;
pub mod storage;
pub mod tool_timeout;
pub mod workspace;

pub mod terminal;

/// SIMD-accelerated standard base64 engine (base64 0.23 `simd-unsafe`,
/// default-on). `Simd` selects AVX2/NEON at runtime and falls back to the
/// scalar `GeneralPurpose` engine when unavailable, so it is safe on any
/// x86_64/aarch64 host. Output is byte-identical to `general_purpose::STANDARD`.
pub static BASE64_STANDARD_ENGINE: std::sync::LazyLock<base64::engine::simd::Simd> =
    std::sync::LazyLock::new(|| {
        base64::engine::simd::Simd::standard(base64::engine::general_purpose::PAD)
    });

#[cfg(test)]
mod tests {
    #[test]
    fn smoke_test_error_module() {
        let _ = crate::error::RuntimeError::Timeout {
            detail: "smoke".to_string(),
        };
    }

    #[test]
    fn smoke_test_fs_types() {
        let info = crate::fs::FileInfo {
            name: "test.txt".into(),
            path: "test.txt".into(),
            is_dir: false,
            is_symlink: false,
            size: 100,
            modified: "now".into(),
            created: None,
        };
        assert_eq!(info.name, "test.txt");
    }

    #[test]
    fn smoke_test_sandbox_types() {
        let result = crate::sandbox::CommandResult {
            stdout: "out".into(),
            stderr: "err".into(),
            exit_code: 0,
            success: true,
            artifact_id: None,
            stdout_truncated: false,
            stderr_truncated: false,
        };
        assert!(result.success);
    }
}
