//! process / job 路由族。
//!
//! 含 Workspace job 的 status/output/cancel/cleanup/capabilities/start、直连 job 的启动与
//! 上下文推导、job 快照与输出的 CP 投影，以及该族的请求类型。
//! 契约见 `spec/workspace/execution-job.md`。

pub(crate) use std::sync::Arc;

pub(crate) use axum::Json as AxumJson;
pub(crate) use axum::extract::{Path, State};
pub(crate) use axum::http::StatusCode;
pub(crate) use serde::Deserialize;

pub(crate) use xihe_runtime::error::RuntimeError;
pub(crate) use xihe_runtime::job_engine::{CancelOutcome, JobEngineError, JobSnapshot, JobStatus};
pub(crate) use xihe_runtime::process_guard;
pub(crate) use xihe_runtime::process_guard::DirectAttachProbeRequest;

pub(crate) use crate::AppState;
pub(crate) use crate::runtime_problem;
mod direct;
mod handlers;
mod projections;
mod start;
mod types;
pub(crate) use direct::*;
pub(crate) use handlers::*;
pub(crate) use projections::*;
pub(crate) use start::*;
pub use types::*;
