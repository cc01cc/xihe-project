    /// PLAN-0308 T3.4：沙盒 `TIMEOUT`（容器守卫到界）必须保持超时语义，
    /// 且 host 侧补全 layer/生效值/来源/valueOrigin/toolCallId + mechanism=guard。
    #[tokio::test]
    async fn sandbox_timeout_maps_to_signed_runtime_timeout() {
        let effective = tool_timeout::resolve(Some((90, Some(ValueOrigin::Config))), None);
        assert_eq!(effective.source, WaitSource::Cp);
        let correlation = tool_timeout::Correlation {
            tool_call_id: Some("call-1".to_string()),
            ..tool_timeout::Correlation::default()
        };
        let err = tool_timeout::scope_tool_call(effective, correlation, None, async {
            WorkspaceExecutionRouter::map_sandbox_error(
                "TIMEOUT",
                "Operation timed out".to_string(),
            )
        })
        .await;

        let RuntimeError::Timeout { detail } = err else {
            panic!("expected Timeout, got {err:?}");
        };
        assert!(detail.contains("layer=runtime_exec"), "{detail}");
        assert!(detail.contains("effectiveSeconds=90"), "{detail}");
        assert!(detail.contains("source=cp"), "{detail}");
        assert!(detail.contains("valueOrigin=config"), "{detail}");
        assert!(detail.contains("mechanism=guard"), "{detail}");
        assert!(detail.contains("toolCallId=call-1"), "{detail}");
    }

    #[test]
    fn other_sandbox_codes_keep_their_types() {
        assert!(matches!(
            WorkspaceExecutionRouter::map_sandbox_error("FILE_NOT_FOUND", "x".to_string()),
            RuntimeError::FileNotFound(_)
        ));
        assert!(matches!(
            WorkspaceExecutionRouter::map_sandbox_error("EXEC_FAILED", "boom".to_string()),
            RuntimeError::Docker(_)
        ));
    }

    /// PLAN-0317 T2.2（决策 #13）：容器回 CANCELLED 帧 → host 映射为已确认取消。
    #[test]
    fn cancelled_sandbox_error_maps_to_confirmed_cancel() {
        match WorkspaceExecutionRouter::map_sandbox_error(
            "CANCELLED",
            "container runtime aborted by host request".to_string(),
        ) {
            RuntimeError::Cancelled { confirmed, detail } => {
                assert!(confirmed);
                assert!(detail.contains("aborted"));
            }
            other => panic!("expected Cancelled, got {other:?}"),
        }
    }
