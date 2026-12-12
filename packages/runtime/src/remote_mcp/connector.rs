use super::*;

pub struct RemoteMcpConnector {
    pub(crate) client: Client,
    pub(crate) endpoint: Url,
    pub(crate) bearer_token: String,
    pub(crate) next_id: AtomicU64,
    pub(crate) session_id: Mutex<Option<String>>,
    #[cfg(test)]
    pub(crate) last_event_id: Mutex<Option<String>>,
    /// MCP servers may negotiate down from our default (e.g. DeepWiki caps
    /// at 2025-11-25 and rejects later calls carrying 2026-07-28).
    /// Captured from the initialize result; defaults to MCP_PROTOCOL_VERSION.
    pub(crate) protocol_version: Mutex<String>,
    pub request_states: RequestStateStore,
    pub(crate) request_state_binding: RequestStateBinding,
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
            .map_err(RemoteMcpError::InvalidEndpoint)?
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

    pub(crate) async fn call(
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

    pub(crate) async fn notify(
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

    pub(crate) fn request(&self, request: reqwest::RequestBuilder) -> reqwest::RequestBuilder {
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

    pub(crate) async fn send(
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
