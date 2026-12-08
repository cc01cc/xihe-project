//! D-2034: system/direct outbound proxy mode for Runtime egress.
//!
//! Runtime is a separate process from CP, so it reads the same `XIHE_OUTBOUND_PROXY_MODE` value
//! and the same static `HTTP(S)_PROXY`/`NO_PROXY` environment. There is no PAC, auto-discovery,
//! explicit proxy authentication or per-request proxy registry here.

use reqwest::{ClientBuilder, NoProxy, Proxy, Url};

pub const MODE_ENV: &str = "XIHE_OUTBOUND_PROXY_MODE";

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum OutboundProxyMode {
    System,
    Direct,
}

impl OutboundProxyMode {
    pub fn parse(raw: Option<&str>) -> Result<Self, String> {
        match raw.map(str::trim).filter(|value| !value.is_empty()) {
            None => Ok(Self::System),
            Some("system") => Ok(Self::System),
            Some("direct") => Ok(Self::Direct),
            Some(other) => Err(format!(
                "OUTBOUND_PROXY_MODE_INVALID: outbound proxy mode must be 'system' or 'direct', got {other}"
            )),
        }
    }

    pub fn from_env() -> Result<Self, String> {
        let raw = std::env::var(MODE_ENV).ok();
        Self::parse(raw.as_deref())
    }
}

#[derive(Clone, Debug)]
struct ProxyEndpoint {
    host: String,
    port: u16,
}

#[derive(Clone, Debug)]
pub struct SystemProxy {
    mode: OutboundProxyMode,
    https_proxy: Option<ProxyEndpoint>,
    http_proxy: Option<ProxyEndpoint>,
    no_proxy: Vec<String>,
    config_error: Option<String>,
}

impl SystemProxy {
    pub fn from_env() -> Self {
        Self::from_lookup(|key| std::env::var(key).ok())
    }

    pub fn from_lookup(mut get: impl FnMut(&str) -> Option<String>) -> Self {
        let mode = match OutboundProxyMode::parse(get(MODE_ENV).as_deref()) {
            Ok(mode) => mode,
            Err(error) => {
                return Self {
                    mode: OutboundProxyMode::System,
                    https_proxy: None,
                    http_proxy: None,
                    no_proxy: Vec::new(),
                    config_error: Some(error),
                };
            }
        };
        let mut config_error = None;
        let https_proxy = match first_non_blank(get("HTTPS_PROXY"), get("https_proxy")) {
            Some(raw) => match parse_proxy(&raw) {
                Ok(endpoint) => Some(endpoint),
                Err(error) => {
                    config_error = Some(error);
                    None
                }
            },
            None => None,
        };
        let http_proxy = match first_non_blank(get("HTTP_PROXY"), get("http_proxy")) {
            Some(raw) => match parse_proxy(&raw) {
                Ok(endpoint) => Some(endpoint),
                Err(error) => {
                    config_error.get_or_insert(error);
                    None
                }
            },
            None => None,
        };
        let no_proxy = first_non_blank(get("NO_PROXY"), get("no_proxy"))
            .map(|raw| {
                raw.split([',', ' ', '\t'])
                    .map(str::trim)
                    .filter(|entry| !entry.is_empty())
                    .map(ToOwned::to_owned)
                    .collect::<Vec<_>>()
            })
            .unwrap_or_default();
        Self {
            mode,
            https_proxy,
            http_proxy,
            no_proxy,
            config_error,
        }
    }

    pub fn mode(&self) -> OutboundProxyMode {
        self.mode
    }

    /// Apply the effective mode to one client builder for one target URL.
    pub fn apply(&self, builder: ClientBuilder, target: &Url) -> Result<ClientBuilder, String> {
        if let Some(error) = self.config_error.as_deref() {
            return Err(error.to_owned());
        }
        let builder = builder.no_proxy();
        if self.mode == OutboundProxyMode::Direct {
            return Ok(builder);
        }
        let endpoint = match target.scheme() {
            "https" => self.https_proxy.as_ref().or(self.http_proxy.as_ref()),
            "http" => self.http_proxy.as_ref(),
            _ => None,
        };
        let Some(endpoint) = endpoint else {
            return Ok(builder);
        };
        if no_proxy_matches(&self.no_proxy, target) {
            return Ok(builder);
        }
        let proxy_url = format!("http://{}:{}", endpoint.host, endpoint.port);
        let proxy = Proxy::all(&proxy_url)
            .map_err(|error| format!("OUTBOUND_PROXY_URL_INVALID: {error}"))?;
        let proxy = if self.no_proxy.is_empty() {
            proxy
        } else {
            proxy.no_proxy(NoProxy::from_string(&self.no_proxy.join(",")))
        };
        Ok(builder.proxy(proxy))
    }

    pub fn environment_summary(&self) -> String {
        if let Some(error) = self.config_error.as_deref() {
            return error.to_owned();
        }
        if self.https_proxy.is_none() && self.http_proxy.is_none() {
            return "none".to_owned();
        }
        let mut values = Vec::new();
        if self.https_proxy.is_some() {
            values.push("HTTPS_PROXY");
        }
        if self.http_proxy.is_some() {
            values.push("HTTP_PROXY");
        }
        if !self.no_proxy.is_empty() {
            values.push("NO_PROXY");
        }
        values.join(",")
    }
}

