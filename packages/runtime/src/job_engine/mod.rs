//! Windows Process Job engine.
//!
//! Backend-neutral job ownership: every job runs inside its own Windows Job
//! Object (kill-on-close), output is captured into bounded files under the
//! Runtime state dir, and timeout / cancel / cleanup report explicit results.
//!
//! Contract: `spec/workspace/sandbox-backend.md` (process containment)
//! and `spec/workspace/execution-job.md` (job lifecycle). The engine returns the
//! shared engine types from [`types`] directly and never invents synonyms.
//!
//! The only `unsafe` code lives in the `sys` submodule.

#[cfg(windows)]
#[path = "win.rs"]
mod sys;
#[cfg(not(windows))]
#[path = "stub.rs"]
mod sys;

#[cfg(test)]
use std::collections::BTreeMap;
use std::collections::HashMap;
use std::fs;
#[cfg(test)]
use std::fs::File;
use std::io::Write;
use std::path::{Path, PathBuf};
use std::process::{Child, Stdio};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime};

#[cfg(test)]
use crate::process_guard::FilesystemPolicy;

mod output;
mod process;
mod types;

#[cfg(test)]
use output::pump_stream;
use output::{iso8601, read_output_file};
use process::{
    build_command, reap_child, sanitize_job_id, spawn_pump, spawn_sdk_watcher, spawn_watcher,
    spawn_with_bounded_retry, terminate_and_confirm, validate_cwd,
};
#[cfg(test)]
use process::{
    is_transient_spawn_error, path_is_within, process_creation_message, spawn_with_retry,
};
pub use types::*;

mod consts;
mod engine_impl_a;
mod engine_impl_b;
mod helpers;
mod state;
pub(crate) use consts::*;
pub(crate) use helpers::*;
pub use state::*;

#[cfg(windows)]
#[cfg(test)]
mod tests;
