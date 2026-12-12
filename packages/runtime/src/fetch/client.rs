use super::*;

pub(crate) async fn fetch_url(
    url: Url,
    resolved: &[SocketAddr],
    format: Option<&str>,
    timeout: Option<u64>,
) -> Result<WebFetchResult, String> {
    require_public_resolved_addresses(resolved)?;
    let mut builder = Client::builder()
        .timeout(Duration::from_secs(timeout.unwrap_or(30)))
        .user_agent(USER_AGENT)
        .redirect(Policy::none());
    builder = SystemProxy::from_env()
        .apply(builder, &url)
        .map_err(|error| format!("HTTP client init: {error}"))?;
    if !resolved.is_empty() {
        let host = url
            .host_str()
            .ok_or_else(|| "URL must include a host".to_string())?;
        builder = builder.resolve_to_addrs(host, resolved);
    }
    let client = builder
        .build()
        .map_err(|error| format!("HTTP client init: {error}"))?;
    let response = client
        .get(url.clone())
        .send()
        .await
        .map_err(|error| format!("HTTP request failed: {error}"))?;

    let status = response.status();
    if status.is_redirection() {
        return Err(format!(
            "HTTP {} for {} (redirects are not followed)",
            status.as_u16(),
            url
        ));
    }
    if !status.is_success() {
        return Err(format!("HTTP {} for {}", status.as_u16(), url));
    }

    let (body, mut truncated) = read_body_limited(response).await?;
    let content = match format {
        Some("text") | Some("html") => String::from_utf8_lossy(&body).to_string(),
        _ => {
            let html_str = String::from_utf8_lossy(&body);
            let document = scraper::Html::parse_document(&html_str);
            let markdown = html2md::parse_html(&document.html());
            if markdown.len() > body.len() && body.len() > 1000 {
                String::from_utf8_lossy(&body).to_string()
            } else {
                markdown
            }
        }
    };
    let (content, content_truncated) = truncate_utf8(content, MAX_BODY_BYTES);
    truncated |= content_truncated;

    Ok(WebFetchResult {
        content,
        url: url.to_string(),
        truncated,
    })
}

pub(crate) async fn read_body_limited(
    mut response: reqwest::Response,
) -> Result<(Vec<u8>, bool), String> {
    let mut truncated = response
        .content_length()
        .is_some_and(|length| length > MAX_BODY_BYTES as u64);
    let mut body = Vec::with_capacity(
        response
            .content_length()
            .unwrap_or_default()
            .min(MAX_BODY_BYTES as u64) as usize,
    );
    while let Some(chunk) = response
        .chunk()
        .await
        .map_err(|error| format!("Read body failed: {error}"))?
    {
        let remaining = MAX_BODY_BYTES.saturating_sub(body.len());
        if chunk.len() > remaining {
            body.extend_from_slice(&chunk[..remaining]);
            truncated = true;
            break;
        }
        body.extend_from_slice(&chunk);
        if body.len() == MAX_BODY_BYTES {
            if !truncated && response.content_length().is_none() {
                truncated = !matches!(response.chunk().await, Ok(None));
            }
            break;
        }
    }
    Ok((body, truncated))
}
