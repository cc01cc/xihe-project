//! `tracing` 过滤器解析（自 `main.rs` 原样搬移，task-1262 刀 8）。
//!
//! 含 `normalize_runtime_log_level` / `resolve_runtime_log_filter_with` /
//! `with_timeout_target`；`timeout` target 必须显式放行（PLAN-0308 S5.1/V10）。函数体零改动。

use tracing_subscriber::EnvFilter;

pub(crate) fn normalize_runtime_log_level(level_name: &str) -> String {
    let normalized = level_name.trim().to_ascii_lowercase();
    match normalized.as_str() {
        "trace" | "debug" | "info" | "warn" | "error" => normalized,
        "warning" => "warn".to_string(),
        "critical" => "error".to_string(),
        _ => "info".to_string(),
    }
}

pub(crate) fn resolve_runtime_log_filter_with(
    runtime_log_filter: Option<&str>,
    runtime_level: Option<&str>,
    global_level: Option<&str>,
) -> EnvFilter {
    if let Some(runtime_log_filter) = runtime_log_filter.filter(|value| !value.is_empty()) {
        return EnvFilter::try_new(with_timeout_target(runtime_log_filter)).unwrap_or_else(|_| {
            EnvFilter::new(with_timeout_target("xihe_runtime=info,rmcp=info"))
        });
    }

    let level = runtime_level
        .filter(|value| !value.is_empty())
        .or(global_level.filter(|value| !value.is_empty()))
        .map(normalize_runtime_log_level)
        .unwrap_or_else(|| "info".to_string());

    EnvFilter::new(with_timeout_target(&format!(
        "xihe_runtime={level},rmcp={level}"
    )))
}

/// PLAN-0308 M1（spec S5.1/V10）：工具超时署名日志用独立 target `timeout`，
/// 不在 `xihe_runtime` 前缀下——必须显式放行，否则三跳时间线缺 Runtime 一层。
pub(crate) fn with_timeout_target(filter: &str) -> String {
    if filter
        .split(',')
        .any(|directive| directive.trim_start().starts_with("timeout"))
    {
        return filter.to_string();
    }
    format!("{filter},timeout=info")
}
