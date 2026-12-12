use super::*;

/// Candidate browser binaries, in product preference order. System Edge/Chrome only —
/// no bundled Chromium in the MVP.
pub(crate) fn candidate_executables() -> Vec<PathBuf> {
    if let Ok(explicit) = std::env::var(ENV_EXECUTABLE) {
        let trimmed = explicit.trim();
        if !trimmed.is_empty() {
            return vec![PathBuf::from(trimmed)];
        }
    }
    #[allow(unused_mut)]
    let mut candidates: Vec<PathBuf> = Vec::new();
    #[cfg(windows)]
    {
        for path in [
            r"C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe",
            r"C:\Program Files\Microsoft\Edge\Application\msedge.exe",
            r"C:\Program Files\Google\Chrome\Application\chrome.exe",
            r"C:\Program Files (x86)\Google\Chrome\Application\chrome.exe",
        ] {
            candidates.push(PathBuf::from(path));
        }
    }
    #[cfg(not(windows))]
    {
        for name in [
            "google-chrome",
            "chromium",
            "chromium-browser",
            "microsoft-edge",
        ] {
            candidates.push(PathBuf::from(name));
        }
    }
    candidates
}

pub(crate) fn resolve_executable() -> BrowserResult<PathBuf> {
    for candidate in candidate_executables() {
        if candidate.is_absolute() {
            if candidate.is_file() {
                return Ok(candidate);
            }
            continue;
        }
        if let Some(found) = find_on_path(&candidate) {
            return Ok(found);
        }
    }
    Err(BrowserError::new(
        ERROR_NOT_INSTALLED,
        "no system Edge/Chrome found; set XIHE_BROWSER_EXECUTABLE to a Chromium-compatible binary",
    ))
}

pub(crate) fn find_on_path(name: &Path) -> Option<PathBuf> {
    let path_var = std::env::var_os("PATH")?;
    for dir in std::env::split_paths(&path_var) {
        let candidate = dir.join(name);
        if candidate.is_file() {
            return Some(candidate);
        }
        #[cfg(windows)]
        {
            let with_exe = dir.join(format!("{}.exe", name.display()));
            if with_exe.is_file() {
                return Some(with_exe);
            }
        }
    }
    None
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) struct OriginParts {
    pub(crate) scheme: String,
    pub(crate) host: String,
    pub(crate) port: Option<u16>,
}

pub(crate) fn parse_origin(raw: &str) -> Option<OriginParts> {
    let parsed = url::Url::parse(raw.trim()).ok()?;
    let scheme = parsed.scheme().to_ascii_lowercase();
    if !matches!(scheme.as_str(), "http" | "https") {
        return None;
    }
    if !parsed.username().is_empty() || parsed.password().is_some() {
        return None;
    }
    let host = parsed
        .host_str()?
        .trim_matches(['[', ']'])
        .to_ascii_lowercase();
    if host.is_empty() || host.contains('*') {
        return None;
    }
    let port = parsed.port();
    // Port 0 is never a usable TCP destination; CP rejects it at save time, runtime must too.
    if port == Some(0) {
        return None;
    }
    Some(OriginParts { scheme, host, port })
}

pub(crate) fn render_origin(origin: &OriginParts) -> String {
    let host = if origin.host.contains(':') {
        format!("[{}]", origin.host)
    } else {
        origin.host.clone()
    };
    match origin.port {
        Some(port) => format!("{}://{}:{}", origin.scheme, host, port),
        None => format!("{}://{}", origin.scheme, host),
    }
}

pub(crate) fn is_loopback_host(host: &str) -> bool {
    matches!(host, "localhost" | "127.0.0.1" | "::1")
}

pub(crate) fn default_port(scheme: &str) -> u16 {
    if scheme == "https" { 443 } else { 80 }
}

pub(crate) fn origin_matches(target: &OriginParts, rule: &OriginParts) -> bool {
    if target.scheme != rule.scheme || target.host != rule.host {
        return false;
    }
    // Exact origin match: host and scheme already match, now the effective ports must too.
    // There is deliberately no "loopback entry without a port covers every local port"
    // shortcut - that let instance A's browser surface reach instance B's loopback ports.
    let rule_port = rule.port.unwrap_or_else(|| default_port(&rule.scheme));
    let target_port = target.port.unwrap_or_else(|| default_port(&target.scheme));
    rule_port == target_port
}

