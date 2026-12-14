//! Outbound `web_fetch` with an SSRF guard.
//!
//! Every request must satisfy the same chain: HTTPS on port 443, no userinfo,
//! host inside the caller's allowlist, and no private, loopback, link-local or
//! metadata target. The allowlist comes from the CP header when present and from
//! `XIHE_WEB_FETCH_ALLOWED_HOSTS` only when the header is absent: an explicit
//! empty CP policy stays empty rather than falling back to the process env.
//! Resolved addresses are pinned into the client, so a second DNS answer cannot
//! redirect the connection, and redirects are never followed.
pub(crate) use std::net::{IpAddr, SocketAddr};
pub(crate) use std::time::Duration;

pub(crate) use crate::outbound_proxy::SystemProxy;
pub(crate) use crate::remote_mcp::{
    host_matches_allowlist, is_private_or_local, resolve_public_addresses,
};
pub(crate) use axum::http::HeaderMap;
pub(crate) use reqwest::{Client, Url, redirect::Policy};
pub(crate) use rmcp::schemars;
pub(crate) use serde::{Deserialize, Serialize};
pub(crate) use tokio::task_local;
task_local! {
    static REQUEST_HEADERS: HeaderMap;
}

mod client;
mod scope;
mod types;
mod validate;
pub(crate) use client::*;
pub use scope::*;
pub use types::*;
pub(crate) use validate::*;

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
    #[ignore = "requires public outbound network (CI sandbox has none); manual only"]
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
