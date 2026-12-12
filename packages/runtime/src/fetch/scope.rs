use super::*;

pub(crate) const MAX_BODY_BYTES: usize = 5 * 1024 * 1024;

pub(crate) const USER_AGENT: &str = "xihe-runtime/1.0";

pub const HEADER_ALLOWED_HOSTS: &str = "x-xihe-web-fetch-allowed-hosts";

/// CP 用该哨兵表示“实例配置显式为空”，Runtime 必须按空 allowlist fail closed，
/// 且不得回退到进程 env。普通主机名不可能取这个值。
pub(crate) const NO_TARGETS_SENTINEL: &str = "none";

pub async fn scope_request_headers<F>(headers: HeaderMap, future: F) -> F::Output
where
    F: std::future::Future,
{
    REQUEST_HEADERS.scope(headers, future).await
}

pub fn current_request_headers() -> Option<HeaderMap> {
    REQUEST_HEADERS.try_with(HeaderMap::clone).ok()
}
