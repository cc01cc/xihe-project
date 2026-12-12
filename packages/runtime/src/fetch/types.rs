use super::*;

#[derive(Debug, Deserialize, schemars::JsonSchema)]
pub struct WebFetchRequest {
    pub url: String,
    pub format: Option<String>,
    pub timeout: Option<u64>,
}

#[derive(Debug, Clone, Serialize, Deserialize, schemars::JsonSchema)]
pub struct WebFetchResult {
    pub content: String,
    pub url: String,
    pub truncated: bool,
}

pub async fn web_fetch(
    url: &str,
    format: Option<&str>,
    timeout: Option<u64>,
) -> Result<WebFetchResult, String> {
    web_fetch_with_header_allowlist(url, format, timeout, None).await
}

pub async fn web_fetch_with_header_allowlist(
    url: &str,
    format: Option<&str>,
    timeout: Option<u64>,
    header_allowlist: Option<&str>,
) -> Result<WebFetchResult, String> {
    let header_value = header_allowlist.filter(|value| !value.trim().is_empty());
    let allowed_hosts = header_value
        .map(str::to_owned)
        .or_else(|| std::env::var("XIHE_WEB_FETCH_ALLOWED_HOSTS").ok())
        .unwrap_or_default()
        .split(',')
        .map(str::trim)
        .filter(|host| !host.is_empty() && !host.eq_ignore_ascii_case(NO_TARGETS_SENTINEL))
        .map(str::to_owned)
        .collect::<Vec<_>>();
    web_fetch_with_allowed_hosts(url, format, timeout, &allowed_hosts).await
}

pub(crate) async fn web_fetch_with_allowed_hosts(
    url: &str,
    format: Option<&str>,
    timeout: Option<u64>,
    allowed_hosts: &[String],
) -> Result<WebFetchResult, String> {
    let parsed_url = validate_fetch_url(url, allowed_hosts)?;
    let host = parsed_url
        .host_str()
        .ok_or_else(|| "URL must include a host".to_string())?;
    let host_for_ip = host.trim_matches(['[', ']']);
    let resolved = if host_for_ip.parse::<IpAddr>().is_ok() {
        Vec::new()
    } else {
        resolve_public_addresses(host, 443)
            .await
            .map_err(|error| format!("web_fetch address policy rejected URL: {error}"))?
    };
    fetch_url(parsed_url, &resolved, format, timeout).await
}
