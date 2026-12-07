//! Split out of `process_guard.rs` to keep the file-size gate green.

use std::collections::BTreeMap;
use std::path::PathBuf;
use std::time::Duration;

use super::{BackendCapabilitySnapshot, CONTRACT_VERSION, DirectAttachProbeRequest};

include!("tests_guard.rs");
