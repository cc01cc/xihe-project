// remote_mcp_error_map_tests（自 `main.rs` 原样搬移，task-1262 刀 9；由 `mod remote_mcp_error_map_tests` 的 include! 拼接）。

    //! PLAN-0654 T1.4: the outward mapping keeps HTTP 502 for every upstream/transport
    //! class (user ruling) while `code`/`category`/`upstreamStatus` carry the diagnosis.

    use super::remote_mcp_error_response;
    use axum::http::StatusCode;
    use xihe_runtime::remote_mcp::RemoteMcpError;

    fn map(error: RemoteMcpError) -> (u16, String, String, Option<u16>) {
        let (status, _headers, body) = remote_mcp_error_response(error);
        let value = body.0;
        (
            status.as_u16(),
            value
                .get("code")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .to_string(),
            value
                .get("category")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .to_string(),
            value
                .get("upstreamStatus")
                .and_then(|v| v.as_u64())
                .map(|n| n as u16),
        )
    }

    #[test]
    fn http_status_406_maps_to_protocol_not_acceptable() {
        let (status, code, category, upstream) =
            map(RemoteMcpError::HttpStatus(StatusCode::NOT_ACCEPTABLE));
        assert_eq!(status, 502);
        assert_eq!(code, "REMOTE_MCP_PROTOCOL_NOT_ACCEPTABLE");
        assert_eq!(category, "protocol");
        assert_eq!(upstream, Some(406));
    }

    #[test]
    fn http_status_404_maps_to_upstream_not_found() {
        let (status, code, category, upstream) =
            map(RemoteMcpError::HttpStatus(StatusCode::NOT_FOUND));
        assert_eq!(status, 502);
        assert_eq!(code, "REMOTE_MCP_UPSTREAM_NOT_FOUND");
        assert_eq!(category, "upstream_status");
        assert_eq!(upstream, Some(404));
    }

    #[test]
    fn http_status_500_maps_to_upstream_status_error() {
        let (status, code, category, upstream) = map(RemoteMcpError::HttpStatus(
            StatusCode::INTERNAL_SERVER_ERROR,
        ));
        assert_eq!(status, 502);
        assert_eq!(code, "REMOTE_MCP_UPSTREAM_STATUS_ERROR");
        assert_eq!(category, "upstream_status");
        assert_eq!(upstream, Some(500));
    }

    #[test]
    fn transport_variants_keep_502_with_distinct_codes() {
        for (error, expected) in [
            (RemoteMcpError::DnsFailed, "REMOTE_MCP_DNS_FAILED"),
            (RemoteMcpError::ConnectRefused, "REMOTE_MCP_CONNECT_REFUSED"),
            (RemoteMcpError::TlsFailed, "REMOTE_MCP_TLS_FAILED"),
            (
                RemoteMcpError::TransportFailed,
                "REMOTE_MCP_TRANSPORT_FAILED",
            ),
        ] {
            let (status, code, _category, upstream) = map(error);
            assert_eq!(status, 502, "{expected} must stay 502");
            assert_eq!(code, expected);
            assert_eq!(upstream, None);
        }
    }

    #[test]
    fn regression_variants_keep_their_existing_codes() {
        let (status, code, _, _) = map(RemoteMcpError::AuthorizationRequired);
        assert_eq!((status, code.as_str()), (401, "AUTHORIZATION_REQUIRED"));
        let (status, code, _, _) = map(RemoteMcpError::Timeout);
        assert_eq!((status, code.as_str()), (408, "TIMEOUT"));
        let (status, code, _, _) = map(RemoteMcpError::EndpointNotAllowed("x".into()));
        assert_eq!((status, code.as_str()), (422, "ENDPOINT_NOT_ALLOWED"));
        let (status, code, _, _) = map(RemoteMcpError::JsonRpc("boom".into()));
        assert_eq!((status, code.as_str()), (502, "REMOTE_MCP_ERROR"));
    }

    /// A connection to a closed loopback port yields a real `reqwest::Error`, letting us
    /// exercise the `InvalidJson`/`Request` arms and the transport classifier end to end.
    async fn sample_reqwest_error() -> reqwest::Error {
        reqwest::Client::new()
            .get("http://127.0.0.1:1/")
            .send()
            .await
            .expect_err("connecting to a closed port must fail")
    }

    #[tokio::test]
    async fn invalid_json_and_request_have_distinct_codes() {
        let error = sample_reqwest_error().await;
        let (status, code, category, upstream) = map(RemoteMcpError::InvalidJson(error));
        assert_eq!(status, 502);
        assert_eq!(code, "REMOTE_MCP_INVALID_RESPONSE");
        assert_eq!(category, "invalid_response");
        assert_eq!(upstream, None);

        let error = sample_reqwest_error().await;
        let (status, code, category, upstream) = map(RemoteMcpError::Request(error));
        assert_eq!(status, 502);
        assert_eq!(code, "REMOTE_MCP_TRANSPORT_FAILED");
        assert_eq!(category, "transport");
        assert_eq!(upstream, None);
    }
