//! MCP 工具超时值的取值与传递。
//!
//! 超时只在 CP 计算；Runtime 依次取 per-call、本模块 ENV、CP 下发值、代码默认，
//! per-call 可压过本模块 ENV。护栏归属见 `spec/agent/run-guardrails.md`。
//! 生效值经 task_local 传给 `executor::exec_oneshot`（同 task 内联 await，无 spawn 打断）。

pub(crate) use axum::http::{HeaderMap, request};
pub(crate) use tokio::task_local;
task_local! {
    static EFFECTIVE_WAIT: EffectiveWait;
    static CORRELATION: Correlation;
    static OUTPUT_LIMIT: Option<u64>;
}

mod consts;
mod correlation;
mod enums;
mod guards;
mod resolve;
mod scope;
pub use consts::*;
pub use correlation::*;
pub use enums::*;
pub use guards::*;
pub use resolve::*;
pub use scope::*;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn per_call_beats_env_and_is_signed() {
        let effective = resolve(Some((120, Some(ValueOrigin::PerCall))), Some(60));
        assert_eq!(effective.seconds, 120);
        assert_eq!(effective.source, WaitSource::Cp);
        assert_eq!(effective.value_origin, Some(ValueOrigin::PerCall));
        assert_eq!(effective.overridden_seconds, Some(60));
        let signature = effective.signature();
        assert!(signature.contains("source=cp"), "{signature}");
        assert!(signature.contains("valueOrigin=per-call"), "{signature}");
        assert!(signature.contains("overriddenSeconds=60"), "{signature}");
    }

    #[test]
    fn env_beats_config_delivery() {
        let effective = resolve(Some((90, Some(ValueOrigin::Config))), Some(60));
        assert_eq!(effective.seconds, 60);
        assert_eq!(effective.source, WaitSource::Env);
        assert_eq!(effective.overridden_seconds, Some(90));
    }

    #[test]
    fn delivered_value_wins_without_env() {
        let effective = resolve(Some((90, Some(ValueOrigin::Config))), None);
        assert_eq!(effective.seconds, 90);
        assert_eq!(effective.source, WaitSource::Cp);
        assert_eq!(effective.value_origin, Some(ValueOrigin::Config));
        assert_eq!(effective.overridden_seconds, None);
    }

    #[test]
    fn env_only_and_default_fallback() {
        let env_only = resolve(None, Some(45));
        assert_eq!(env_only.seconds, 45);
        assert_eq!(env_only.source, WaitSource::Env);

        let fallback = resolve(None, None);
        assert_eq!(fallback.seconds, DEFAULT_WAIT_SECS);
        assert_eq!(fallback.source, WaitSource::Default);
    }

    #[test]
    fn headers_are_parsed_with_origin() {
        let mut headers = HeaderMap::new();
        headers.insert(HEADER_TIMEOUT, "150".parse().unwrap());
        headers.insert(HEADER_ORIGIN, "per-call".parse().unwrap());
        let delivered = delivered_from_headers(&headers).expect("header parsed");
        assert_eq!(delivered.0, 150);
        assert_eq!(delivered.1, Some(ValueOrigin::PerCall));
    }

    #[test]
    fn invalid_headers_fall_back() {
        let mut headers = HeaderMap::new();
        headers.insert(HEADER_TIMEOUT, "not-a-number".parse().unwrap());
        assert!(delivered_from_headers(&headers).is_none());

        let mut zero = HeaderMap::new();
        zero.insert(HEADER_TIMEOUT, "0".parse().unwrap());
        assert!(delivered_from_headers(&zero).is_none());
    }

    #[tokio::test]
    async fn scope_exposes_effective_wait() {
        let effective = resolve(Some((90, Some(ValueOrigin::Config))), None);
        let seen = scope(effective, async { current() }).await;
        assert_eq!(seen, Some(effective));
        assert!(current().is_none(), "scope must end with the future");
    }

    #[test]
    fn correlation_headers_are_parsed_and_rendered() {
        let mut headers = HeaderMap::new();
        headers.insert(HEADER_TOOL_CALL_ID, "call-abc-123".parse().unwrap());
        headers.insert(HEADER_RUN_ID, "run-1".parse().unwrap());
        headers.insert(HEADER_INVOCATION_ID, "inv-1".parse().unwrap());
        headers.insert(HEADER_JOB_ID, "job-1".parse().unwrap());
        let correlation = correlation_from_headers(&headers);
        assert_eq!(correlation.tool_call_id.as_deref(), Some("call-abc-123"));
        assert_eq!(correlation.run_id.as_deref(), Some("run-1"));
        assert_eq!(correlation.request_id, None);
        assert_eq!(correlation.invocation_id.as_deref(), Some("inv-1"));
        assert_eq!(correlation.job_id.as_deref(), Some("job-1"));
        let rendered = correlation.render();
        assert!(rendered.contains("toolCallId=call-abc-123"), "{rendered}");
        assert!(rendered.contains("runId=run-1"), "{rendered}");
        assert!(!rendered.contains("requestId="), "{rendered}");
        assert!(rendered.contains("invocationId=inv-1"), "{rendered}");
        assert!(rendered.contains("jobId=job-1"), "{rendered}");
    }

    #[tokio::test]
    async fn correlation_falls_back_to_the_request_task_local() {
        let from_local = crate::request_id::scope("req-mcp-local".to_string(), async {
            correlation_from_headers(&HeaderMap::new()).request_id
        })
        .await;
        assert_eq!(from_local.as_deref(), Some("req-mcp-local"));

        let mut headers = HeaderMap::new();
        headers.insert(HEADER_REQUEST_ID, "req-mcp-header".parse().unwrap());
        let from_header = crate::request_id::scope("req-mcp-local".to_string(), async {
            correlation_from_headers(&headers).request_id
        })
        .await;
        assert_eq!(from_header.as_deref(), Some("req-mcp-header"));
    }

    /// Only domain headers are parsed; an unknown header never fills a correlation id.
    #[test]
    fn correlation_ignores_the_operation_item_header() {
        let mut headers = HeaderMap::new();
        headers.insert("x-operation-item-id", "call-legacy".parse().unwrap());
        let correlation = correlation_from_headers(&headers);
        assert!(correlation.tool_call_id.is_none());
        assert_eq!(correlation.invocation_id, None);

        // 两键同时存在时只认当前的领域键。
        headers.insert(HEADER_TOOL_CALL_ID, "call-new".parse().unwrap());
        let both = correlation_from_headers(&headers);
        assert_eq!(both.tool_call_id.as_deref(), Some("call-new"));
    }

    #[test]
    fn correlation_render_is_empty_without_keys() {
        assert_eq!(Correlation::default().render(), "");
    }

    #[tokio::test]
    async fn scope_with_correlation_exposes_ids() {
        let effective = resolve(Some((90, Some(ValueOrigin::Config))), None);
        let correlation = Correlation {
            tool_call_id: Some("call-1".to_string()),
            ..Correlation::default()
        };
        let seen = scope_with_correlation(effective, correlation.clone(), async {
            (current(), current_correlation())
        })
        .await;
        assert_eq!(seen.0, Some(effective));
        assert_eq!(seen.1.tool_call_id.as_deref(), Some("call-1"));
        assert_eq!(current_correlation(), Correlation::default());
    }

    // 授权 → 守卫派生：调用方只可收窄。

    #[test]
    fn time_guard_derives_from_authorization_and_only_narrows() {
        // 无调用方值 → 守卫 = 授权
        assert_eq!(time_guard(90, None), 90);
        // 调用方给更小 → 收窄
        assert_eq!(time_guard(90, Some(20)), 20);
        // 调用方给更大 → 无效（超出授权）
        assert_eq!(time_guard(90, Some(600)), 90);
        // 非法值（0）忽略
        assert_eq!(time_guard(90, Some(0)), 90);
    }

    #[test]
    fn output_limit_guard_only_narrows_and_falls_back() {
        assert_eq!(output_limit_guard(Some(8192), None), Some(8192));
        assert_eq!(output_limit_guard(Some(8192), Some(1024)), Some(1024));
        assert_eq!(output_limit_guard(Some(8192), Some(65536)), Some(8192));
        // 无授权时沿用调用方；两者皆无 → None（沙盒默认）
        assert_eq!(output_limit_guard(None, Some(1024)), Some(1024));
        assert_eq!(output_limit_guard(None, None), None);
    }

    #[test]
    fn output_limit_header_is_parsed() {
        let mut headers = HeaderMap::new();
        headers.insert(HEADER_OUTPUT_LIMIT, "8192".parse().unwrap());
        assert_eq!(output_limit_from_headers(&headers), Some(8192));

        let mut invalid = HeaderMap::new();
        invalid.insert(HEADER_OUTPUT_LIMIT, "abc".parse().unwrap());
        assert_eq!(output_limit_from_headers(&invalid), None);

        let mut zero = HeaderMap::new();
        zero.insert(HEADER_OUTPUT_LIMIT, "0".parse().unwrap());
        assert_eq!(output_limit_from_headers(&zero), None);
        assert_eq!(output_limit_from_headers(&HeaderMap::new()), None);
    }

    #[tokio::test]
    async fn scope_tool_call_exposes_output_limit() {
        let effective = resolve(Some((90, Some(ValueOrigin::Config))), None);
        let seen = scope_tool_call(effective, Correlation::default(), Some(8192), async {
            (current(), current_correlation(), current_output_limit())
        })
        .await;
        assert_eq!(seen.0, Some(effective));
        assert_eq!(seen.2, Some(8192));
        assert_eq!(
            current_output_limit(),
            None,
            "scope must end with the future"
        );
    }
}
