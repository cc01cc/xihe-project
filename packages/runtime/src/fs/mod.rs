// PDF text extraction
// Base64 encoding for binary files
pub(crate) use std::path::{Component, Path, PathBuf};

pub(crate) use chrono::{DateTime, Utc};
pub(crate) use globset::Glob;
pub(crate) use ignore::Walk;
pub(crate) use ignore::WalkBuilder;
pub(crate) use notify::Watcher;
pub(crate) use regex::Regex;
pub(crate) use rmcp::schemars;
pub(crate) use serde::{Deserialize, Serialize};
#[cfg(unix)]
pub(crate) use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
#[cfg(unix)]
pub(crate) use tokio::net::UnixStream;
pub(crate) use walkdir::WalkDir;

pub(crate) use pdf_extract;

pub(crate) use base64::Engine;

pub(crate) use crate::error::{Result, RuntimeError};
mod patches;
mod paths;
mod service;
mod types;
pub use patches::*;
pub use paths::*;
pub use service::*;
pub use types::*;

mod root_boundary;

use root_boundary::reject_malformed_root_id;

pub use root_boundary::{RootBoundary, select_root_boundary};

#[cfg(target_os = "linux")]
use rustix::fs as rustix_fs;

mod ops;

mod search;

// Implementations live in the submodules above; re-export the same names so
// every `crate::fs::*` call site stays untouched.
pub use ops::{
    EditFileRequest, EditFileResult, ReadFileRangeRequest, ReadFileRangeResult, copy_file,
    delete_directory, delete_file, edit_file, edit_file_checked, extract_pdf_text, mkdir,
    move_file, read_file, read_file_range, write_file, write_file_binary, write_file_checked,
};

pub use search::{
    get_file_info, glob_files, grep_files, list_directory, search_files, watch_directory,
};

#[cfg(test)]
mod tests;
