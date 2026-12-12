//! MXC job adapter.
//!
//! Translates a route-level request into a `LaunchPlan`. The production path
//! executes the policy in-process through `mxc-sdk` (`LaunchPlan::mxc_sdk`);
//! `program` is a diagnostic placeholder, not a requirement that `wxc-exec.exe`
//! exists. The engine owns whichever launcher the plan selects; this module only
//! assembles the policy and never leaks the artifact path upward.

pub(crate) use std::collections::BTreeMap;
pub(crate) use std::collections::BTreeSet;
pub(crate) use std::path::{Path, PathBuf};

pub(crate) use crate::hydrate::{IsolationMode, ResolvedRoots, RootAccess};
pub(crate) use crate::job_engine::{JobEngineError, LaunchPlan};
pub(crate) use crate::process_guard::{
    FilesystemPolicy, MxcEnvError, MxcPolicyRequest, build_mxc_policy_checked, resolve_mxc_env,
};
mod grants;
mod request;
pub use grants::*;
pub use request::*;

#[cfg(test)]
mod tests;