fn first_non_blank(first: Option<String>, second: Option<String>) -> Option<String> {
    first
        .filter(|value| !value.trim().is_empty())
        .or_else(|| second.filter(|value| !value.trim().is_empty()))
}

fn parse_proxy(raw: &str) -> Result<ProxyEndpoint, String> {
    let parsed =
        Url::parse(raw.trim()).map_err(|error| format!("OUTBOUND_PROXY_URL_INVALID: {error}"))?;
    if parsed.scheme() != "http" {
        return Err("OUTBOUND_PROXY_SCHEME_UNSUPPORTED: system proxy must use http://".to_owned());
    }
    if !parsed.username().is_empty() || parsed.password().is_some() {
        return Err(
            "OUTBOUND_PROXY_AUTH_UNSUPPORTED: system proxy credentials are not supported in this MVP"
                .to_owned(),
        );
    }
    let host = parsed
        .host_str()
        .ok_or_else(|| "OUTBOUND_PROXY_URL_INVALID: system proxy host is missing".to_owned())?;
    let port = parsed.port().unwrap_or(80);
    Ok(ProxyEndpoint {
        host: host.trim_matches(['[', ']']).to_owned(),
        port,
    })
}

fn no_proxy_matches(entries: &[String], target: &Url) -> bool {
    let Some(host) = target.host_str() else {
        return false;
    };
    let host = host.trim_matches(['[', ']']).to_ascii_lowercase();
    let port = target.port_or_known_default().unwrap_or(0);
    for raw in entries {
        let entry = raw.trim().to_ascii_lowercase();
        if entry.is_empty() {
            continue;
        }
        if entry == "*" {
            return true;
        }
        let mut entry_host = entry.as_str();
        let mut entry_port = None;
        if let Some((candidate_host, candidate_port)) = entry.rsplit_once(':') {
            if !candidate_host.contains(':')
                && !candidate_port.is_empty()
                && candidate_port.chars().all(|ch| ch.is_ascii_digit())
            {
                entry_host = candidate_host;
                entry_port = candidate_port.parse::<u16>().ok();
            }
        }
        if entry_port.is_some_and(|value| value != port) {
            continue;
        }
        if let Some(suffix) = entry_host.strip_prefix("*.") {
            if host == suffix || host.ends_with(&format!(".{suffix}")) {
                return true;
            }
            continue;
        }
        if let Some(suffix) = entry_host.strip_prefix('.') {
            if host == suffix || host.ends_with(&format!(".{suffix}")) {
                return true;
            }
            continue;
        }
        if host == entry_host {
            return true;
        }
    }
    false
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashMap;

    fn proxy(env: &[(&str, &str)]) -> SystemProxy {
        let map: HashMap<String, String> = env
            .iter()
            .map(|(key, value)| ((*key).to_owned(), (*value).to_owned()))
            .collect();
        SystemProxy::from_lookup(|key| map.get(key).cloned())
    }

    fn url(raw: &str) -> Url {
        Url::parse(raw).unwrap()
    }

    #[test]
    fn defaults_to_system_and_falls_back_to_direct_without_env() {
        let resolver = proxy(&[]);
        assert_eq!(resolver.mode(), OutboundProxyMode::System);
        assert_eq!(resolver.environment_summary(), "none");
        let builder = resolver
            .apply(ClientBuilder::new(), &url("https://example.com/"))
            .unwrap();
        let _ = builder.build().unwrap();
    }

    #[test]
    fn direct_ignores_even_a_configured_proxy() {
        let resolver = proxy(&[
            ("XIHE_OUTBOUND_PROXY_MODE", "direct"),
            ("HTTPS_PROXY", "http://127.0.0.1:18080"),
        ]);
        assert_eq!(resolver.mode(), OutboundProxyMode::Direct);
        let _ = resolver
            .apply(ClientBuilder::new(), &url("https://example.com/"))
            .unwrap();
    }

    #[test]
    fn system_uses_no_proxy_and_rejects_authentication() {
        let resolver = proxy(&[
            ("HTTPS_PROXY", "http://proxy.test:8080"),
            ("NO_PROXY", ".internal.test,example.org"),
        ]);
        assert!(no_proxy_matches(
            &resolver.no_proxy,
            &url("https://api.internal.test/")
        ));
        assert!(no_proxy_matches(
            &resolver.no_proxy,
            &url("https://example.org/")
        ));
        assert!(!no_proxy_matches(
            &resolver.no_proxy,
            &url("https://example.com/")
        ));

        let auth = proxy(&[("HTTPS_PROXY", "http://user:pass@proxy.test:8080")]);
        assert!(
            auth.config_error
                .as_deref()
                .is_some_and(|error| error.contains("OUTBOUND_PROXY_AUTH_UNSUPPORTED"))
        );
        assert!(auth.https_proxy.is_none());
    }

    #[test]
    fn invalid_mode_is_reported_not_silently_downgraded() {
        let resolver = proxy(&[("XIHE_OUTBOUND_PROXY_MODE", "auto")]);
        assert!(
            resolver
                .apply(ClientBuilder::new(), &url("https://example.com/"))
                .unwrap_err()
                .contains("OUTBOUND_PROXY_MODE_INVALID")
        );
    }
}
