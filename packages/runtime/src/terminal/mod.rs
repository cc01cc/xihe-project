//! Independent terminal tool face.
//!
//! A terminal is a real MXC PTY (`spawn_with_pty`), never a one-shot command
//! disguised as a long-running shell. The manager only owns handles and
//! lifecycle; policy construction and SDK selection stay in `mxc_sdk`.

pub(crate) use std::collections::{HashMap, HashSet};
pub(crate) use std::sync::atomic::{AtomicBool, Ordering};
pub(crate) use std::sync::{Arc, Mutex};

pub(crate) use serde::{Deserialize, Serialize};

#[cfg(windows)]
pub(crate) use crate::mxc_sdk::MxcTerminal;
pub(crate) use crate::mxc_sdk::{
    IsolationSessionExecution, MxcSdkError, MxcSdkOutput, MxcTerminalOutput,
};
mod consts;
mod entry;
mod manager_impl;
mod misc;
mod types;
pub use consts::*;
pub use entry::*;
pub use misc::*;
pub use types::*;

#[cfg(test)]
mod tests;
