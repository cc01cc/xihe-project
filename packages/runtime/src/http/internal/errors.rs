use super::*;

pub(crate) fn remote_mcp_error_response(
    error: RemoteMcpError,
) -> (
    StatusCode,
    [(axum::http::HeaderName, &'static str); 1],
    AxumJson<serde_json::Value>,
) {
    // Keep the upstream status and a closed error category on the wire so callers
    // can tell "protocol rejected" / "not found" / "invalid response" / "dns" /
    // "refused" / "tls" / "generic transport" apart. The outward HTTP status stays
    // 502 for every upstream/transport class — only `code`/`category`/`upstreamStatus`
    // carry the diagnosis (CP classify and agent retry semantics depend on 5xx here).
    // The upstream response body is never copied: a 401 body may contain token hints
    // or internal hosts, so `detail` stays constant.
    let (status, code, category, upstream_status): (
        StatusCode,
        &'static str,
        &'static str,
        Option<u16>,
    ) = match error {
        RemoteMcpError::AuthorizationRequired => (
            StatusCode::UNAUTHORIZED,
            "authorization_required",
            "auth",
            None,
        ),
        RemoteMcpError::Cancelled => (
            StatusCode::from_u16(499).unwrap(),
            "cancelled",
            "cancelled",
            None,
        ),
        RemoteMcpError::Timeout => (StatusCode::REQUEST_TIMEOUT, "timeout", "timeout", None),
        RemoteMcpError::EndpointNotAllowed(_) => (
            StatusCode::UNPROCESSABLE_ENTITY,
            "endpoint_not_allowed",
            "endpoint",
            None,
        ),
        RemoteMcpError::InvalidEndpoint(_) => (
            StatusCode::BAD_REQUEST,
            "invalid_endpoint",
            "endpoint",
            None,
        ),
        RemoteMcpError::HttpStatus(upstream) => (
            StatusCode::BAD_GATEWAY,
            match upstream {
                StatusCode::NOT_ACCEPTABLE => "remote_mcp_protocol_not_acceptable",
                StatusCode::NOT_FOUND => "remote_mcp_upstream_not_found",
                _ => "remote_mcp_upstream_status_error",
            },
            match upstream {
                StatusCode::NOT_ACCEPTABLE => "protocol",
                _ => "upstream_status",
            },
            Some(upstream.as_u16()),
        ),
        RemoteMcpError::InvalidJson(_) | RemoteMcpError::InvalidResponse => (
            StatusCode::BAD_GATEWAY,
            "remote_mcp_invalid_response",
            "invalid_response",
            None,
        ),
        RemoteMcpError::Request(_) => (
            StatusCode::BAD_GATEWAY,
            "remote_mcp_transport_failed",
            "transport",
            None,
        ),
        RemoteMcpError::DnsFailed => (
            StatusCode::BAD_GATEWAY,
            "remote_mcp_dns_failed",
            "dns",
            None,
        ),
        RemoteMcpError::ConnectRefused => (
            StatusCode::BAD_GATEWAY,
            "remote_mcp_connect_refused",
            "connect",
            None,
        ),
        RemoteMcpError::TlsFailed => (
            StatusCode::BAD_GATEWAY,
            "remote_mcp_tls_failed",
            "tls",
            None,
        ),
        RemoteMcpError::TransportFailed => (
            StatusCode::BAD_GATEWAY,
            "remote_mcp_transport_failed",
            "transport",
            None,
        ),
        RemoteMcpError::JsonRpc(_) => {
            (StatusCode::BAD_GATEWAY, "remote_mcp_error", "jsonrpc", None)
        }
        RemoteMcpError::RequestStateInvalid => (
            StatusCode::UNPROCESSABLE_ENTITY,
            "request_state_invalid",
            "state",
            None,
        ),
    };
    (
        status,
        [(axum::http::header::CONTENT_TYPE, "application/problem+json")],
        AxumJson(serde_json::json!({
            "type": format!("https://xihe.dev/problems/{code}"),
            "title": "Remote MCP request failed",
            "status": status.as_u16(),
            "code": code.to_ascii_uppercase(),
            "category": category,
            "upstreamStatus": upstream_status,
            "detail": "Remote MCP request failed",
            "requestId": xihe_runtime::request_id::current()
        })),
    )
}
