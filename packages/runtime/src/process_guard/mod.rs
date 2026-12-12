//! v1 process backend contract and Windows capability probing.
//!
//! The probe is deliberately separate from process launch. Every launch repeats
//! the probe so a stale CP preflight cannot bypass Runtime's fail-closed gate.

pub(crate) use std::collections::BTreeMap;
pub(crate) use std::path::{Path, PathBuf};
#[cfg(windows)]
pub(crate) use std::process::Stdio;
#[cfg(windows)]
pub(crate) use std::sync::Arc;
#[cfg(windows)]
pub(crate) use std::time::Duration;

pub(crate) use serde::{Deserialize, Serialize};

pub(crate) use crate::error::{Result, RuntimeError};
mod consts;
mod diag_ops;
mod exec;
mod terminate;
mod types;
pub use consts::*;
pub use diag_ops::*;
pub use exec::*;
pub(crate) use terminate::*;
pub use types::*;

mod capture;

mod policy;

#[cfg(windows)]
use capture::{CappedCapture, capture_capped, read_capped_blocking};

#[cfg(test)]
pub use policy::build_mxc_policy_for_test as build_mxc_policy;

pub use policy::{
    MxcEnvError, MxcPolicyRequest, SANDBOX_ENV_ALLOWLIST, build_mxc_policy_checked,
    quote_windows_argument, resolve_mxc_env,
};

/// Regression seam (compiled into **test builds on Windows only**).
///
/// Why a seam and not a `taskkill` shim: the shim worked by placing a file next to the executable so
/// `CreateProcess` resolved it first (search-order #1). That ties the fixture to the build directory
/// and breaks on another machine, so it stays an investigation tool, never a test fixture.
/// `cfg(test)` also means the production binaries do not contain this code at all (it is not
/// "compiled but disabled").
///
/// Anti-crosstalk: `take()` is one-shot and the guard clears the slot on drop (also on panic), so a
/// concurrently running test that reaches this seam can only ever observe "no injection".
#[path = "test_seam.rs"]
#[cfg(all(test, windows))]
mod test_seam;

#[cfg(windows)]
mod probe;

#[cfg(not(windows))]
mod probe_stub;

#[cfg(windows)]
use probe::probe_mxc;

#[cfg(not(windows))]
use probe_stub::probe_mxc;

// Only the in-module tests drive these two directly.
#[cfg(all(test, windows))]
use probe::{MxcProbeCommandFailure, run_mxc_probe_command};

#[cfg(test)]
mod tests;
