use super::*;

pub(crate) async fn parse_response_body(
    response: reqwest::Response,
) -> Result<Value, RemoteMcpError> {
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

pub(crate) fn parse_sse_events(body: &str) -> Result<Vec<Value>, RemoteMcpError> {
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
pub(crate) fn last_sse_event_id(body: &str) -> Option<String> {
    body.lines()
        .filter_map(|line| line.strip_prefix("id:"))
        .map(str::trim)
        .filter(|value| !value.is_empty())
        .map(ToOwned::to_owned)
        .next_back()
}

pub(crate) fn parse_response(body: Value) -> Result<Value, RemoteMcpError> {
    if let Some(error) = body.get("error") {
        return Err(RemoteMcpError::JsonRpc(error.to_string()));
    }
    body.get("result")
        .cloned()
        .ok_or_else(|| RemoteMcpError::JsonRpc("response has neither result nor error".into()))
}
