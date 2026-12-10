//! Locally verifiable run-bound Lease.
//!
//! CP signs a compact token with the same directional inbound secret that
//! authenticates CP -> Runtime. Runtime can therefore verify signature,
//! audience, run/workspace binding, operation mask and expiry without calling
//! CP. Revocations are copied after the CP terminal transaction commits and
//! persisted so a Runtime restart does not silently accept an old Lease.

use base64::Engine as _;
use chrono::{DateTime, Duration, Utc};
use serde::Deserialize;
use sha2::{Digest, Sha256};
use std::collections::BTreeMap;
use std::path::{Path, PathBuf};
use std::sync::RwLock;

pub const LEASE_HEADER: &str = "x-xh-run-lease";
pub const PREFIX: &str = "xhlease.v1";
pub const AUDIENCE: &str = "xihe-run-bound";
pub const MAX_CLOCK_SKEW_SECS: i64 = 60;

pub const OP_AGENT_CHECKPOINT: u64 = 1 << 0;
pub const OP_TOOL_AUDIT: u64 = 1 << 1;
pub const OP_CONTEXT: u64 = 1 << 2;
pub const OP_CHAT_RUN: u64 = 1 << 3;
pub const OP_ATTACHMENT: u64 = 1 << 4;
pub const OP_HARNESS: u64 = 1 << 5;
pub const OP_LLM: u64 = 1 << 6;
pub const OP_POLICY_QUERY: u64 = 1 << 7;
pub const OP_PROVIDER_LEASE: u64 = 1 << 8;
pub const OP_AGENT_SPAWN: u64 = 1 << 9;
pub const OP_MCP: u64 = 1 << 10;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum LeaseError {
    MissingKey,
    MissingToken,
    Malformed,
    BadSignature,
    Expired,
    AudienceMismatch,
    NotYetValid,
    WrongWorkspace,
    WrongRun,
    OperationDenied,
    Revoked,
}

impl LeaseError {
    pub fn code(&self) -> &'static str {
        match self {
            Self::MissingKey => "RUN_LEASE_KEY_MISSING",
            Self::MissingToken => "RUN_LEASE_MISSING",
            Self::Malformed => "RUN_LEASE_INVALID",
            Self::BadSignature => "RUN_LEASE_INVALID",
            Self::Expired => "RUN_LEASE_EXPIRED",
            Self::AudienceMismatch => "RUN_LEASE_INVALID",
            Self::NotYetValid => "RUN_LEASE_INVALID",
            Self::WrongWorkspace | Self::WrongRun | Self::OperationDenied => {
                "RUN_LEASE_SCOPE_DENIED"
            }
            Self::Revoked => "RUN_LEASE_REVOKED",
        }
    }

    pub fn is_scope_denied(&self) -> bool {
        matches!(
            self,
            Self::WrongWorkspace | Self::WrongRun | Self::OperationDenied
        )
    }
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LeaseClaims {
    pub v: u32,
    pub jti: String,
    pub run_id: String,
    pub session_id: String,
    pub workspace_id: Option<String>,
    pub aud: String,
    pub ops: u64,
    pub iat: String,
    pub exp: String,
}

impl LeaseClaims {
    pub fn allows(&self, required: u64) -> bool {
        required == 0 || (self.ops & required) == required
    }

    fn issued_at(&self) -> Option<DateTime<Utc>> {
        DateTime::parse_from_rfc3339(&self.iat)
            .ok()
            .map(|value| value.with_timezone(&Utc))
    }

    fn expires_at(&self) -> Option<DateTime<Utc>> {
        DateTime::parse_from_rfc3339(&self.exp)
            .ok()
            .map(|value| value.with_timezone(&Utc))
    }
}

/// Refuse startup unless the shared signing secret is configured. The value is
/// never printed; only its presence is asserted.
pub fn validate_startup() -> anyhow::Result<()> {
    crate::runtime_auth::inbound_token()
        .map(|_| ())
        .map_err(|error| anyhow::anyhow!("run-lease signing key unavailable: {error}"))
}

