//! HTTP 面按路由族拆分的模块树。
//!
//! `main.rs` 只保留 `AppState`、共享 statics、`build_app_router` 与启动序列；
//! 各族 handler 及其 `#[cfg(test)]` 模块在这里，经本模块重新导出给 `main.rs` 使用。

pub(crate) mod cancel;
pub(crate) mod checkpoint;
pub(crate) mod checkpoint_env;
pub(crate) mod cors;
pub(crate) mod diagnostics;
pub(crate) mod errors;
pub(crate) mod health;
pub(crate) mod internal;
pub(crate) mod lease;
pub(crate) mod log_filter;
pub(crate) mod mcp_tools;
pub(crate) mod middleware_request_id;
pub(crate) mod process;
pub(crate) mod reaper;
pub(crate) mod run;
pub(crate) mod workspace;
