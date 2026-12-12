use super::*;

/// 授权值 → 时间守卫：调用方只可收窄，超出授权的值无效。
pub fn time_guard(authorized_secs: u64, caller_secs: Option<u64>) -> u64 {
    match caller_secs {
        Some(caller) if caller > 0 && caller < authorized_secs => caller,
        _ => authorized_secs,
    }
}

/// 授权值 → 输出守卫：调用方只可收窄；授权缺省时沿用调用方
/// （两者都没有 → None，交由沙盒的既有默认值）。
pub fn output_limit_guard(authorized: Option<u64>, caller: Option<u64>) -> Option<u64> {
    match (authorized, caller) {
        (Some(auth), Some(call)) => Some(auth.min(call)),
        (Some(auth), None) => Some(auth),
        (None, call) => call,
    }
}

/// 从请求头解析输出上限（缺头/非法/0 → None）。
pub fn output_limit_from_headers(headers: &HeaderMap) -> Option<u64> {
    headers
        .get(HEADER_OUTPUT_LIMIT)
        .and_then(|value| value.to_str().ok())
        .and_then(|raw| raw.trim().parse::<u64>().ok())
        .filter(|limit| *limit > 0)
}

/// 从 rmcp 请求上下文 extensions 取输出上限。
pub fn output_limit_from_extensions(extensions: &rmcp::model::Extensions) -> Option<u64> {
    extensions
        .get::<request::Parts>()
        .and_then(|parts| output_limit_from_headers(&parts.headers))
}
