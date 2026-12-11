//! CP -> Runtime revocation copy for run Leases.

use std::sync::Arc;

use axum::Json;
use axum::extract::State;
use axum::http::StatusCode;
use chrono::{DateTime, Utc};
use serde::Deserialize;

use crate::AppState;

#[derive(Debug, Deserialize)]
pub(crate) struct RevokeLeaseRequest {
    pub(crate) jti: String,
    #[serde(rename = "expiresAt")]
    pub(crate) expires_at: String,
}

pub(crate) async fn revoke_lease_handler(
    State(app): State<Arc<AppState>>,
    Json(request): Json<RevokeLeaseRequest>,
) -> Result<Json<serde_json::Value>, (StatusCode, Json<serde_json::Value>)> {
    let expires_at = DateTime::parse_from_rfc3339(&request.expires_at)
        .map_err(|_| {
            problem(
                StatusCode::BAD_REQUEST,
                "INVALID_REQUEST",
                "expiresAt must be an RFC-3339 instant",
            )
        })?
        .with_timezone(&Utc);
    app.lease_revocations
        .revoke(request.jti.trim(), expires_at)
        .map_err(|error| {
            problem(
                StatusCode::INTERNAL_SERVER_ERROR,
                "RUN_LEASE_REVOCATION_FAILED",
                &error.to_string(),
            )
        })?;
    Ok(Json(serde_json::json!({"status": "revoked"})))
}

fn problem(
    status: StatusCode,
    code: &'static str,
    detail: &str,
) -> (StatusCode, Json<serde_json::Value>) {
    (
        status,
        Json(serde_json::json!({
            "type": "about:blank",
            "title": status.canonical_reason().unwrap_or("Error"),
            "status": status.as_u16(),
            "code": code,
            "detail": detail,
            "requestId": xihe_runtime::request_id::current(),
        })),
    )
}
