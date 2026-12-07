use axum::http::HeaderValue;
use tower_http::cors::{AllowOrigin, Any, CorsLayer};

pub(crate) const ALLOWED_ORIGINS_ENV: &str = "XIHE_RUNTIME_CORS_ALLOWED_ORIGINS";

/// Parse the launcher-owned exact origins for the Runtime's browser-facing middleware.
///
/// An absent value means "no cross-origin grant": same-origin requests do not need CORS and the
/// Runtime has no reason to invent a localhost-wide allowlist. Wildcards and malformed values are
/// refused rather than ignored so a packaged launch cannot silently fall back to `*`.
pub(crate) fn cors_layer_from_raw(raw: &str) -> Result<CorsLayer, String> {
    let mut origins = Vec::new();
    for token in raw.split(',') {
        let candidate = token.trim();
        if candidate.is_empty() {
            continue;
        }
        if candidate == "*" {
            return Err("CORS wildcard origin is forbidden".to_string());
        }
        let header = HeaderValue::from_str(candidate)
            .map_err(|error| format!("invalid CORS origin '{candidate}': {error}"))?;
        if !origins.contains(&header) {
            origins.push(header);
        }
    }
    Ok(CorsLayer::new()
        .allow_origin(AllowOrigin::list(origins))
        .allow_methods(Any)
        .allow_headers(Any))
}

pub(crate) fn cors_layer_from_env() -> CorsLayer {
    let raw = std::env::var(ALLOWED_ORIGINS_ENV).unwrap_or_default();
    cors_layer_from_raw(&raw).unwrap_or_else(|error| panic!("{ALLOWED_ORIGINS_ENV}: {error}"))
}

#[cfg(test)]
mod tests {
    use super::{ALLOWED_ORIGINS_ENV, cors_layer_from_raw};
    use axum::Router;
    use axum::body::Body;
    use axum::http::{Request, StatusCode};
    use axum::routing::get;
    use tower::ServiceExt;

    fn app(raw: &str) -> Router {
        Router::new()
            .route("/health", get(|| async { "ok" }))
            .layer(cors_layer_from_raw(raw).expect("test origins must parse"))
    }

    #[tokio::test]
    async fn configured_origin_gets_exact_grant() {
        let response = app("http://127.0.0.1:28131")
            .oneshot(
                Request::get("/health")
                    .header("Origin", "http://127.0.0.1:28131")
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(response.status(), StatusCode::OK);
        assert_eq!(
            response.headers()["access-control-allow-origin"],
            "http://127.0.0.1:28131"
        );
    }

    #[tokio::test]
    async fn foreign_origin_gets_no_grant() {
        let response = app("http://127.0.0.1:28131")
            .oneshot(
                Request::get("/health")
                    .header("Origin", "http://127.0.0.1:28231")
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(response.status(), StatusCode::OK);
        assert!(
            response
                .headers()
                .get("access-control-allow-origin")
                .is_none()
        );
    }

    #[test]
    fn empty_allowlist_and_wildcard_are_not_equivalent() {
        assert!(cors_layer_from_raw("").is_ok());
        let error = cors_layer_from_raw("*").expect_err("wildcard must be refused");
        assert!(error.contains("wildcard"), "{error}");
    }

    #[test]
    fn env_name_is_the_launcher_contract() {
        assert_eq!(ALLOWED_ORIGINS_ENV, "XIHE_RUNTIME_CORS_ALLOWED_ORIGINS");
    }
}
