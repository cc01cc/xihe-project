//! Workspace-event spool and delivery split out of `ws_file_handler.rs`.

pub(crate) use std::collections::HashMap;
pub(crate) use std::path::{Path as FsPath, PathBuf};
pub(crate) use std::sync::{Arc, OnceLock};
pub(crate) use std::time::{Duration, Instant};

pub(crate) use percent_encoding::{AsciiSet, CONTROLS, utf8_percent_encode};
pub(crate) use serde::{Deserialize, Serialize};
pub(crate) use tokio::io::AsyncWriteExt;
pub(crate) use tokio::sync::Mutex as AsyncMutex;
pub(crate) use tracing::warn;
pub(crate) use xihe_runtime::event_keys::{FILE_CHANGED, SNAPSHOT_REQUIRED};
mod deliver;
mod impls;
mod paths;
mod report;
pub(crate) use deliver::*;
pub(crate) use impls::*;
pub(crate) use paths::*;
pub(crate) use report::*;

pub(crate) static EVENT_CLIENT: OnceLock<reqwest::Client> = OnceLock::new();

pub(crate) static WORKSPACE_EVENT_SPOOL: OnceLock<Arc<WorkspaceEventSpool>> = OnceLock::new();

pub(crate) static WORKSPACE_EVENT_RETRY_STARTED: OnceLock<()> = OnceLock::new();

pub(crate) const WORKSPACE_EVENT_SPOOL_DEFAULT_CAPACITY: usize = 1024;

pub(crate) const WORKSPACE_EVENT_RETRY_INTERVAL: Duration = Duration::from_secs(1);

pub(crate) const WORKSPACE_EVENT_RETRY_MAX: Duration = Duration::from_secs(30);

pub(crate) const PATH_SEGMENT_ENCODE_SET: &AsciiSet = &CONTROLS
    .add(b' ')
    .add(b'"')
    .add(b'#')
    .add(b'%')
    .add(b'/')
    .add(b'?')
    .add(b'\\');
