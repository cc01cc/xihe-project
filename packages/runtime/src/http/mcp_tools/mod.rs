//! MCP 工具面：`#[tool_router]` / `#[tool_handler]` 实现与工具参数类型。
//!
//! 命名说明：这是 MCP 工具面而非 HTTP 路由族；与同目录下的路由族
//! （workspace / checkpoint / process / internal）分文件存放，便于区分。
//! 工具契约见 `spec/protocol/mcp.md`。

pub(crate) use std::borrow::Cow;
pub(crate) use std::sync::Arc;

pub(crate) use rmcp::handler::server::wrapper::Json;
pub(crate) use rmcp::handler::server::wrapper::Parameters;
pub(crate) use rmcp::model::{CallToolResult, ProtocolVersion};
pub(crate) use rmcp::{ServerHandler, tool, tool_handler, tool_router};

pub(crate) use xihe_runtime::error::RuntimeError;
pub(crate) use xihe_runtime::executor::WorkspaceExecutionRouter;
pub(crate) use xihe_runtime::fetch;
pub(crate) use xihe_runtime::fetch::WebFetchResult;
pub(crate) use xihe_runtime::fs;
pub(crate) use xihe_runtime::fs::{EditFileResult, FileInfo, ReadFileRangeResult};
pub(crate) use xihe_runtime::sandbox;
pub(crate) use xihe_runtime::sandbox::{CommandResult, SecurityProfile};
pub(crate) use xihe_runtime::tool_timeout;

pub(crate) use crate::browser_tools;
mod helpers;
mod runtime;
mod server_handler;
pub(crate) use helpers::*;
pub use runtime::*;
mod runtime_impl_a;
mod runtime_impl_b;
mod runtime_impl_c;

mod types;

pub(crate) use types::*;

#[cfg(test)]
mod tests;