/// Verify a Lease. `now` is explicit so tests can exercise expiry without sleep.
pub fn verify(
    token: &str,
    expected_workspace: Option<&str>,
    expected_run: Option<&str>,
    required_operations: u64,
    now: DateTime<Utc>,
    revoked: &RevocationStore,
) -> Result<LeaseClaims, LeaseError> {
    if token.trim().is_empty() {
        return Err(LeaseError::MissingToken);
    }
    let key = crate::runtime_auth::inbound_token().map_err(|_| LeaseError::MissingKey)?;
    let parts: Vec<&str> = token.split('.').collect();
    if parts.len() != 4 || parts[0] != "xhlease" || parts[1] != "v1" {
        return Err(LeaseError::Malformed);
    }
    let signing_input = format!("{}.{}.{}", parts[0], parts[1], parts[2]);
    let presented = base64::engine::general_purpose::URL_SAFE_NO_PAD
        .decode(parts[3])
        .map_err(|_| LeaseError::Malformed)?;
    let expected = hmac_sha256(key.as_bytes(), signing_input.as_bytes());
    if !constant_time_eq(&expected, &presented) {
        return Err(LeaseError::BadSignature);
    }
    let payload = base64::engine::general_purpose::URL_SAFE_NO_PAD
        .decode(parts[2])
        .map_err(|_| LeaseError::Malformed)?;
    let claims: LeaseClaims =
        serde_json::from_slice(&payload).map_err(|_| LeaseError::Malformed)?;
    if claims.v != 1
        || claims.jti.is_empty()
        || claims.run_id.is_empty()
        || claims.session_id.is_empty()
    {
        return Err(LeaseError::Malformed);
    }
    if claims.aud != AUDIENCE {
        return Err(LeaseError::AudienceMismatch);
    }
    let expires_at = claims.expires_at().ok_or(LeaseError::Malformed)?;
    if expires_at <= now {
        return Err(LeaseError::Expired);
    }
    let issued_at = claims.issued_at().ok_or(LeaseError::Malformed)?;
    if issued_at > now + Duration::seconds(MAX_CLOCK_SKEW_SECS) {
        return Err(LeaseError::NotYetValid);
    }
    if revoked.is_revoked(&claims.jti) {
        return Err(LeaseError::Revoked);
    }
    if let Some(run_id) = expected_run
        && claims.run_id != run_id
    {
        return Err(LeaseError::WrongRun);
    }
    if let Some(workspace_id) = expected_workspace
        && claims.workspace_id.as_deref() != Some(workspace_id)
    {
        return Err(LeaseError::WrongWorkspace);
    }
    if !claims.allows(required_operations) {
        return Err(LeaseError::OperationDenied);
    }
    Ok(claims)
}

fn constant_time_eq(left: &[u8], right: &[u8]) -> bool {
    if left.len() != right.len() {
        return false;
    }
    let mut different = 0u8;
    for (a, b) in left.iter().zip(right.iter()) {
        different |= a ^ b;
    }
    different == 0
}

/// HMAC-SHA256 (RFC 2104), implemented over the existing sha2 dependency so the
/// Runtime does not add a new crate just to verify one token shape.
fn hmac_sha256(key: &[u8], message: &[u8]) -> [u8; 32] {
    const BLOCK: usize = 64;
    let mut normalized = [0u8; BLOCK];
    if key.len() > BLOCK {
        normalized[..32].copy_from_slice(&Sha256::digest(key));
    } else {
        normalized[..key.len()].copy_from_slice(key);
    }
    let mut inner = Sha256::new();
    let mut outer = Sha256::new();
    let mut inner_pad = [0u8; BLOCK];
    let mut outer_pad = [0u8; BLOCK];
    for index in 0..BLOCK {
        inner_pad[index] = normalized[index] ^ 0x36;
        outer_pad[index] = normalized[index] ^ 0x5c;
    }
    inner.update(inner_pad);
    inner.update(message);
    let inner_hash = inner.finalize();
    outer.update(outer_pad);
    outer.update(inner_hash);
    outer.finalize().into()
}

