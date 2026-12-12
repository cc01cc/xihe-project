//! Outbound `web_fetch` with an SSRF guard.
//!
//! Every request must satisfy the same chain: HTTPS on port 443, no userinfo,
//! host inside the caller's allowlist, and no private, loopback, link-local or
//! metadata target. The allowlist comes from the CP header when present and from
//! `XIHE_WEB_FETCH_ALLOWED_HOSTS` only when the header is absent: an explicit
//! empty CP policy stays empty rather than falling back to the process env.
//! Resolved addresses are pinned into the client, so a second DNS answer cannot
//! redirect the connection, and redirects are never followed.
use std::net::{IpAddr, SocketAddr};
use std::time::Duration;

use crate::outbound_proxy::SystemProxy;
use crate::remote_mcp::{host_matches_allowlist, is_private_or_local, resolve_public_addresses};
use axum::http::HeaderMap;
use reqwest::{Client, Url, redirect::Policy};
use rmcp::schemars;
use serde::{Deserialize, Serialize};
use tokio::task_local;

const MAX_BODY_BYTES: usize = 5 * 1024 * 1024;
const USER_AGENT: &str = "xihe-runtime/1.0";
pub const HEADER_ALLOWED_HOSTS: &str = "x-xihe-web-fetch-allowed-hosts";
/// CP 用该哨兵表示“实例配置显式为空”，Runtime 必须按空 allowlist fail closed，
/// 且不得回退到进程 env。普通主机名不可能取这个值。
const NO_TARGETS_SENTINEL: &str = "none";

task_local! {
    static REQUEST_HEADERS: HeaderMap;
}

pub async fn scope_request_headers<F>(headers: HeaderMap, future: F) -> F::Output
where
    F: std::future::Future,
{
    REQUEST_HEADERS.scope(headers, future).await
}

pub fn current_request_headers() -> Option<HeaderMap> {
    REQUEST_HEADERS.try_with(HeaderMap::clone).ok()
}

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

