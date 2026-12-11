//! PLAN-0307 T3.4 (decisions #7/#25/#32): distributed fail-fast for dangerous factory defaults.
//!
//! Runs after the config chain is loaded and validates the effective values. With an explicit
//! `XIHE_ENV=prod` any insecure default refuses startup and lists the offending keys plus the
//! fix; in dev/test (or unset, defaulting to dev) the same findings are only WARNed, and the
//! release gate must force an explicit `prod`. No per-module prod profile.
//!
//! The key list mirrors `spec/config-env-target.md` §6 and is duplicated per module by design
//! (no shared runtime dependency); keep the three implementations in sync.

use crate::runtime_auth;
use std::collections::HashSet;
use std::sync::LazyLock;

const PROD_ENV_NAME: &str = "prod";

/// Internal service/operator credentials are never data-plane child env.
///
/// The match is intentionally narrow: `XIHE_*_TOKEN` / `XIHE_*_SECRET`.
/// Provider credentials with a vendor-specific name remain governed by the
/// existing env allowlists and secretRefs contract; they are not internal
/// service credentials.
#[must_use]
pub fn is_reserved_service_secret_key(key: &str) -> bool {
    let upper = key.to_ascii_uppercase();
    upper.starts_with("XIHE_") && (upper.ends_with("_TOKEN") || upper.ends_with("_SECRET"))
}

static INSECURE_JWT_SECRETS: LazyLock<HashSet<&'static str>> = LazyLock::new(|| {
    HashSet::from([
        "xihe-cp-jwt-secret-key-change-in-production",
        "dev-jwt-secret-key-do-not-use-in-production-please-change",
    ])
});

/// Return human-readable violations of the dangerous-defaults contract.
pub fn collect_violations(lookup: &dyn Fn(&str) -> Option<String>) -> Vec<String> {
    let mut violations = Vec::new();

    if let Some(secret) = lookup("XIHE_CP_JWT_SECRET")
        && INSECURE_JWT_SECRETS.contains(secret.as_str())
    {
        violations.push(
            "XIHE_CP_JWT_SECRET: factory/placeholder secret is in use \
             (generate a random secret, e.g. `openssl rand -base64 48`)"
                .to_string(),
        );
    }
    violations.extend(runtime_auth::credential_violations(lookup));
    if lookup("XIHE_CP_OAUTH_ALLOW_DEV_KEY").as_deref() == Some("true") {
        violations.push(
            "XIHE_CP_OAUTH_ALLOW_DEV_KEY: must be `false` in prod \
             (dev fallback encryption key would be accepted)"
                .to_string(),
        );
    }
    if lookup("XIHE_CP_PROVIDER_CREDENTIALS_ALLOW_DEV_KEY").as_deref() == Some("true") {
        violations.push(
            "XIHE_CP_PROVIDER_CREDENTIALS_ALLOW_DEV_KEY: must be `false` in prod \
             (dev fallback encryption key would be accepted)"
                .to_string(),
        );
    }
    if lookup("XIHE_CP_CREDENTIALS_ALLOW_DEV_KEY").as_deref() == Some("true") {
        violations.push(
            "XIHE_CP_CREDENTIALS_ALLOW_DEV_KEY: must be `false` in prod \
             (dev fallback encryption key would be accepted)"
                .to_string(),
        );
    }
    if is_blank(lookup("XIHE_CP_OAUTH_ENCRYPTION_KEY")) {
        violations.push(
            "XIHE_CP_OAUTH_ENCRYPTION_KEY: required in prod (provide a base64 key)".to_string(),
        );
    }
    if is_blank(lookup("XIHE_CP_PROVIDER_CREDENTIALS_KEY")) {
        violations.push(
            "XIHE_CP_PROVIDER_CREDENTIALS_KEY: required in prod (provide a base64 key)".to_string(),
        );
    }
    if is_blank(lookup("XIHE_CP_CREDENTIALS_KEY"))
        && is_blank(lookup("XIHE_CP_CREDENTIALS_KEY_RING"))
    {
        violations.push(
            "XIHE_CP_CREDENTIALS_KEY: required in prod (provide a base64 key or a key ring)"
                .to_string(),
        );
    }
    violations
}

