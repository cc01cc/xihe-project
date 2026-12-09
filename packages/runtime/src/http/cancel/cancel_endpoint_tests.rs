// cancel_endpoint_tests（自 `main.rs` 原样搬移，task-1262 刀 9；由 `mod cancel_endpoint_tests` 的 include! 拼接）。

    use super::{ExecutionEnd, cancel_status};
    use axum::extract::{Path, State};
    use axum::http::StatusCode;

    #[test]
    fn cancel_status_maps_every_outcome() {
        assert_eq!(
            cancel_status(Some(ExecutionEnd::Cancelled { confirmed: true })),
            ("cancelled", true)
        );
        assert_eq!(
            cancel_status(Some(ExecutionEnd::Cancelled { confirmed: false })),
            ("unconfirmed", false)
        );
        assert_eq!(
            cancel_status(Some(ExecutionEnd::Completed)),
            ("already_finished", false),
            "a naturally finished execution must not be reported as cancelled"
        );
        assert_eq!(cancel_status(None), ("unconfirmed", false));
    }

    /// PLAN-0317 T2.3：端点级证据（无需 Docker）——未知 item 返回 404；
    /// 已登记执行触发后由执行侧回报确认，端点返回 cancelled/confirmed。
    #[tokio::test]
    async fn cancel_endpoint_returns_404_for_unknown_and_cancelled_for_registered() {
        let state = super::remote_handler_tests::test_state("http://127.0.0.1:1").await;

        let unknown = super::cancel_execution_handler(
            State(state.clone()),
            Path(("ws-1".to_string(), "missing".to_string())),
        )
        .await;
        assert_eq!(unknown.status(), StatusCode::NOT_FOUND);

        let registration = state
            .router
            .in_flight()
            .register_with_invocation("ws-1", "item-1", None);
        let reporter = registration.outcome.clone();
        tokio::spawn(async move {
            registration.token.cancelled().await;
            let _ = reporter.send(Some(ExecutionEnd::Cancelled { confirmed: true }));
        });

        let cancelled = super::cancel_execution_handler(
            State(state.clone()),
            Path(("ws-1".to_string(), "item-1".to_string())),
        )
        .await;
        assert_eq!(cancelled.status(), StatusCode::OK);
        let body = axum::body::to_bytes(cancelled.into_body(), usize::MAX)
            .await
            .expect("read cancel body");
        let json: serde_json::Value = serde_json::from_slice(&body).expect("cancel JSON");
        assert_eq!(json["status"], "cancelled");
        assert_eq!(json["confirmed"], true);

        // Cross-workspace attempts must not find the execution (spec S1.6).
        let cross = super::cancel_execution_handler(
            State(state),
            Path(("ws-2".to_string(), "item-1".to_string())),
        )
        .await;
        assert_eq!(cross.status(), StatusCode::NOT_FOUND);
    }
