# XH Operation Ledger (superseded)

> 契约状态：`superseded`；实现状态：`retired`（PLAN-0467 / Flyway V56）。本文件不再承载正文。
> 原统一 ledger 的六张表已在 V56 DROP；所属职责现分属各自 owner：
> ChatRun → `chat_runs`/`chat_run_history`；MCP 执行 → `mcp_invocations`/`mcp_attempts`/`mcp_dispatch_history`；
> Workspace Job → `workspace_jobs`/`workspace_job_history`；审批 → `approval_requests`/`approval_history`；Audit → `v_audit_entries`。
> Workspace Job 的 `job_state` extension 由 CP 独占持有与写入，契约见
> [`spec/workspace/execution-job.md`](../workspace/execution-job.md)。
> 完整字段、DB schema、错误响应与 route 以 OpenAPI/Flyway/代码为准；保留路径仅为历史链接与归档引用。
