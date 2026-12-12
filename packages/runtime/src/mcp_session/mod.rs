//! stdio MCP 会话承载：windows-host / windows-mxc 都走宿主长驻子进程。
//! Docker MCP 不受支持：没有 host fallback，也没有容器执行分支。
//!
//! 规范：`spec/session/mcp-session.md`。
//! 要点：`(workspace, serverId)` 一条会话；非 TTY；换行分隔 JSON-RPC；v1 FIFO 单飞；
//! 预算 3 次 + 退避 1/5/15s + 冷却 5 分钟（半开）；终止先关 stdin，
//! 超时后按宿主 PID 杀整棵进程树。

pub(crate) use std::collections::{HashMap, VecDeque};
pub(crate) use std::io::ErrorKind;
pub(crate) use std::path::PathBuf;
pub(crate) use std::sync::Arc;
pub(crate) use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

pub(crate) use serde::{Deserialize, Serialize};
pub(crate) use serde_json::Value;
pub(crate) use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
pub(crate) use tokio::sync::{RwLock, mpsc, oneshot, watch};
pub(crate) use tokio_util::sync::CancellationToken;
pub(crate) use tracing::{info, warn};

pub(crate) use crate::backend::Capability;
pub(crate) use crate::error::{Result, RuntimeError};
mod consts;
mod helpers;
mod state;
pub use consts::*;
pub(crate) use helpers::*;
pub use state::*;
mod driver_a;
mod driver_b;
mod manager_a;
mod manager_b;

mod fetch;

mod host_env;

mod lane;

mod match_response;

mod policy;

mod split_lines;

pub use fetch::fetch_stdio_specs;

use host_env::mcp_host_env;

#[cfg(test)]
use host_env::mcp_host_env_from;

pub use lane::McpExecutionLane;

pub use match_response::match_response;

pub use policy::{PolicyOutcome, RestartPolicy};

pub use split_lines::split_complete_lines;

/// 响应配对：仅当帧含 `id` 且与请求 id 一致时视为响应；无 id（通知）不计数。
#[cfg(test)]
#[cfg(test)]
mod tests;
