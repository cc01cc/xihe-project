use super::*;

pub(crate) fn validate_fetch_url(url: &str, allowed_hosts: &[String]) -> Result<Url, String> {
    let parsed = Url::parse(url).map_err(|error| format!("Invalid URL: {error}"))?;
    if parsed.scheme() != "https" {
        return Err("web_fetch requires HTTPS".to_string());
    }
    if !parsed.username().is_empty() || parsed.password().is_some() {
        return Err("web_fetch does not allow URL userinfo".to_string());
    }
    let host = parsed
        .host_str()
        .ok_or_else(|| "URL must include a host".to_string())?;
    let normalized_host = host.trim_end_matches('.').to_ascii_lowercase();
    if is_metadata_host(&normalized_host) || is_local_host(&normalized_host) {
        return Err(format!("Host {host} is not allowed"));
    }
    if !allowed_hosts
        .iter()
        .any(|allowed| host_matches_allowlist(&normalized_host, allowed))
    {
        return Err(format!(
            "Host {host} is not in the configured allowlist; configure \
             cp.egress.web-fetch-allowed-hosts (XIHE_CP_EGRESS_WEB_FETCH_ALLOWED_HOSTS)"
        ));
    }
    if let Ok(address) = host.trim_matches(['[', ']']).parse::<IpAddr>()
        && is_private_or_local(address)
    {
        return Err(format!("Host {host} resolves to a private or local IP"));
    }
    if parsed.port().is_some_and(|port| port != 443) {
        return Err("web_fetch only allows HTTPS port 443".to_string());
    }
    Ok(parsed)
}

pub(crate) fn is_local_host(host: &str) -> bool {
    matches!(
        host,
        "localhost" | "localhost.localdomain" | "host.docker.internal"
    ) || host.ends_with(".localhost")
        || host.ends_with(".local")
}

pub(crate) fn is_metadata_host(host: &str) -> bool {
    matches!(
        host,
        "metadata.google.internal" | "metadata.goog" | "metadata" | "instance-data"
    )
}

pub(crate) fn require_public_resolved_addresses(addresses: &[SocketAddr]) -> Result<(), String> {
    if addresses
        .iter()
        .any(|address| is_private_or_local(address.ip()))
    {
        return Err(
            "web_fetch address policy rejected a private, loopback, link-local or metadata address"
                .to_string(),
        );
    }
    Ok(())
}

pub(crate) fn truncate_utf8(value: String, max_bytes: usize) -> (String, bool) {
    if value.len() <= max_bytes {
        return (value, false);
    }
    let mut end = max_bytes;
    while end > 0 && !value.is_char_boundary(end) {
        end -= 1;
    }
    let mut value = value;
    value.truncate(end);
    (value, true)
}
