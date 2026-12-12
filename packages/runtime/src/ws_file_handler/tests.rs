//! Split out of `ws_file_handler.rs` to keep the file-size gate green.

use super::*;
use crate::AppState;
use std::sync::Arc;
use std::sync::atomic::AtomicBool;
use tempfile::TempDir;
use tokio::sync::Mutex;
use tokio::task::JoinHandle;
use xihe_runtime::executor::WorkspaceExecutionRouter;
use xihe_runtime::gateway::WorkspaceRegistry;
use xihe_runtime::hydrate::{ExecutionSpecClient, WorkspaceEnsurer};
use xihe_runtime::workspace::WorkspaceManager;

include!("tests_handlers.rs");
include!("tests_handlers_b.rs");
