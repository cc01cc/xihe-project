// This module is compiled into the **bin** crate (declared in `main.rs`), not the
// `xihe_runtime` lib crate, so the event-key SSOT is reached by crate name —
// `crate::event_keys` would not resolve here.
pub(crate) use axum::body::{Body, to_bytes};
pub(crate) use axum::{
    Json,
    extract::{Path, Query, State},
    http::StatusCode,
};
pub(crate) use serde::{Deserialize, Serialize};
pub(crate) use serde_json::Value;
pub(crate) use std::sync::Arc;
pub(crate) use tracing::warn;

pub(crate) use crate::AppState;
pub(crate) use xihe_runtime::{error::RuntimeError, fs};
mod handlers;
mod helpers;
mod resolve;
mod types;
pub use handlers::*;
pub(crate) use helpers::*;
pub(crate) use resolve::*;
pub use types::*;

mod event_spool;

pub(crate) use event_spool::{
    report_workspace_event_attributed, report_workspace_snapshot_required,
    start_workspace_event_spool,
};

#[cfg(test)]
mod event_contract_tests;

// ---- Tests ----

#[cfg(test)]
mod tests;