/// Validate the effective configuration; returns an error when prod is explicitly requested.
pub fn enforce() -> anyhow::Result<()> {
    let lookup = |key: &str| std::env::var(key).ok();
    let env_name = std::env::var("XIHE_ENV").unwrap_or_else(|_| "dev".to_string());
    let credential_violations = runtime_auth::credential_violations(&lookup);
    if !credential_violations.is_empty() {
        tracing::error!(
            "Refusing to start: directional service credentials are incomplete:\n - {}",
            credential_violations.join("\n - ")
        );
        anyhow::bail!("Runtime credential configuration rejected in every environment");
    }
    let violations = collect_violations(&lookup);
    if violations.is_empty() {
        return Ok(());
    }
    let body = violations.join("\n - ");
    if env_name == PROD_ENV_NAME {
        tracing::error!(
            "Refusing to start: insecure default configuration in prod mode:\n - {}\n\
             Fix the keys above (set real secrets / disable dev keys), then restart.",
            body
        );
        anyhow::bail!("Insecure default configuration rejected in prod mode");
    }
    tracing::warn!(
        "Insecure default configuration detected ({} mode: WARN only; a prod start would \
         refuse):\n - {}\nFix before deploying to prod.",
        env_name,
        body
    );
    Ok(())
}

fn is_blank(value: Option<String>) -> bool {
    value.map(|item| item.trim().is_empty()).unwrap_or(true)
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
    fn collect_violations_flags_all_dangerous_defaults() {
        let lookup = lookup_of(&[
            (
                "XIHE_CP_JWT_SECRET",
                "xihe-cp-jwt-secret-key-change-in-production",
            ),
            ("XIHE_RUNTIME_INBOUND_TOKEN", "dev-token-not-secure"),
            ("XIHE_RUNTIME_SERVICE_TOKEN", "dev-token-not-secure"),
            ("XIHE_CP_OAUTH_ALLOW_DEV_KEY", "true"),
            ("XIHE_CP_PROVIDER_CREDENTIALS_ALLOW_DEV_KEY", "true"),
            ("XIHE_CP_CREDENTIALS_ALLOW_DEV_KEY", "true"),
        ]);
        // jwt + two public tokens + their shared-value violation + 3 flags
        // + 3 empty-required encryption keys.
        assert_eq!(collect_violations(&lookup).len(), 10);
    }

    #[test]
    fn collect_violations_accepts_secure_values() {
        let lookup = lookup_of(&[
            ("XIHE_CP_JWT_SECRET", "a-real-random-secret"),
            ("XIHE_RUNTIME_INBOUND_TOKEN", "inbound-service-token"),
            ("XIHE_RUNTIME_SERVICE_TOKEN", "outbound-service-token"),
            ("XIHE_CP_OAUTH_ALLOW_DEV_KEY", "false"),
            ("XIHE_CP_PROVIDER_CREDENTIALS_ALLOW_DEV_KEY", "false"),
            ("XIHE_CP_CREDENTIALS_ALLOW_DEV_KEY", "false"),
            ("XIHE_CP_OAUTH_ENCRYPTION_KEY", "base64-key"),
            ("XIHE_CP_PROVIDER_CREDENTIALS_KEY", "base64-key"),
            ("XIHE_CP_CREDENTIALS_KEY", "base64-key"),
        ]);
        assert!(collect_violations(&lookup).is_empty());
    }

    #[test]
    fn credential_key_ring_satisfies_prod_requirement() {
        let lookup = lookup_of(&[("XIHE_CP_CREDENTIALS_KEY_RING", "{\"v1\":\"base64-key\"}")]);
        assert!(
            collect_violations(&lookup)
                .iter()
                .all(|item| !item.starts_with("XIHE_CP_CREDENTIALS_KEY"))
        );
    }

    #[test]
    fn credential_dev_key_flag_is_flagged() {
        let lookup = lookup_of(&[
            ("XIHE_CP_CREDENTIALS_ALLOW_DEV_KEY", "true"),
            ("XIHE_CP_CREDENTIALS_KEY", "base64-key"),
        ]);
        assert!(
            collect_violations(&lookup)
                .iter()
                .any(|item| item.starts_with("XIHE_CP_CREDENTIALS_ALLOW_DEV_KEY"))
        );
    }

    /// prod + 其余密钥全配好 + 只漏两个方向性 Runtime 凭据。
    #[test]
    fn missing_service_token_is_a_prod_violation() {
        let lookup = lookup_of(&[
            ("XIHE_CP_JWT_SECRET", "a-real-random-secret"),
            ("XIHE_CP_OAUTH_ALLOW_DEV_KEY", "false"),
            ("XIHE_CP_PROVIDER_CREDENTIALS_ALLOW_DEV_KEY", "false"),
            ("XIHE_CP_CREDENTIALS_ALLOW_DEV_KEY", "false"),
            ("XIHE_CP_OAUTH_ENCRYPTION_KEY", "base64-key"),
            ("XIHE_CP_PROVIDER_CREDENTIALS_KEY", "base64-key"),
            ("XIHE_CP_CREDENTIALS_KEY", "base64-key"),
        ]);
        let violations = collect_violations(&lookup);
        assert_eq!(violations.len(), 2, "{violations:?}");
        assert!(
            violations
                .iter()
                .any(|item| item.starts_with("XIHE_RUNTIME_INBOUND_TOKEN")
                    && item.contains("required in every environment"))
        );
        assert!(
            violations
                .iter()
                .any(|item| item.starts_with("XIHE_RUNTIME_SERVICE_TOKEN")
                    && item.contains("required in every environment"))
        );
    }

    #[test]
    fn blank_service_token_is_named_required_not_dev_token() {
        let lookup = lookup_of(&[
            ("XIHE_CP_JWT_SECRET", "a-real-random-secret"),
            ("XIHE_CP_OAUTH_ENCRYPTION_KEY", "base64-key"),
            ("XIHE_CP_PROVIDER_CREDENTIALS_KEY", "base64-key"),
            ("XIHE_CP_CREDENTIALS_KEY", "base64-key"),
            ("XIHE_RUNTIME_INBOUND_TOKEN", "   "),
        ]);
        let cp = collect_violations(&lookup)
            .into_iter()
            .find(|item| item.starts_with("XIHE_RUNTIME_INBOUND_TOKEN"))
            .expect("blank token must be a violation");
        assert!(cp.contains("required in every environment"), "{cp}");
    }

    #[test]
    fn strong_service_tokens_pass_unchanged() {
        let lookup = lookup_of(&[
            ("XIHE_CP_JWT_SECRET", "a-real-random-secret"),
            ("XIHE_RUNTIME_INBOUND_TOKEN", "inbound-service-token"),
            ("XIHE_RUNTIME_SERVICE_TOKEN", "outbound-service-token"),
            ("XIHE_CP_OAUTH_ALLOW_DEV_KEY", "false"),
            ("XIHE_CP_PROVIDER_CREDENTIALS_ALLOW_DEV_KEY", "false"),
            ("XIHE_CP_CREDENTIALS_ALLOW_DEV_KEY", "false"),
            ("XIHE_CP_OAUTH_ENCRYPTION_KEY", "base64-key"),
            ("XIHE_CP_PROVIDER_CREDENTIALS_KEY", "base64-key"),
            ("XIHE_CP_CREDENTIALS_KEY", "base64-key"),
        ]);
        assert!(collect_violations(&lookup).is_empty());
    }

    #[test]
    fn reserved_service_secret_key_match_is_narrow_and_case_insensitive() {
        for key in [
            "XIHE_RUNTIME_INBOUND_TOKEN",
            "xihe_operator_token",
            "XIHE_TEST_SECRET",
        ] {
            assert!(is_reserved_service_secret_key(key), "{key}");
        }
        for key in [
            "OPENAI_API_KEY",
            "XIHE_TELEMETRY_TOKEN_COUNT",
            "PATH",
            "XIHE_PLUGIN_VALUE",
        ] {
            assert!(!is_reserved_service_secret_key(key), "{key}");
        }
    }
}