/// Persistent revocation copy. An unreadable file is a startup failure, not an
/// empty set: fail closed rather than silently resurrect revoked Leases.
pub struct RevocationStore {
    path: Option<PathBuf>,
    entries: RwLock<BTreeMap<String, DateTime<Utc>>>,
}

impl RevocationStore {
    pub fn in_memory() -> Self {
        Self {
            path: None,
            entries: RwLock::new(BTreeMap::new()),
        }
    }

    pub fn load(path: PathBuf) -> anyhow::Result<Self> {
        let mut entries = BTreeMap::new();
        if path.exists() {
            let raw = std::fs::read_to_string(&path)
                .map_err(|error| anyhow::anyhow!("read run-lease revocations: {error}"))?;
            let parsed: BTreeMap<String, String> = serde_json::from_str(&raw)
                .map_err(|error| anyhow::anyhow!("parse run-lease revocations: {error}"))?;
            let now = Utc::now();
            for (jti, exp) in parsed {
                if let Ok(expires_at) = DateTime::parse_from_rfc3339(&exp) {
                    let expires_at = expires_at.with_timezone(&Utc);
                    if expires_at > now {
                        entries.insert(jti, expires_at);
                    }
                }
            }
        }
        Ok(Self {
            path: Some(path),
            entries: RwLock::new(entries),
        })
    }

    pub fn from_state_dir(state_dir: &Path) -> anyhow::Result<Self> {
        Self::load(state_dir.join("run-lease-revocations.json"))
    }

    pub fn is_revoked(&self, jti: &str) -> bool {
        let now = Utc::now();
        self.entries
            .read()
            .map(|entries| entries.get(jti).is_some_and(|expires_at| *expires_at > now))
            .unwrap_or(true)
    }

    pub fn revoke(&self, jti: &str, expires_at: DateTime<Utc>) -> anyhow::Result<()> {
        let snapshot = {
            let mut entries = self
                .entries
                .write()
                .map_err(|_| anyhow::anyhow!("run-lease revocation lock poisoned"))?;
            let now = Utc::now();
            entries.retain(|_, expiry| *expiry > now);
            entries.insert(jti.to_string(), expires_at);
            entries.clone()
        };
        self.persist(&snapshot)
    }

