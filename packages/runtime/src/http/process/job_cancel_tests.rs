// job_cancel_tests（自 `main.rs` 原样搬移，task-1262 刀 9；由 `mod job_cancel_tests` 的 include! 拼接）。

    use super::job_cancel_response;

    /// PLAN-0366 T1.3：容器状态折叠——cancelled 原样；failed/缺失/未知一律
    /// failed（终止未确认，CP 折叠 502）。
    #[test]
    fn cancel_response_folds_container_status() {
        let cancelled = job_cancel_response("job-1", &serde_json::json!({"status": "cancelled"}));
        assert_eq!(cancelled["jobId"], "job-1");
        assert_eq!(cancelled["status"], "cancelled");

        let failed = job_cancel_response("job-2", &serde_json::json!({"status": "failed"}));
        assert_eq!(failed["jobId"], "job-2");
        assert_eq!(failed["status"], "failed");

        for value in [
            serde_json::json!({}),
            serde_json::json!({"status": "weird"}),
        ] {
            assert_eq!(
                job_cancel_response("job-3", &value)["status"],
                "failed",
                "missing or unknown container status must never be reported as cancelled"
            );
        }
    }
