//! Directional Runtime credentials.
//!
//! CP -> Runtime requests carry `X-Runtime-Inbound-Token`; Runtime -> CP
//! infrastructure callbacks keep using `Authorization: Bearer` with the
//! separate service token. Both values are mandatory in every environment.

use axum::http::{HeaderMap, HeaderName};
use sha2::{Digest, Sha256};

pub const INBOUND_HEADER: &str = "x-runtime-inbound-token";
pub const INBOUND_ENV: &str = "XIHE_RUNTIME_INBOUND_TOKEN";
pub const SERVICE_ENV: &str = "XIHE_RUNTIME_SERVICE_TOKEN";

/// Explicit values used only by in-process tests. Production builds never use them.
pub const TEST_INBOUND_TOKEN: &str = "xihe-runtime-test-inbound-token";
pub const TEST_SERVICE_TOKEN: &str = "xihe-runtime-test-service-token";

const PUBLIC_DEV_TOKEN: &str = "dev-token-not-secure";
const INBOUND_HEADER_NAME: HeaderName = HeaderName::from_static(INBOUND_HEADER);

#[cfg(not(test))]
fn read_token(key: &str) -> anyhow::Result<String> {
    let value = std::env::var(key)
        .map_err(|_| anyhow::anyhow!("{key} is required"))?
        .trim()
        .to_string();
    if value.is_empty() {
        anyhow::bail!("{key} must not be blank");
    }
    Ok(value)
}

#[cfg(test)]
fn test_or_env(key: &str, test_value: &str) -> anyhow::Result<String> {
    match std::env::var(key) {
        Ok(value) if !value.trim().is_empty() => Ok(value.trim().to_string()),
        _ => Ok(test_value.to_string()),
    }
}

/// Runtime inbound credential (CP -> Runtime).
pub fn inbound_token() -> anyhow::Result<String> {
    #[cfg(test)]
    {
        test_or_env(INBOUND_ENV, TEST_INBOUND_TOKEN)
    }
    #[cfg(not(test))]
    {
        read_token(INBOUND_ENV)
    }
}

/// Runtime infrastructure credential (Runtime -> CP).
pub fn service_token() -> anyhow::Result<String> {
    #[cfg(test)]
    {
        test_or_env(SERVICE_ENV, TEST_SERVICE_TOKEN)
    }
    #[cfg(not(test))]
    {
        read_token(SERVICE_ENV)
    }
}

/// Credential contract violations. Values are never included in a message.
pub fn credential_violations(lookup: &dyn Fn(&str) -> Option<String>) -> Vec<String> {
    let inbound = lookup(INBOUND_ENV).unwrap_or_default().trim().to_string();
    let service = lookup(SERVICE_ENV).unwrap_or_default().trim().to_string();
    let mut violations = Vec::new();
    for (key, value) in [
        (INBOUND_ENV, inbound.as_str()),
        (SERVICE_ENV, service.as_str()),
    ] {
        if value.is_empty() {
            violations.push(format!("{key}: required in every environment"));
        } else if value == PUBLIC_DEV_TOKEN {
            violations.push(format!(
                "{key}: public dev token is forbidden in every environment"
            ));
        }
    }
    if !inbound.is_empty() && !service.is_empty() && inbound == service {
        violations.push(format!(
            "{INBOUND_ENV} and {SERVICE_ENV}: must not share one secret"
        ));
    }
    violations
}

/// Refuse startup unless both directional credentials are present and distinct.
pub fn validate_startup() -> anyhow::Result<()> {
    let lookup = |key: &str| std::env::var(key).ok();
    let violations = credential_violations(&lookup);
    if violations.is_empty() {
        return Ok(());
    }
    anyhow::bail!(
        "Runtime credential configuration rejected in every environment:\n - {}",
        violations.join("\n - ")
    )
}

/// Constant-time check of the inbound header. A missing credential is closed.
pub fn has_inbound_auth(headers: &HeaderMap) -> bool {
    let Ok(expected) = inbound_token() else {
        tracing::error!(
            error_code = "RUNTIME_CREDENTIAL_MISSING",
            "Runtime inbound credential is unavailable"
        );
        return false;
    };
    headers
        .get(&INBOUND_HEADER_NAME)
        .and_then(|value| value.to_str().ok())
        .is_some_and(|presented| !presented.is_empty() && constant_time_eq(presented, &expected))
}

fn constant_time_eq(left: &str, right: &str) -> bool {
    let left = Sha256::digest(left.as_bytes());
    let right = Sha256::digest(right.as_bytes());
    let mut different = 0u8;
    for (a, b) in left.iter().zip(right.iter()) {
        different |= a ^ b;
    }
    different == 0
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashMap;

    fn lookup_of(pairs: &[(&str, &str)]) -> impl Fn(&str) -> Option<String> {
        let map: HashMap<String, String> = pairs
            .iter()
            .map(|(key, value)| ((*key).to_string(), (*value).to_string()))
            .collect();
        move |key: &str| map.get(key).cloned()
    }

    #[test]
    fn accepts_two_distinct_strong_tokens() {
        let lookup = lookup_of(&[
            (INBOUND_ENV, "inbound-secret-value"),
            (SERVICE_ENV, "service-secret-value"),
        ]);
        assert!(credential_violations(&lookup).is_empty());
    }

    #[test]
    fn rejects_missing_blank_public_and_duplicate_tokens() {
        let missing = lookup_of(&[]);
        assert_eq!(credential_violations(&missing).len(), 2);

        let blank = lookup_of(&[(INBOUND_ENV, "   "), (SERVICE_ENV, "")]);
        assert_eq!(credential_violations(&blank).len(), 2);

        let public = lookup_of(&[
            (INBOUND_ENV, PUBLIC_DEV_TOKEN),
            (SERVICE_ENV, "service-secret-value"),
        ]);
        assert!(credential_violations(&public)[0].contains("public dev token"));

        let duplicate = lookup_of(&[
            (INBOUND_ENV, "same-secret-value"),
            (SERVICE_ENV, "same-secret-value"),
        ]);
        assert!(credential_violations(&duplicate)[0].contains("must not share"));
    }

    #[test]
    fn inbound_header_must_match_exactly() {
        let mut headers = HeaderMap::new();
        headers.insert(
            INBOUND_HEADER_NAME,
            TEST_INBOUND_TOKEN.parse().expect("test header"),
        );
        assert!(has_inbound_auth(&headers));

        headers.insert(
            INBOUND_HEADER_NAME,
            "wrong-test-inbound-token".parse().expect("wrong header"),
        );
        assert!(!has_inbound_auth(&headers));
    }
}
