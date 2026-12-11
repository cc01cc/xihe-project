//! Per-request correlation id shared by HTTP middleware, Problem responses,
//! and the file-worker/oneshot wire protocols.
//!
//! The middleware owns the only generated id for an HTTP request. Deep error
//! constructors cannot see the handler's `Request`, so the id is carried by a
//! task-local around `next.run(request)`; the same value is also placed in
//! `Request::extensions()` for extractors that can see it.

use std::future::Future;

pub const HEADER: &str = "x-request-id";
pub const MAX_HEADER_LEN: usize = 128;

tokio::task_local! {
    static CURRENT: String;
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct RequestId(pub String);

/// The id for the current request, or a fresh UUID outside an HTTP request.
pub fn current() -> String {
    CURRENT
        .try_with(Clone::clone)
        .unwrap_or_else(|_| uuid::Uuid::new_v4().to_string())
}

/// The id when one is in scope; worker protocols use this to decide whether to
/// echo a caller-provided value.
pub fn current_opt() -> Option<String> {
    CURRENT.try_with(Clone::clone).ok()
}

/// Runs `future` with `request_id` installed as the current request id.
pub async fn scope<F, T>(request_id: String, future: F) -> T
where
    F: Future<Output = T>,
{
    CURRENT.scope(request_id, future).await
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn scoped_id_is_visible_and_falls_back_outside_scope() {
        assert!(current_opt().is_none());
        let inside = scope("req-123".to_string(), async {
            assert_eq!(current(), "req-123");
            current_opt()
        })
        .await;
        assert_eq!(inside.as_deref(), Some("req-123"));
        assert!(current_opt().is_none());
    }
}
