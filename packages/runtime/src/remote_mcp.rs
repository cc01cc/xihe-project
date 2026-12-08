use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use crate::outbound_proxy::SystemProxy;
use reqwest::{Client, StatusCode, Url, redirect::Policy};
use serde_json::{Value, json};
use thiserror::Error;
use tokio_util::sync::CancellationToken;

pub const MCP_PROTOCOL_VERSION: &str = "2026-07-28";

#[derive(Debug, Error)]
pub enum RemoteMcpError {
    #[error("remote MCP endpoint is not allowed: {0}")]
    EndpointNotAllowed(String),
    #[error("invalid remote MCP endpoint: {0}")]
    InvalidEndpoint(String),
    #[error("remote MCP authorization required")]
    AuthorizationRequired,
    #[error("remote MCP request timed out")]
    Timeout,
    #[error("remote MCP request cancelled")]
    Cancelled,
    #[error("remote MCP returned HTTP {0}")]
    HttpStatus(StatusCode),
    #[error("remote MCP returned invalid JSON")]
    InvalidJson(#[source] reqwest::Error),
    #[error("remote MCP returned an unparseable response")]
    InvalidResponse,
    #[error("remote MCP request failed")]
    Request(#[source] reqwest::Error),
    #[error("remote MCP DNS lookup failed")]
    DnsFailed,
    #[error("remote MCP connection refused")]
    ConnectRefused,
    #[error("remote MCP TLS handshake failed")]
    TlsFailed,
    #[error("remote MCP transport failed")]
    TransportFailed,
    #[error("remote MCP returned a JSON-RPC error: {0}")]
    JsonRpc(String),
    #[error("remote MCP request state is invalid or expired")]
    RequestStateInvalid,
}

/// PLAN-0654 T1.2: classify a `reqwest` send failure into the closed transport vocabulary.
///
/// `reqwest` does not expose a first-class DNS variant, so the split is a conservative
/// keyword pass over the error chain (`{:#}` renders the full source chain). Any miss
/// degrades to `TransportFailed`, which is never worse than the previous behaviour of a
/// single indistinguishable 502. The classification only refines `code`; the outward
/// HTTP status stays 502 for every transport class.
pub(crate) fn classify_send_error(error: reqwest::Error) -> RemoteMcpError {
    if error.is_timeout() {
        return RemoteMcpError::Timeout;
    }
    let message = format!("{error:#}").to_lowercase();
    if message.contains("dns") || message.contains("resolve") {
        return RemoteMcpError::DnsFailed;
    }
    if message.contains("certificate") || message.contains("tls") || message.contains("handshake") {
        return RemoteMcpError::TlsFailed;
    }
    if error.is_connect() {
        if message.contains("refused") || message.contains("unreachable") {
            return RemoteMcpError::ConnectRefused;
        }
        return RemoteMcpError::TransportFailed;
    }
    RemoteMcpError::Request(error)
}

#[derive(Clone, Debug, Eq, Hash, PartialEq)]
pub struct RequestStateBinding {
    pub user_id: String,
    pub workspace_id: String,
    pub server_id: String,
    pub scope: String,
}

#[derive(Clone)]
struct RequestStateEntry {
    expires_at: Instant,
    binding: RequestStateBinding,
    state: Value,
}

/// Business-level request state is deliberately one-shot, in addition to the
/// authenticated/TTL-protected rmcp codec used for wire state.
#[derive(Clone, Default)]
pub struct RequestStateStore {
    states: Arc<Mutex<HashMap<String, RequestStateEntry>>>,
}

impl RequestStateStore {
    pub fn issue_for(&self, binding: RequestStateBinding, state: Value, ttl: Duration) {
        let key = state_key(&binding, &state);
        let mut states = self.states.lock().expect("request state mutex poisoned");
        states.retain(|_, entry| entry.expires_at > Instant::now());
        states.insert(
            key,
            RequestStateEntry {
                expires_at: Instant::now() + ttl,
                binding,
                state,
            },
        );
    }

    pub fn consume_for(
        &self,
        binding: &RequestStateBinding,
        state: &Value,
    ) -> Result<(), RemoteMcpError> {
        let key = state_key(binding, state);
        let mut states = self.states.lock().expect("request state mutex poisoned");
        match states.remove(&key) {
            Some(entry)
                if entry.binding == *binding
                    && entry.state == *state
                    && entry.expires_at > Instant::now() =>
            {
                Ok(())
            }
            _ => Err(RemoteMcpError::RequestStateInvalid),
        }
    }

    pub fn validate_for(
        &self,
        binding: &RequestStateBinding,
        state: &Value,
    ) -> Result<(), RemoteMcpError> {
        let states = self.states.lock().expect("request state mutex poisoned");
        match states.get(&state_key(binding, state)) {
            Some(entry)
                if entry.binding == *binding
                    && entry.state == *state
                    && entry.expires_at > Instant::now() =>
            {
                Ok(())
            }
            _ => Err(RemoteMcpError::RequestStateInvalid),
        }
    }

    #[cfg(test)]
    pub fn issue(&self, state: impl Into<String>, ttl: Duration) {
        self.issue_for(
            RequestStateBinding {
                user_id: "test-user".into(),
                workspace_id: "test-workspace".into(),
                server_id: "test-server".into(),
                scope: "test-scope".into(),
            },
            Value::String(state.into()),
            ttl,
        );
    }

    #[cfg(test)]
    pub fn consume(&self, state: &str) -> Result<(), RemoteMcpError> {
        self.consume_for(
            &RequestStateBinding {
                user_id: "test-user".into(),
                workspace_id: "test-workspace".into(),
                server_id: "test-server".into(),
                scope: "test-scope".into(),
            },
            &Value::String(state.into()),
        )
    }
}

fn state_key(binding: &RequestStateBinding, state: &Value) -> String {
    format!(
        "{}\0{}\0{}\0{}\0{}",
        binding.user_id, binding.workspace_id, binding.server_id, binding.scope, state
    )
}

pub struct RemoteMcpConnector {
    client: Client,
    endpoint: Url,
    bearer_token: String,
    next_id: AtomicU64,
    session_id: Mutex<Option<String>>,
    #[cfg(test)]
    last_event_id: Mutex<Option<String>>,
    /// MCP servers may negotiate down from our default (e.g. DeepWiki caps
    /// at 2025-11-25 and rejects later calls carrying 2026-07-28).
    /// Captured from the initialize result; defaults to MCP_PROTOCOL_VERSION.
    protocol_version: Mutex<String>,
    pub request_states: RequestStateStore,
    request_state_binding: RequestStateBinding,
}

impl RemoteMcpConnector {
    pub fn new(
        endpoint: &str,
        bearer_token: impl Into<String>,
        timeout: Duration,
    ) -> Result<Self, RemoteMcpError> {
        Self::new_with_context(
            endpoint,
            bearer_token,
            timeout,
            RequestStateBinding {
                user_id: "unknown".into(),
                workspace_id: "unknown".into(),
                server_id: "unknown".into(),
                scope: "unknown".into(),
            },
            RequestStateStore::default(),
        )
    }

    pub fn new_with_context(
        endpoint: &str,
        bearer_token: impl Into<String>,
        timeout: Duration,
        request_state_binding: RequestStateBinding,
        request_states: RequestStateStore,
    ) -> Result<Self, RemoteMcpError> {
        let endpoint = validate_endpoint(endpoint)?;
        let bearer_token = bearer_token.into();
        if bearer_token.is_empty() {
            return Err(RemoteMcpError::InvalidEndpoint(
                "bearer token must not be empty".into(),
            ));
        }

        let builder = Client::builder().timeout(timeout).redirect(Policy::none());
        let client = SystemProxy::from_env()
            .apply(builder, &endpoint)
            .map_err(|error| RemoteMcpError::InvalidEndpoint(error))?
            .build()
            .map_err(RemoteMcpError::Request)?;

        Ok(Self {
            client,
            endpoint,
            bearer_token,
            next_id: AtomicU64::new(1),
            session_id: Mutex::new(None),
            #[cfg(test)]
            last_event_id: Mutex::new(None),
            protocol_version: Mutex::new(MCP_PROTOCOL_VERSION.to_string()),
            request_states,
            request_state_binding,
        })
    }

    pub async fn initialize(
        &self,
        cancellation: &CancellationToken,
    ) -> Result<Value, RemoteMcpError> {
        let result = self
            .call(
                "initialize",
                json!({
                    "protocolVersion": MCP_PROTOCOL_VERSION,
                    "capabilities": {},
                    "clientInfo": {"name": "xihe-runtime", "version": env!("CARGO_PKG_VERSION")}
                }),
                cancellation,
            )
            .await?;
        // Adopt the server-negotiated version for all subsequent calls.
        if let Some(negotiated) = result
            .get("protocolVersion")
            .and_then(serde_json::Value::as_str)
            && !negotiated.is_empty()
        {
            *self
                .protocol_version
                .lock()
                .expect("protocol version mutex poisoned") = negotiated.to_string();
        }
        self.notify("notifications/initialized", json!({}), cancellation)
            .await?;
        Ok(result)
    }

    pub async fn tools_list(
        &self,
        cancellation: &CancellationToken,
    ) -> Result<Value, RemoteMcpError> {
        self.call("tools/list", json!({}), cancellation).await
    }

    pub async fn tools_call(
        &self,
        name: &str,
        arguments: Value,
        cancellation: &CancellationToken,
    ) -> Result<Value, RemoteMcpError> {
        self.tools_call_with_state(name, arguments, None, cancellation)
            .await
    }

    pub async fn tools_call_with_state(
        &self,
        name: &str,
        arguments: Value,
        request_state: Option<Value>,
        cancellation: &CancellationToken,
    ) -> Result<Value, RemoteMcpError> {
        if let Some(state) = request_state.as_ref() {
            self.request_states
                .validate_for(&self.request_state_binding, state)?;
        }
        let mut params = json!({"name": name, "arguments": arguments});
        if let Some(state) = request_state.as_ref() {
            params["requestState"] = state.clone();
        }
        let result = self.call("tools/call", params, cancellation).await?;
        if let Some(state) = request_state.as_ref() {
            self.request_states
                .consume_for(&self.request_state_binding, state)?;
        }
        Ok(result)
    }

    /// Reconnects to the server's resumable SSE channel.
    #[cfg(test)]
    pub async fn get_events(
        &self,
        cancellation: &CancellationToken,
    ) -> Result<Vec<Value>, RemoteMcpError> {
        let mut request = self.request(self.client.get(self.endpoint.clone()));
        request = request.header("Accept", "text/event-stream");
        if let Some(last_event_id) = self
            .last_event_id
            .lock()
            .expect("event mutex poisoned")
            .clone()
        {
            request = request.header("Last-Event-ID", last_event_id);
        }
        let response = self.send(request, cancellation).await?;
        let event_id = response
            .headers()
            .get("Last-Event-ID")
            .and_then(|value| value.to_str().ok())
            .map(ToOwned::to_owned);
        if event_id.is_some() {
            *self.last_event_id.lock().expect("event mutex poisoned") = event_id;
        }
        let body = response.text().await.map_err(RemoteMcpError::Request)?;
        if self
            .last_event_id
            .lock()
            .expect("event mutex poisoned")
            .is_none()
            && let Some(event_id) = last_sse_event_id(&body)
        {
            *self.last_event_id.lock().expect("event mutex poisoned") = Some(event_id);
        }
        parse_sse_events(&body)
    }

    /// Terminates the remote MCP session. Safe to call repeatedly.
    pub async fn disconnect(&self, cancellation: &CancellationToken) -> Result<(), RemoteMcpError> {
        let Some(session_id) = self
            .session_id
            .lock()
            .expect("session mutex poisoned")
            .clone()
        else {
            return Ok(());
        };
        let request = self
            .request(self.client.delete(self.endpoint.clone()))
            .header("mcp-session-id", session_id);
        self.send(request, cancellation).await.map(|_| ())
    }

    async fn call(
        &self,
        method: &str,
        params: Value,
        cancellation: &CancellationToken,
    ) -> Result<Value, RemoteMcpError> {
        let id = self.next_id.fetch_add(1, Ordering::Relaxed);
        let response = self
            .send(
                self.request(self.client.post(self.endpoint.clone()))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json, text/event-stream")
                    .json(&json!({"jsonrpc": "2.0", "id": id, "method": method, "params": params})),
                cancellation,
            )
            .await?;
        let result = parse_response_body(response).await?;
        if let Some(state) = result.get("requestState") {
            if !state.is_object() {
                return Err(RemoteMcpError::RequestStateInvalid);
            }
            self.request_states.issue_for(
                self.request_state_binding.clone(),
                state.clone(),
                Duration::from_secs(300),
            );
        }
        Ok(result)
    }

    async fn notify(
        &self,
        method: &str,
        params: Value,
        cancellation: &CancellationToken,
    ) -> Result<(), RemoteMcpError> {
        self.send(
            self.request(self.client.post(self.endpoint.clone()))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .json(&json!({"jsonrpc": "2.0", "method": method, "params": params})),
            cancellation,
        )
        .await
        .map(|_| ())
    }

    fn request(&self, request: reqwest::RequestBuilder) -> reqwest::RequestBuilder {
        let protocol_version = self
            .protocol_version
            .lock()
            .expect("protocol version mutex poisoned")
            .clone();
        let request = request
            .bearer_auth(&self.bearer_token)
            .header("MCP-Protocol-Version", protocol_version);
        if let Some(session_id) = self
            .session_id
            .lock()
            .expect("session mutex poisoned")
            .clone()
        {
            request.header("mcp-session-id", session_id)
        } else {
            request
        }
    }

    async fn send(
        &self,
        request: reqwest::RequestBuilder,
        cancellation: &CancellationToken,
    ) -> Result<reqwest::Response, RemoteMcpError> {
        tokio::select! {
            result = request.send() => {
                let response = result.map_err(classify_send_error)?;
                if response.status() == StatusCode::UNAUTHORIZED {
                    return Err(RemoteMcpError::AuthorizationRequired);
                }
                if !response.status().is_success() {
                    return Err(RemoteMcpError::HttpStatus(response.status()));
                }
                if let Some(session_id) = response
                    .headers()
                    .get("mcp-session-id")
                    .and_then(|value| value.to_str().ok())
                {
                    *self.session_id.lock().expect("session mutex poisoned") = Some(session_id.to_owned());
                }
                Ok(response)
            }
            _ = cancellation.cancelled() => Err(RemoteMcpError::Cancelled),
        }
    }
}

async fn parse_response_body(response: reqwest::Response) -> Result<Value, RemoteMcpError> {
    let content_type = response
        .headers()
        .get(reqwest::header::CONTENT_TYPE)
        .and_then(|value| value.to_str().ok())
        .unwrap_or_default()
        .to_owned();
    let body = response.text().await.map_err(RemoteMcpError::Request)?;
    if content_type.starts_with("text/event-stream") {
        let events = parse_sse_events(&body)?;
        return events
            .into_iter()
            .next()
            .ok_or_else(|| RemoteMcpError::JsonRpc("empty SSE response".into()))
            .and_then(parse_response);
    }
    let body = serde_json::from_str(&body).map_err(|_error| RemoteMcpError::InvalidResponse)?;
    parse_response(body)
}

fn parse_sse_events(body: &str) -> Result<Vec<Value>, RemoteMcpError> {
    body.split("\n\n")
        .filter_map(|event| {
            let data = event
                .lines()
                .filter_map(|line| line.strip_prefix("data:"))
                .map(str::trim)
                .collect::<Vec<_>>();
            (!data.is_empty()).then(|| data.join("\n"))
        })
        .map(|data| serde_json::from_str(&data).map_err(|_error| RemoteMcpError::InvalidResponse))
        .collect()
}

#[cfg(test)]
fn last_sse_event_id(body: &str) -> Option<String> {
    body.lines()
        .filter_map(|line| line.strip_prefix("id:"))
        .map(str::trim)
        .filter(|value| !value.is_empty())
        .map(ToOwned::to_owned)
        .next_back()
}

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

fn is_local_development_host(host: &str) -> bool {
    let normalized = host.trim_matches(['[', ']']);
    normalized.eq_ignore_ascii_case("host.docker.internal")
        || normalized.eq_ignore_ascii_case("localhost")
        || normalized.eq_ignore_ascii_case("localhost.localdomain")
        || normalized == "127.0.0.1"
        || normalized == "::1"
}

pub(crate) fn is_private_or_local(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(ip) => is_private_or_local_v4(ip),
        IpAddr::V6(ip) => {
            ip.is_loopback()
                || ip.is_unspecified()
                || ip.is_unique_local()
                || ip.is_unicast_link_local()
                || ip.is_multicast()
                || is_ipv4_mapped_local(ip)
                || is_documentation_v6(ip)
                || is_deprecated_site_local_v6(ip)
                || is_nat64_v6(ip)
        }
    }
}

fn is_ipv4_mapped_local(ip: Ipv6Addr) -> bool {
    ip.to_ipv4_mapped().is_some_and(is_private_or_local_v4)
}

fn is_private_or_local_v4(ip: Ipv4Addr) -> bool {
    let octets = ip.octets();
    ip.is_private()
        || ip.is_loopback()
        || ip.is_link_local()
        || ip.is_unspecified()
        || ip.is_multicast()
        || ip.is_broadcast()
        || octets[0] == 0
        || (octets[0] == 100 && (64..=127).contains(&octets[1]))
        || (octets[0] == 192 && octets[1] == 0 && octets[2] <= 2)
        || (octets[0] == 192 && octets[1] == 88 && octets[2] == 99)
        || (octets[0] == 198 && (octets[1] == 18 || octets[1] == 19))
        || (octets[0] == 198 && octets[1] == 51 && octets[2] == 100)
        || (octets[0] == 203 && octets[1] == 0 && octets[2] == 113)
        || octets[0] >= 240
        || ip == Ipv4Addr::new(100, 100, 100, 200)
        || ip == Ipv4Addr::new(169, 254, 170, 2)
        || ip == Ipv4Addr::new(192, 0, 0, 192)
}

fn is_documentation_v6(ip: Ipv6Addr) -> bool {
    let segments = ip.segments();
    segments[0] == 0x2001 && segments[1] == 0x0db8
}

fn is_deprecated_site_local_v6(ip: Ipv6Addr) -> bool {
    ip.segments()[0] & 0xffc0 == 0xfec0
}

fn is_nat64_v6(ip: Ipv6Addr) -> bool {
    let segments = ip.segments();
    if segments[0] != 0x0064 || segments[1] != 0xff9b {
        return false;
    }
    if segments[2] == 0x0001 {
        return true;
    }
    if segments[2..6].iter().any(|segment| *segment != 0) {
        return false;
    }
    let embedded = u32::from(segments[6]) << 16 | u32::from(segments[7]);
    is_private_or_local_v4(Ipv4Addr::from(embedded))
}

fn parse_response(body: Value) -> Result<Value, RemoteMcpError> {
    if let Some(error) = body.get("error") {
        return Err(RemoteMcpError::JsonRpc(error.to_string()));
    }
    body.get("result")
        .cloned()
        .ok_or_else(|| RemoteMcpError::JsonRpc("response has neither result nor error".into()))
}

#[cfg(test)]
mod tests;

#[cfg(test)]
#[cfg(test)]
mod classify_send_error_tests;
