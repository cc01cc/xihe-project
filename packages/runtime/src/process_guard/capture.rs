//! Capped output capture split out of `process_guard.rs`.

use std::time::Duration;

use super::{DEFAULT_OUTPUT_CAP_BYTES, RuntimeError};
use crate::error::Result;

pub(super) fn read_capped_blocking<R: std::io::Read>(mut reader: R, cap: usize) -> (Vec<u8>, bool) {
    let mut collected: Vec<u8> = Vec::with_capacity(cap.min(16 * 1024));
    let mut buffer = [0u8; 16 * 1024];
    let mut truncated = false;
    loop {
        match reader.read(&mut buffer) {
            Ok(0) => break,
            Ok(read) => {
                let remaining = cap.saturating_sub(collected.len());
                if remaining == 0 {
                    truncated = true;
                    continue;
                }
                let take = read.min(remaining);
                collected.extend_from_slice(&buffer[..take]);
                if take < read || collected.len() >= cap {
                    truncated = true;
                }
            }
            Err(error) => {
                tracing::warn!(error = %error, "MXC SDK capped capture read failed");
                break;
            }
        }
    }
    (collected, truncated)
}

#[cfg_attr(not(windows), allow(dead_code))]
pub(super) struct CappedCapture {
    pub(super) exit_code: Option<i32>,
    pub(super) stdout: String,
    pub(super) stderr: String,
    pub(super) stdout_truncated: bool,
    pub(super) stderr_truncated: bool,
}

#[cfg_attr(not(windows), allow(dead_code))]
/// Waits for the child with a deadline while capturing both streams under a
/// per-stream cap; the remainder is drained (never buffered) and flagged.
pub(super) async fn capture_capped(
    child: &mut tokio::process::Child,
    timeout_ms: u64,
    output_limit_bytes: Option<u64>,
    label: &str,
) -> Result<CappedCapture> {
    let cap = output_limit_bytes
        .unwrap_or(DEFAULT_OUTPUT_CAP_BYTES)
        .max(1024) as usize;
    let stdout_task = child
        .stdout
        .take()
        .map(|stream| tokio::spawn(read_capped(stream, cap)));
    let stderr_task = child
        .stderr
        .take()
        .map(|stream| tokio::spawn(read_capped(stream, cap)));
    let status = tokio::select! {
        result = child.wait() => result.map_err(RuntimeError::Io)?,
        _ = tokio::time::sleep(Duration::from_millis(timeout_ms)) => {
            return Err(RuntimeError::ProcessTimeout {
                detail: format!("{label} exceeded {timeout_ms}ms"),
            });
        }
    };
    let (stdout, stdout_truncated) = match stdout_task {
        Some(task) => task.await.unwrap_or_default(),
        None => (Vec::new(), false),
    };
    let (stderr, stderr_truncated) = match stderr_task {
        Some(task) => task.await.unwrap_or_default(),
        None => (Vec::new(), false),
    };
    Ok(CappedCapture {
        exit_code: status.code(),
        stdout: String::from_utf8_lossy(&stdout).into_owned(),
        stderr: String::from_utf8_lossy(&stderr).into_owned(),
        stdout_truncated,
        stderr_truncated,
    })
}

#[cfg_attr(not(windows), allow(dead_code))]
/// Reads up to `cap` bytes, then keeps draining so the child never blocks.
async fn read_capped<R: tokio::io::AsyncRead + Unpin>(
    mut reader: R,
    cap: usize,
) -> (Vec<u8>, bool) {
    use tokio::io::AsyncReadExt;

    let mut collected: Vec<u8> = Vec::with_capacity(cap.min(16 * 1024));
    let mut buffer = [0u8; 16 * 1024];
    let mut truncated = false;
    loop {
        match reader.read(&mut buffer).await {
            Ok(0) => break,
            Ok(read) => {
                let remaining = cap.saturating_sub(collected.len());
                if remaining == 0 {
                    truncated = true;
                    continue;
                }
                let take = read.min(remaining);
                collected.extend_from_slice(&buffer[..take]);
                if take < read || collected.len() >= cap {
                    truncated = true;
                }
            }
            Err(error) => {
                tracing::warn!(error = %error, "PLAN-0379: capped capture read failed");
                break;
            }
        }
    }
    (collected, truncated)
}
