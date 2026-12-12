//! workspace 生命周期路由族。
//!
//! 含 create / status / materialize / release / delete / imports（start / status / cancel）、
//! source-directory 列举，以及该族的请求/响应类型。
//! 契约见 `spec/workspace/lifecycle.md` 与 `spec/workspace/working-root-model.md`。

pub(crate) use std::sync::Arc;

pub(crate) use axum::Json as AxumJson;
pub(crate) use axum::extract::{Path, State};
pub(crate) use axum::http::StatusCode;
pub(crate) use serde::{Deserialize, Serialize};

pub(crate) use xihe_runtime::backend::SandboxHandle;
pub(crate) use xihe_runtime::error::RuntimeError;
pub(crate) use xihe_runtime::storage;

pub(crate) use crate::AppState;
pub(crate) use crate::C0_RUN_ID;
pub(crate) use crate::import_job::{ImportRequest, list_source_directory};
pub(crate) use crate::runtime_problem;
mod materialize;
mod mutate;
mod requests;
mod status;
pub(crate) use materialize::*;
pub(crate) use mutate::*;
pub(crate) use requests::*;
pub(crate) use status::*;
