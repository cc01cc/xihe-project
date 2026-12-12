pub(crate) use std::collections::HashMap;
pub(crate) use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
pub(crate) use std::sync::atomic::{AtomicU64, Ordering};
pub(crate) use std::sync::{Arc, Mutex};
pub(crate) use std::time::{Duration, Instant};

pub(crate) use crate::outbound_proxy::SystemProxy;
pub(crate) use reqwest::{Client, StatusCode, Url, redirect::Policy};
pub(crate) use serde_json::{Value, json};
pub(crate) use thiserror::Error;
pub(crate) use tokio_util::sync::CancellationToken;
mod connector;
mod net;
mod sse;
mod types;
mod validate;
pub use connector::*;
pub(crate) use net::*;
pub(crate) use sse::*;
pub use types::*;
pub use validate::*;

#[cfg(test)]
mod tests;

#[cfg(test)]
#[cfg(test)]
mod classify_send_error_tests;