/// Parse one allowlist entry and enforce the explicit-port rule for loopback hosts.
///
/// A loopback entry must pin the exact port it is allowed to reach. Without this, one
/// administrator-typed `http://127.0.0.1` would allow every local port on the machine,
/// including other Xihe instances. Non-loopback hosts keep normal origin semantics
/// (an omitted port means the scheme default).
pub(crate) fn parse_allowlist_origin(raw: &str) -> Option<OriginParts> {
    let origin = parse_origin(raw)?;
    if is_loopback_host(&origin.host) && origin.port.is_none() {
        return None;
    }
    Some(origin)
}

/// Parse one allowlist entry (`scheme://host[:port]`) into its normalized origin.
pub(crate) fn normalize_origin(raw: &str) -> Option<String> {
    parse_allowlist_origin(raw).map(|origin| render_origin(&origin))
}

/// Validate a navigation target against the configured origin allowlist.
///
/// Returns the normalized URL string on success. An empty allowlist blocks everything —
/// fail closed, not "allow by default".
pub fn check_origin(raw_url: &str, allowed_origins: &[String]) -> BrowserResult<String> {
    let trimmed = raw_url.trim();
    let parsed = url::Url::parse(trimmed).map_err(|error| {
        BrowserError::new(ERROR_ORIGIN_BLOCKED, format!("unparsable url ({error})"))
    })?;
    match parsed.scheme() {
        "http" | "https" => {}
        other => {
            return Err(BrowserError::new(
                ERROR_ORIGIN_BLOCKED,
                format!("scheme '{other}' is not allowed; only http/https"),
            ));
        }
    }
    let target = parse_origin(trimmed)
        .ok_or_else(|| BrowserError::new(ERROR_ORIGIN_BLOCKED, "url has no usable origin"))?;
    let blocked_origin = render_origin(&target);
    if allowed_origins.is_empty() {
        return Err(BrowserError::new(
            ERROR_ORIGIN_BLOCKED,
            format!(
                "browser origin allowlist is empty; add {blocked_origin} in \
                 Settings > Instance > Browser Tools"
            ),
        ));
    }
    if !allowed_origins
        .iter()
        .filter_map(|allowed| parse_allowlist_origin(allowed))
        .any(|allowed| origin_matches(&target, &allowed))
    {
        return Err(BrowserError::new(
            ERROR_ORIGIN_BLOCKED,
            format!(
                "origin {blocked_origin} is not in the allowlist; add it in \
                 Settings > Instance > Browser Tools"
            ),
        ));
    }
    Ok(parsed.to_string())
}

#[derive(Debug, Deserialize)]
pub(crate) struct SavedAllowlist {
    #[serde(default)]
    pub(crate) origins: Vec<String>,
}

pub(crate) fn allowlist_path() -> PathBuf {
    device::resolve_state_dir().join(ALLOWLIST_RELATIVE_PATH)
}

pub(crate) fn load_allowlist_file(path: &Path) -> Option<Vec<String>> {
    let raw = fs::read_to_string(path).ok()?;
    let saved: SavedAllowlist = serde_json::from_str(&raw).ok()?;
    Some(
        saved
            .origins
            .into_iter()
            .filter_map(|origin| normalize_origin(&origin))
            .collect(),
    )
}

pub(crate) fn load_env_allowlist() -> Vec<String> {
    std::env::var(ENV_ALLOWED_ORIGINS)
        .ok()
        .map(|raw| {
            raw.split(',')
                .filter_map(normalize_origin)
                .collect::<Vec<_>>()
        })
        .unwrap_or_default()
}

pub(crate) fn load_runtime_allowlist() -> Vec<String> {
    let path = allowlist_path();
    if path.is_file() {
        return load_allowlist_file(&path).unwrap_or_else(|| {
            tracing::warn!(
                path = %path.display(),
                "browser allowlist file is unreadable; failing closed"
            );
            Vec::new()
        });
    }
    load_env_allowlist()
}

pub(crate) fn truncate_chars(text: &str, limit: usize) -> (String, bool) {
    if text.chars().count() <= limit {
        return (text.to_string(), false);
    }
    let truncated: String = text.chars().take(limit).collect();
    (truncated, true)
}

/// A snapshot ref is `r` followed by at least one digit. Anything else (including the
/// bare `r` and CSS selectors such as `[role]`) stays a selector.
pub(crate) fn is_ref_shaped(raw: &str) -> bool {
    raw.len() > 1 && raw.starts_with('r') && raw[1..].chars().all(|c| c.is_ascii_digit())
}
