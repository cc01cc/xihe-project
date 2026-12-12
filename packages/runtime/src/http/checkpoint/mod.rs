//! checkpoint / git / nested-repo 路由族。
//!
//! 含 capture/gc/cleanup、revert preview/execute、blob 读取、workspace git status/diff/log/facts、
//! nested-repo 判定与分类，以及该族的请求类型与 CP 投影函数。
//! 契约见 `spec/workspace/storage-checkpoint.md`。

pub(crate) use std::sync::Arc;

pub(crate) use axum::Json as AxumJson;
pub(crate) use axum::body::Bytes;
pub(crate) use axum::extract::rejection::QueryRejection;
pub(crate) use axum::extract::{Path, Query, RawQuery, State};
pub(crate) use axum::http::StatusCode;
pub(crate) use axum::response::{IntoResponse, Response};
pub(crate) use serde::{Deserialize, Serialize};

pub(crate) use xihe_runtime::checkpoint::{GIT_LOG_DEFAULT_LIMIT, WorkspaceGitFacts};
pub(crate) use xihe_runtime::checkpoint_api::{CaptureFailure, CleanupFailure, GcFailure};
pub(crate) use xihe_runtime::checkpoint_revert_api::{
    BlobFailure, GitStatusFailure, RestoreFailure,
};

pub(crate) use crate::AppState;
pub(crate) use xihe_runtime::checkpoint_api::C0_RUN_ID;
mod git;
mod handlers;
mod problems;
mod requests;
pub(crate) use git::*;
pub(crate) use handlers::*;
pub(crate) use problems::*;
pub use requests::*;

#[cfg(test)]
mod routes_tests_a;

#[cfg(test)]
mod routes_tests_b;

#[cfg(test)]
mod support;

#[cfg(test)]
mod workspace_facts_tests {
    use super::facts_env_half;

    // Value-source table: docker reports the three container facts.
    #[test]
    fn docker_mode_reports_container_facts() {
        let (cwd, platform, shell) = facts_env_half(Some("docker"));
        assert_eq!(cwd.as_deref(), Some("/workspace"));
        assert_eq!(platform.as_deref(), Some("linux"));
        assert_eq!(shell.as_deref(), Some("xihe-shell"));
    }

    // host/mxc: never leak a host-absolute cwd; no shell layer; platform is
    // the real execution face (std::env::consts::OS of this Runtime).
    #[test]
    fn host_modes_never_report_cwd_or_shell() {
        for mode in ["windows-host", "windows-mxc"] {
            let (cwd, platform, shell) = facts_env_half(Some(mode));
            assert_eq!(cwd, None, "{mode} must not report cwd");
            assert_eq!(shell, None, "{mode} has no shell layer");
            assert_eq!(platform.as_deref(), Some(std::env::consts::OS));
        }
    }

    // Unknown/absent mode (never materialized in this Runtime lifetime):
    // all three fields unknown — CP maps absent/null to env_status=unknown.
    #[test]
    fn unknown_mode_reports_all_unknown() {
        assert_eq!(facts_env_half(None), (None, None, None));
        assert_eq!(facts_env_half(Some("someday")), (None, None, None));
    }
}
