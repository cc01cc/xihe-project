use super::*;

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

/// Classify a `reqwest` send failure into the closed transport vocabulary.
///
/// `reqwest` does not expose a first-class DNS variant, so the split is a conservative
/// keyword pass over the error chain (`{:#}` renders the full source chain). Any miss
/// degrades to `TransportFailed`, which is no worse than a single indistinguishable
/// 502. The classification only refines `code`; the outward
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
pub(crate) struct RequestStateEntry {
    pub(crate) expires_at: Instant,
    pub(crate) binding: RequestStateBinding,
    pub(crate) state: Value,
}

/// Business-level request state is deliberately one-shot, in addition to the
/// authenticated/TTL-protected rmcp codec used for wire state.
#[derive(Clone, Default)]
pub struct RequestStateStore {
    pub(crate) states: Arc<Mutex<HashMap<String, RequestStateEntry>>>,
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

pub(crate) fn state_key(binding: &RequestStateBinding, state: &Value) -> String {
    format!(
        "{}\0{}\0{}\0{}\0{}",
        binding.user_id, binding.workspace_id, binding.server_id, binding.scope, state
    )
}