    fn persist(&self, entries: &BTreeMap<String, DateTime<Utc>>) -> anyhow::Result<()> {
        let Some(path) = &self.path else {
            return Ok(());
        };
        if let Some(parent) = path.parent() {
            std::fs::create_dir_all(parent)
                .map_err(|error| anyhow::anyhow!("create run-lease state dir: {error}"))?;
        }
        let serializable: BTreeMap<String, String> = entries
            .iter()
            .map(|(jti, exp)| (jti.clone(), exp.to_rfc3339()))
            .collect();
        let raw = serde_json::to_string(&serializable)?;
        let temp = path.with_extension("json.tmp");
        std::fs::write(&temp, raw)
            .map_err(|error| anyhow::anyhow!("write run-lease revocations: {error}"))?;
        std::fs::rename(&temp, path)
            .map_err(|error| anyhow::anyhow!("replace run-lease revocations: {error}"))?;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// RFC 4231 test case 2: key "Jefe", data "what do ya want for nothing?".
    #[test]
    fn hmac_matches_the_rfc_vector() {
        let actual = hmac_sha256(b"Jefe", b"what do ya want for nothing?");
        let expected = hex("5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843");
        assert_eq!(expected, actual);
    }

    #[test]
    fn accepts_the_cross_language_fixture() {
        let token = fixture_token();
        let store = RevocationStore::in_memory();
        let claims = verify(
            &token,
            Some("44444444-4444-4444-8444-444444444444"),
            Some("22222222-2222-4222-8222-222222222222"),
            OP_MCP,
            DateTime::parse_from_rfc3339("2026-12-11T07:00:00Z")
                .unwrap()
                .with_timezone(&Utc),
            &store,
        )
        .expect("fixture verifies");
        assert_eq!(claims.run_id, "22222222-2222-4222-8222-222222222222");
        assert!(claims.allows(OP_MCP));
    }

    #[test]
    fn rejects_scope_audience_expiry_and_revocation() {
        let token = fixture_token();
        let now = DateTime::parse_from_rfc3339("2026-12-11T07:00:00Z")
            .unwrap()
            .with_timezone(&Utc);
        let store = RevocationStore::in_memory();

        assert_eq!(
            LeaseError::WrongRun,
            verify(&token, None, Some("other-run"), OP_MCP, now, &store).unwrap_err()
        );
        assert_eq!(
            LeaseError::WrongWorkspace,
            verify(&token, Some("other-ws"), None, OP_MCP, now, &store).unwrap_err()
        );
        assert_eq!(
            LeaseError::OperationDenied,
            verify(&token, None, None, 1u64 << 20, now, &store).unwrap_err()
        );
        let later = DateTime::parse_from_rfc3339("2031-01-01T00:00:00Z")
            .unwrap()
            .with_timezone(&Utc);
        assert_eq!(
            LeaseError::Expired,
            verify(&token, None, None, OP_MCP, later, &store).unwrap_err()
        );

        store
            .revoke(
                "11111111-1111-4111-8111-111111111111",
                DateTime::parse_from_rfc3339("2030-12-11T00:00:00Z")
                    .unwrap()
                    .with_timezone(&Utc),
            )
            .expect("revoke");
        assert_eq!(
            LeaseError::Revoked,
            verify(&token, None, None, OP_MCP, now, &store).unwrap_err()
        );
    }

    #[test]
    fn revocation_survives_a_reload_and_corruption_fails_closed() {
        let dir = tempfile::tempdir().expect("tempdir");
        let path = dir.path().join("run-lease-revocations.json");
        let store = RevocationStore::load(path.clone()).expect("load");
        store
            .revoke("jti-1", Utc::now() + Duration::hours(1))
            .expect("revoke");
        let reloaded = RevocationStore::load(path.clone()).expect("reload");
        assert!(reloaded.is_revoked("jti-1"));

        std::fs::write(&path, "not-json").expect("corrupt");
        assert!(RevocationStore::load(path).is_err());
    }

    fn fixture_token() -> String {
        // Minted with the same payload/key as the Java fixture, using the
        // Runtime test inbound token.
        "xhlease.v1.eyJ2IjoxLCJqdGkiOiIxMTExMTExMS0xMTExLTQxMTEtODExMS0xMTExMTExMTExMTEiLCJydW5JZCI6IjIyMjIyMjIyLTIyMjItNDIyMi04MjIyLTIyMjIyMjIyMjIyMiIsInNlc3Npb25JZCI6IjMzMzMzMzMzLTMzMzMtNDMzMy04MzMzLTMzMzMzMzMzMzMzMyIsIndvcmtzcGFjZUlkIjoiNDQ0NDQ0NDQtNDQ0NC00NDQ0LTg0NDQtNDQ0NDQ0NDQ0NDQ0IiwiYXVkIjoieGloZS1ydW4tYm91bmQiLCJvcHMiOjIwNDcsImlhdCI6IjIwMjUtMDEtMDFUMDA6MDA6MDBaIiwiZXhwIjoiMjAzMC0xMi0xMVQwMDowMDowMFoifQ.glM-0U4ovd1eN-q7SlNJphg_TR94mO7_7OKMBlA8Ovg".to_string()
    }

    fn hex(value: &str) -> [u8; 32] {
        let mut out = [0u8; 32];
        for (index, chunk) in value.as_bytes().chunks(2).enumerate() {
            out[index] = u8::from_str_radix(std::str::from_utf8(chunk).unwrap(), 16).unwrap();
        }
        out
    }
}
