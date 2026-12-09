    /// BL-372: over-budget responses fail closed with an explicit, greppable
    /// message instead of a short buffer that later parses as
    /// `EOF while parsing a string`.
    #[test]
    fn output_capture_limit_error_names_the_limit() {
        let message = output_capture_limit_error().to_string();
        assert!(message.contains("32 MiB capture limit"), "{message}");
        assert!(
            message.contains(&FILE_WORKER_OUTPUT_LIMIT.to_string()),
            "{message}"
        );
    }
    /// Register so cancellation can target `(workspace, toolCallId)`,
    /// 且幂等；执行侧通过 outcome 通道回报终局。
    #[test]
    fn request_termination_cancels_registered_execution_idempotently() {
        let registry = InFlightExecutions::new();
        let registration = registry.register_with_invocation("ws-1", "item-1", None);
        assert_eq!(registry.len(), 1);

        let mut outcome = registry
            .request_termination("ws-1", "item-1")
            .expect("registered execution must be found");
        assert!(registration.token.is_cancelled());
        // Repeated requests stay successful and keep the token cancelled.
        assert!(registry.request_termination("ws-1", "item-1").is_some());
        assert!(registration.token.is_cancelled());

        registration
            .outcome
            .send(Some(ExecutionEnd::Cancelled { confirmed: true }))
            .expect("outcome receiver alive");
        assert_eq!(
            *outcome.borrow_and_update(),
            Some(ExecutionEnd::Cancelled { confirmed: true })
        );

        registry.unregister("item-1");
        assert!(registry.is_empty());
        assert!(registry.request_termination("ws-1", "item-1").is_none());
    }

    /// PLAN-0317 T2.3（spec S1.6）：不得跨 workspace 终止执行。
    #[test]
    fn request_termination_rejects_cross_workspace_item() {
        let registry = InFlightExecutions::new();
        let registration = registry.register_with_invocation("ws-1", "item-1", None);

        assert!(
            registry.request_termination("ws-2", "item-1").is_none(),
            "another workspace must not be able to cancel this execution"
        );
        assert!(!registration.token.is_cancelled());
    }

    /// PLAN-0463 T2.3：取消键值不变（toolCallId），条目额外携带 invocation id
    /// 作为迟到终止新 target；`register` 旧签名保持兼容（0463 迁移期）。
    #[test]
    fn in_flight_key_stays_tool_call_id_and_carries_invocation_id() {
        let registry = InFlightExecutions::new();
        let registration =
            registry.register_with_invocation("ws-1", "tool-call-1", Some("inv-1".to_string()));

        assert_eq!(
            registry.invocation_id_for("tool-call-1").as_deref(),
            Some("inv-1")
        );
        assert!(
            registry
                .request_termination("ws-1", "tool-call-1")
                .is_some(),
            "the cancel key is still the canonical toolCallId"
        );
        assert!(registration.token.is_cancelled());
        assert_eq!(
            registry.invocation_id_for("missing"),
            None,
            "unknown keys carry no invocation id"
        );

        // 未提供 invocation id 的条目仍以 toolCallId 为取消键。
        registry.register_with_invocation("ws-1", "no-invocation-tool-call", None);
        assert_eq!(registry.invocation_id_for("no-invocation-tool-call"), None);
    }

    /// PLAN-0379 T3.5：模式切换按 Workspace 取消全部在飞执行；其它
    /// Workspace 不受影响，重复调用幂等。
    #[test]
    fn cancel_workspace_cancels_only_its_own_executions() {
        let registry = InFlightExecutions::new();
        let alpha = registry.register_with_invocation("ws-alpha", "item-a", None);
        let beta = registry.register_with_invocation("ws-alpha", "item-b", None);
        let untouched = registry.register_with_invocation("ws-other", "item-c", None);

        assert_eq!(registry.cancel_workspace("ws-alpha"), 2);
        assert!(alpha.token.is_cancelled());
        assert!(beta.token.is_cancelled());
        assert!(!untouched.token.is_cancelled());
        assert_eq!(
            registry.cancel_workspace("ws-alpha"),
            0,
            "repeated switch requests must be idempotent"
        );
        assert_eq!(registry.count_for_workspace("ws-other"), 1);
    }

    /// PLAN-0317 T2.1：同一 key 重复注册只保留最新执行，旧执行被取消。
    #[test]
    fn duplicate_registration_replaces_and_cancels_previous() {
        let registry = InFlightExecutions::new();
        let first = registry.register_with_invocation("ws-1", "item-1", None);
        let second = registry.register_with_invocation("ws-1", "item-1", None);

        assert_eq!(registry.len(), 1);
        assert!(
            first.token.is_cancelled(),
            "stale execution must be cancelled"
        );
        assert!(!second.token.is_cancelled());

        assert!(registry.request_termination("ws-1", "item-1").is_some());
        assert!(second.token.is_cancelled());
    }

    /// PLAN-0317 T2.1：未知 key 不误触发、不报错。
    #[test]
    fn request_termination_is_none_for_unknown_item() {
        let registry = InFlightExecutions::new();
        assert!(registry.request_termination("ws-1", "missing").is_none());
    }

    /// PLAN-0317 T2.9（决策 #14）：未确认终止的条目保留在注册表供追偿重试。
    #[test]
    fn unconfirmed_termination_is_retained_for_retry() {
        let registry = InFlightExecutions::new();
        let _registration = registry.register_with_invocation("ws-1", "item-1", None);
        registry.attach_exec("item-1", "container-1", "exec-1");

        registry.retain_for_retry("item-1");
        registry.unregister("item-1");

        assert_eq!(
            registry.len(),
            1,
            "unconfirmed termination must be retained"
        );
    }

    /// PLAN-0317 T2.9：正常结束（未标记保留）照常注销。
    #[test]
    fn completed_execution_is_unregistered() {
        let registry = InFlightExecutions::new();
        let _registration = registry.register_with_invocation("ws-1", "item-1", None);

        registry.unregister("item-1");

        assert!(registry.is_empty());
    }

    /// 在途执行探针只统计本 workspace，不跨 workspace、不触发容器探测。
    #[test]
    fn count_for_workspace_is_scoped_and_tracks_unregister() {
        let registry = InFlightExecutions::new();
        let first = registry.register_with_invocation("ws-1", "item-1", None);
        let second = registry.register_with_invocation("ws-1", "item-2", None);
        let _other = registry.register_with_invocation("ws-2", "item-3", None);

        assert_eq!(registry.count_for_workspace("ws-1"), 2);
        assert_eq!(registry.count_for_workspace("ws-2"), 1);
        assert_eq!(registry.count_for_workspace("ws-3"), 0);

        registry.unregister("item-1");
        assert_eq!(registry.count_for_workspace("ws-1"), 1);
        // Cancel-retained entries still count as live jobs.
        registry.retain_for_retry("item-2");
        registry.unregister("item-2");
        assert_eq!(registry.count_for_workspace("ws-1"), 1);
        drop((first, second));
    }
