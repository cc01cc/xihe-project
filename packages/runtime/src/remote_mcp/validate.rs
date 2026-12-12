use super::*;

pub fn validate_endpoint(endpoint: &str) -> Result<Url, RemoteMcpError> {
    validate_endpoint_with_allowlist(endpoint, &[])
}

pub fn validate_endpoint_with_allowlist(
    endpoint: &str,
    allowed_hosts: &[String],
) -> Result<Url, RemoteMcpError> {
    let url =
        Url::parse(endpoint).map_err(|error| RemoteMcpError::InvalidEndpoint(error.to_string()))?;
    let allow_local_http =
        std::env::var("XIHE_REMOTE_MCP_ALLOW_INSECURE_LOCAL").is_ok_and(|value| value == "true");
    let local_http = url.scheme() == "http"
        && allow_local_http
        && url.host_str().is_some_and(is_local_development_host);
    if url
        .host_str()
        .is_some_and(|host| host.eq_ignore_ascii_case("host.docker.internal") && !local_http)
    {
        return Err(RemoteMcpError::EndpointNotAllowed(
            "host.docker.internal is allowed only for explicit local HTTP development".into(),
        ));
    }
    if url.scheme() != "https" && !local_http {
        return Err(RemoteMcpError::EndpointNotAllowed(
            "HTTPS is required".into(),
        ));
    }
    if url.username() != "" || url.password().is_some() {
        return Err(RemoteMcpError::EndpointNotAllowed(
            "userinfo is not allowed".into(),
        ));
    }
    let host = url
        .host_str()
        .ok_or_else(|| RemoteMcpError::InvalidEndpoint("endpoint must include a host".into()))?;
    let host_lower = host.to_ascii_lowercase();
    if !allowed_hosts.is_empty()
        && !allowed_hosts
            .iter()
            .any(|allowed| host_matches_allowlist(&host_lower, allowed))
    {
        return Err(RemoteMcpError::EndpointNotAllowed(
            "host is not in the configured allowlist".into(),
        ));
    }
    if !local_http
        && (host_lower == "localhost"
            || host_lower.ends_with(".localhost")
            || host_lower == "localhost.localdomain")
    {
        return Err(RemoteMcpError::EndpointNotAllowed(
            "localhost is not allowed".into(),
        ));
    }
    if !local_http
        && let Ok(ip) = host.trim_matches(['[', ']']).parse::<IpAddr>()
        && is_private_or_local(ip)
    {
        return Err(RemoteMcpError::EndpointNotAllowed(
            "private or local IP is not allowed".into(),
        ));
    }
    if !local_http && url.port().is_some_and(|port| port != 443) {
        return Err(RemoteMcpError::EndpointNotAllowed(
            "only ports 443 and 80 are allowed".into(),
        ));
    }
    Ok(url)
}

pub(crate) fn host_matches_allowlist(host: &str, allowed: &str) -> bool {
    let allowed = allowed.trim().trim_end_matches('.').to_ascii_lowercase();
    if allowed.is_empty() {
        return false;
    }
    host == allowed || (allowed.starts_with("*.") && host.ends_with(&allowed[1..]))
}

pub async fn validate_endpoint_dns(endpoint: &Url) -> Result<(), RemoteMcpError> {
    let allow_local_http =
        std::env::var("XIHE_REMOTE_MCP_ALLOW_INSECURE_LOCAL").is_ok_and(|value| value == "true");
    if endpoint.scheme() == "http"
        && allow_local_http
        && endpoint.host_str().is_some_and(is_local_development_host)
    {
        return Ok(());
    }
    let host = endpoint
        .host_str()
        .ok_or_else(|| RemoteMcpError::InvalidEndpoint("endpoint must include a host".into()))?;
    let port = endpoint
        .port_or_known_default()
        .ok_or_else(|| RemoteMcpError::InvalidEndpoint("endpoint must include a port".into()))?;
    resolve_public_addresses(host, port).await?;
    Ok(())
}

pub(crate) async fn resolve_public_addresses(
    host: &str,
    port: u16,
) -> Result<Vec<SocketAddr>, RemoteMcpError> {
    let addresses = tokio::net::lookup_host((host, port))
        .await
        .map_err(|error| {
            RemoteMcpError::EndpointNotAllowed(format!("DNS lookup failed: {error}"))
        })?;
    let addresses = addresses.collect::<Vec<_>>();
    if addresses.is_empty() {
        return Err(RemoteMcpError::EndpointNotAllowed(
            "DNS lookup returned no addresses".into(),
        ));
    }
    if addresses
        .iter()
        .any(|address| is_private_or_local(address.ip()))
    {
        return Err(RemoteMcpError::EndpointNotAllowed(
            "DNS resolved to a private or local IP".into(),
        ));
    }
    Ok(addresses)
}

pub(crate) fn is_local_development_host(host: &str) -> bool {
    let normalized = host.trim_matches(['[', ']']);
    normalized.eq_ignore_ascii_case("host.docker.internal")
        || normalized.eq_ignore_ascii_case("localhost")
        || normalized.eq_ignore_ascii_case("localhost.localdomain")
        || normalized == "127.0.0.1"
        || normalized == "::1"
}