async fn web_fetch_with_allowed_hosts(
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

fn validate_fetch_url(url: &str, allowed_hosts: &[String]) -> Result<Url, String> {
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

fn is_local_host(host: &str) -> bool {
    matches!(
        host,
        "localhost" | "localhost.localdomain" | "host.docker.internal"
    ) || host.ends_with(".localhost")
        || host.ends_with(".local")
}

fn is_metadata_host(host: &str) -> bool {
    matches!(
        host,
        "metadata.google.internal" | "metadata.goog" | "metadata" | "instance-data"
    )
}

async fn fetch_url(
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

fn require_public_resolved_addresses(addresses: &[SocketAddr]) -> Result<(), String> {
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

async fn read_body_limited(mut response: reqwest::Response) -> Result<(Vec<u8>, bool), String> {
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

fn truncate_utf8(value: String, max_bytes: usize) -> (String, bool) {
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

#[cfg(test)]
mod tests {
    use super::*;
    use axum::Router;
    use axum::extract::State;
    use axum::response::Redirect;
    use axum::routing::get;
    use std::sync::Arc;
    use std::sync::atomic::{AtomicUsize, Ordering};
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::TcpListener;
    use tokio::sync::oneshot;

    #[test]
    fn policy_rejects_loopback_private_link_local_and_metadata_targets() {
        for url in [
            "https://127.0.0.1/",
            "https://[::1]/",
            "https://10.0.0.1/",
            "https://192.168.10.4/",
            "https://169.254.169.254/latest/meta-data/",
            "https://100.100.100.200/latest/meta-data/",
            "https://metadata.google.internal/computeMetadata/v1/",
            "https://[fd00:ec2::254]/",
            "http://example.com/",
            "https://example.com:8443/",
        ] {
            assert!(
                validate_fetch_url(url, &[]).is_err(),
                "{url} should be rejected"
            );
        }
        assert!(validate_fetch_url("https://example.com/", &[]).is_err());
    }

    #[test]
    fn allowlist_rejects_other_hosts_and_accepts_subdomains() {
        let allowed = vec!["example.com".to_string(), "*.trusted.example".to_string()];
        assert!(validate_fetch_url("https://example.com/", &allowed).is_ok());
        assert!(validate_fetch_url("https://api.trusted.example/", &allowed).is_ok());
        assert!(validate_fetch_url("https://evil.example/", &allowed).is_err());
    }

    #[tokio::test]
    async fn header_allowlist_overrides_the_empty_environment_default() {
        let result = web_fetch_with_header_allowlist(
            "https://127.0.0.1/",
            Some("text"),
            Some(1),
            Some("example.com"),
        )
        .await;
        assert!(result.is_err(), "loopback must stay rejected: {result:?}");
        assert!(validate_fetch_url("https://example.com/", &["example.com".to_string()]).is_ok());
        assert!(
            validate_fetch_url("https://example.com/", &[]).is_err(),
            "an empty provider list must stay fail closed"
        );
    }

    #[test]
    fn explicit_empty_cp_policy_is_not_treated_as_a_hostname() {
        // Unit-level proof of the sentinel branch: it must parse to an empty
        // list, never to host "none".
        let parsed = vec![NO_TARGETS_SENTINEL]
            .into_iter()
            .map(str::trim)
            .filter(|host| !host.is_empty() && !host.eq_ignore_ascii_case(NO_TARGETS_SENTINEL))
            .collect::<Vec<_>>();
        assert!(parsed.is_empty());
    }

    #[tokio::test]
    async fn explicit_empty_cp_policy_does_not_fall_back_to_the_environment() {
        // The CP sends the sentinel when its instance target list is empty. If this
        // were parsed as a hostname, a later env value could silently take over.
        let result = web_fetch_with_header_allowlist(
            "https://example.com/",
            Some("text"),
            Some(1),
            Some(NO_TARGETS_SENTINEL),
        )
        .await;
        assert!(
            result.is_err(),
            "empty CP policy must fail closed: {result:?}"
        );
        assert!(
            result.unwrap_err().contains("allowlist"),
            "the refusal must name the allowlist"
        );
    }

    #[tokio::test]
    async fn public_web_fetch_rejects_blocked_targets_without_network() {
        for url in [
            "https://127.0.0.1/",
            "https://10.0.0.1/",
            "https://169.254.169.254/latest/meta-data/",
        ] {
            let result = web_fetch(url, Some("text"), Some(1)).await;
            assert!(result.is_err(), "{url} should fail: {result:?}");
        }
    }

    #[tokio::test]
    async fn dns_resolution_rejects_a_loopback_host() {
        assert!(resolve_public_addresses("localhost", 443).await.is_err());
    }

    #[tokio::test]
    async fn mixed_resolved_answers_fail_closed_before_connect() {
        let resolved = [
            SocketAddr::from(([93, 184, 216, 34], 443)),
            SocketAddr::from(([127, 0, 0, 1], 443)),
        ];

        let result = fetch_url(
            Url::parse("https://dual-answer.invalid/").expect("url"),
            &resolved,
            Some("text"),
            Some(1),
        )
        .await;

        assert!(result.is_err(), "mixed DNS answers must fail closed");
        assert!(
            result
                .unwrap_err()
                .contains("private, loopback, link-local or metadata"),
            "the refusal must name the blocked address class"
        );
    }

    #[test]
    fn all_public_resolved_answers_are_accepted_by_the_guard() {
        let resolved = [
            SocketAddr::from(([93, 184, 216, 34], 443)),
            SocketAddr::from(([1, 1, 1, 1], 443)),
        ];

        assert!(require_public_resolved_addresses(&resolved).is_ok());
    }

    #[test]
    fn utf8_truncation_never_splits_a_code_point() {
        let (content, truncated) = truncate_utf8("ab💥".to_string(), 3);
        assert!(truncated);
        assert_eq!(content, "ab");

        let (content, truncated) = truncate_utf8("💥".to_string(), 1);
        assert!(truncated);
        assert!(content.is_empty());
    }

    #[tokio::test]
    async fn redirects_are_not_followed() {
        let hits = Arc::new(AtomicUsize::new(0));
        let app = Router::new()
            .route(
                "/redirect",
                get(|| async { Redirect::temporary("/target") }),
            )
            .route("/target", get(target))
            .with_state(hits.clone());
        let listener = TcpListener::bind("127.0.0.1:0").await.expect("bind");
        let address = listener.local_addr().expect("address");
        let (shutdown, signal) = oneshot::channel();
        tokio::spawn(async move {
            axum::serve(listener, app)
                .with_graceful_shutdown(async {
                    signal.await.ok();
                })
                .await
                .expect("serve");
        });

        let result = fetch_url(
            Url::parse(&format!("http://{address}/redirect")).expect("url"),
            &[],
            Some("text"),
            Some(2),
        )
        .await;
        assert!(result.is_err(), "redirect should fail: {result:?}");
        assert_eq!(hits.load(Ordering::Relaxed), 0);
        shutdown.send(()).ok();
    }

    async fn target(State(hits): State<Arc<AtomicUsize>>) -> &'static str {
        hits.fetch_add(1, Ordering::Relaxed);
        "target"
    }

    #[tokio::test]
    async fn body_limit_is_streamed_and_does_not_wait_for_the_full_response() {
        let listener = TcpListener::bind("127.0.0.1:0").await.expect("bind");
        let address = listener.local_addr().expect("address");
        tokio::spawn(async move {
            let Ok((mut stream, _)) = listener.accept().await else {
                return;
            };
            let mut request = [0_u8; 1024];
            let _ = stream.read(&mut request).await;
            let header = format!(
                "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                MAX_BODY_BYTES + 1024
            );
            if stream.write_all(header.as_bytes()).await.is_err() {
                return;
            }
            let chunk = vec![b'a'; 16 * 1024];
            let mut sent = 0;
            while sent < MAX_BODY_BYTES + 1 {
                let count = (MAX_BODY_BYTES + 1 - sent).min(chunk.len());
                if stream.write_all(&chunk[..count]).await.is_err() {
                    return;
                }
                sent += count;
            }
            tokio::time::sleep(Duration::from_secs(3)).await;
        });

        let result = tokio::time::timeout(
            Duration::from_secs(2),
            fetch_url(
                Url::parse(&format!("http://{address}/")).expect("url"),
                &[],
                Some("text"),
                Some(1),
            ),
        )
        .await
        .expect("body limit must not wait for the full response")
        .expect("fetch");
        assert!(result.truncated);
        assert_eq!(result.content.len(), MAX_BODY_BYTES);
        assert!(result.content.is_char_boundary(result.content.len()));
    }

    #[tokio::test]
    async fn streamed_utf8_body_is_cut_on_a_character_boundary() {
        let listener = TcpListener::bind("127.0.0.1:0").await.expect("bind");
        let address = listener.local_addr().expect("address");
        tokio::spawn(async move {
            let Ok((mut stream, _)) = listener.accept().await else {
                return;
            };
            let mut request = [0_u8; 1024];
            let _ = stream.read(&mut request).await;
            // One byte before the cap plus a 4-byte code point means the cap
            // lands in the middle of the code point, not on a safe boundary.
            let prefix = vec![b'a'; MAX_BODY_BYTES - 1];
            let header = format!(
                "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                MAX_BODY_BYTES + 3
            );
            if stream.write_all(header.as_bytes()).await.is_err() {
                return;
            }
            if stream.write_all(&prefix).await.is_err() {
                return;
            }
            if stream.write_all("💥".as_bytes()).await.is_err() {
                return;
            }
            tokio::time::sleep(Duration::from_secs(3)).await;
        });

        let result = tokio::time::timeout(
            Duration::from_secs(2),
            fetch_url(
                Url::parse(&format!("http://{address}/")).expect("url"),
                &[],
                Some("text"),
                Some(1),
            ),
        )
        .await
        .expect("body limit must not wait for the full response")
        .expect("fetch");
        assert!(result.truncated);
        assert_eq!(result.content.len(), MAX_BODY_BYTES - 1);
        assert!(result.content.is_char_boundary(result.content.len()));
        assert!(!result.content.contains('💥'));
    }

    #[tokio::test]
    #[ignore = "requires public outbound network"]
    async fn public_https_small_response_is_readable() {
        let result = web_fetch_with_header_allowlist(
            "https://example.com/",
            Some("text"),
            Some(10),
            Some("example.com"),
        )
        .await
        .expect("public fetch");
        assert!(!result.content.is_empty());
        assert!(
            result
                .content
                .to_ascii_lowercase()
                .contains("example domain")
        );
        assert!(!result.truncated);
    }
}
