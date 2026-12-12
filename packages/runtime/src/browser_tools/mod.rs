//! Runtime 原生浏览工具面（最小切片）。
//!
//! 只暴露四个工具 —— `browser_navigate` / `browser_snapshot` / `browser_click` /
//! `browser_take_screenshot`。驱动是成熟 CDP 客户端 `chromiumoxide`，不写自研
//! 浏览器协议层；点击 / 快照的 ref 表示是薄薄一层 DOM 标注（`data-xihe-ref`），
//! 属于「工具面语义」而不是第二套浏览器实现。
//!
//! 安全口径（与 CP `PolicyEngine` 的 ASK 地板配套）：
//! - 浏览器跑在**宿主**（MXC 之外），默认不隔离；产品文案不得宣称安全边界。
//! - 只允许 `http` / `https`，并按 instance-level origin allowlist 校验；
//!   `file:` / `about:` / `chrome:` 一律拒（`BROWSER_ORIGIN_BLOCKED`）。
//!   allowlist 为空或保存文件不可读 ⇒ 全部拒。
//! - Launcher 首装注入 loopback-only env 默认值；设置页保存的
//!   `runtime-state/browser-tools/allowed-origins.json` 优先于 env，并在每次调用时重读。
//! - 失败一律带稳定错误码前缀，UI/审计可以解析，不允许静默变「没有工具」。
//! - 截图只落 artifact 文件并回引用 + 缩略预览，原始 PNG 不进模型/durable。

pub(crate) use std::collections::HashMap;
pub(crate) use std::fs;
pub(crate) use std::path::{Path, PathBuf};
pub(crate) use std::sync::Arc;
pub(crate) use std::time::{Duration, Instant};

pub(crate) use chromiumoxide::browser::{Browser, BrowserConfig};
pub(crate) use chromiumoxide::page::ScreenshotParams;
pub(crate) use futures_util::StreamExt;
pub(crate) use rmcp::schemars;
pub(crate) use serde::{Deserialize, Serialize};
pub(crate) use serde_json::Value;
pub(crate) use tokio::sync::Mutex;
pub(crate) use xihe_runtime::device;
mod constants;
mod driver;
mod origins;
mod sessions;
mod tools;
pub use constants::*;
pub(crate) use driver::*;
pub use origins::*;
pub use sessions::*;
pub use tools::*;

#[cfg(test)]
mod tests;
