//! internal / MCP / remote-mcp 路由族。
//!
//! 含：远程 MCP 调用 handler 与其错误映射、stdio MCP 会话、workspace MCP 端点、
//! CP 的 MCP 配置轮询循环，以及该族的请求类型 `RemoteMcpCallRequest`。
//! 契约见 `spec/protocol/mcp.md` 与 `spec/session/mcp-session.md`。

pub(crate) use std::sync::Arc;
pub(crate) use std::time::Duration;

pub(crate) use axum::extract::State;
pub(crate) use axum::response::IntoResponse;
pub(crate) use axum::{Json as AxumJson, http::StatusCode};
pub(crate) use serde::Deserialize;

pub(crate) use tower::Service;
pub(crate) use xihe_runtime::error::RuntimeError;
pub(crate) use xihe_runtime::gateway::InstanceState;
pub(crate) use xihe_runtime::gateway::WorkspaceRegistry;
pub(crate) use xihe_runtime::hydrate::WorkspaceEnsurer;
pub(crate) use xihe_runtime::lifecycle::LifecycleState;
pub(crate) use xihe_runtime::mcp_session::StdioServerSpec;
pub(crate) use xihe_runtime::mcp_session::{self, McpSessionManager};
pub(crate) use xihe_runtime::remote_mcp::{
    RemoteMcpConnector, RemoteMcpError, RequestStateBinding, RequestStateStore,
    validate_endpoint_dns, validate_endpoint_with_allowlist,
};

pub(crate) use crate::AppState;
pub(crate) use crate::http_client;
pub(crate) use crate::runtime_problem;

pub(crate) use axum::extract::Path;
pub(crate) use axum::http::HeaderMap;

pub(crate) use crate::has_runtime_inbound_auth;
pub(crate) use crate::runtime_problem_with_header;

pub(crate) use crate::CURRENT_SESSION_ID;
pub(crate) use crate::CURRENT_WS_ID;
pub(crate) use crate::MCP_SERVICE;
pub(crate) use crate::REMOTE_REQUEST_STATES;
pub(crate) use crate::SESSION_HEADER;
mod call;
mod errors;
mod handlers;
mod stdio;
mod types;
pub(crate) use call::*;
pub(crate) use errors::*;
pub(crate) use handlers::*;
pub(crate) use stdio::*;
pub(crate) use types::*;
