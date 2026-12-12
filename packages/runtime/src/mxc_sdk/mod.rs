//! In-process `mxc-sdk` execution and PTY adapter.
//!
//! The Runtime does not spawn `wxc-exec.exe` for MXC jobs. The existing
//! policy builder still owns the exact-JSON policy; this module only transports
//! that document into `mxc_sdk::v1::dev` and maps the SDK result back into the
//! Runtime's stable job vocabulary.
//!
//! `isolation_session` is an explicit Cargo feature. When it is absent this
//! module reports `MXC_SDK_UNAVAILABLE` (never a silent exe fallback).

#[cfg(windows)]
pub(crate) use std::io::{Read, Write};
pub(crate) use std::path::Path;
#[cfg(windows)]
pub(crate) use std::sync::{Arc, Mutex};

pub(crate) use crate::job_engine::{MxcContainment, MxcSdkPlan};
mod capability;
mod consts;
mod containment;
mod job_process;
mod pty;
mod session;
mod terminal_impl;
pub use capability::*;
pub use consts::*;
pub use containment::*;
pub use job_process::*;
pub use pty::*;
pub use session::*;

#[cfg(test)]
mod tests;
