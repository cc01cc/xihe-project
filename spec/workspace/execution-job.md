# XH Execution Job scope 与 durable continuation

> 契约状态：`proposed`；实现状态：`partial`（start/list、幂等、`interrupted` 对账与 Windows 进程 Job 引擎已落地；release/resume 与 Docker adapter 未完成）
> Profile：`workspace/data/security`；Owner：CP durable-record + Runtime Job
> 来源：Execution Job scope 与 durable continuation 设计
> 消费者：CP Job API、Runtime Job backend、UI Job 状态/输出/取消、Agent Job 启动
> 更新：2026-12-12

## 1. 对象边界

`ExecutionJob` 是 Workspace 级可追踪执行事实，不等同于 ChatRun、Session 或 Runtime backend handle。

| 对象 | 关系 |
|---|---|
| `workspace_jobs` | Job 的 canonical durable row |
| `workspace_job_history` | 单 Job 的 append-only 状态变化 |
| `state` JSONB | CP 管理的 Job state/error/output metadata |
| `JobHandle` | Runtime backend 的 opaque handle |
| ChatRun/Session | 可选 initiator/provenance |

`jobId` 是唯一 canonical domain identity，落 `workspace_jobs.id`。
该行保存 Workspace/Session/Run scope、幂等键与状态；`state` 不是跨域 Operation extension。
`JobHandle` 不作为 CP 业务 identity；`runtimeJobId` 是它在 Runtime 侧的表示，不可与 domain ID 混用。
ChatRun/Session 只作 provenance，不决定所有 Job 的生命周期。

## 2. Scope 与收口

`scope` 取 `run | session | workspace`，缺省 `session`，是 Job 的存活边界。

| scope | 存活边界 | 收口触发 | `cancelReason` |
|---|---|---|---|
| `run` | 不跨 ChatRun | run 进入终态 | `scope_run_end` |
| `session` | 跨 run、不跨 Session | session 硬删 | `scope_session_stop` |
| `workspace` | 跨 Session、不跨 Workspace | Workspace 逻辑删除 | `destroy_orphan` |

收口一律 best-effort 调 Runtime cancel；无法确认时保留显式未确认状态，不静默成功、不跨 scope 越界。
`workspaceId` 是资源归属与 access check，不等于 scope。
Workspace access 成员均可查看或控制该 Workspace Job；本契约不新增 Job-specific owner/admin 角色。

## 3. 状态与终态

```text
pending -> running
running -> succeeded | cancelled | timeout | orphaned | interrupted
```

- 终态的 wire 字面量为 `succeeded` / `cancelled` / `timeout` / `orphaned` / `interrupted`。
- 引擎内部产 `timed_out`，HTTP 响应折回 `timeout`；CP 状态机只认后者。
- `interrupted` 是 CP durable 终态，来源为 Runtime 重启或派发未确认；不自动重放。
- `cleanupStatus` 独立记录 `not_started/running/completed/failed`。清理失败不伪造成功，也不触发自动 replay。
- `cancelReason` 取值：`user_cancel` / `scope_run_end` / `scope_session_stop` / `workspace_destroy` / `runtime_restart` / `destroy_orphan` / `job_missing`。

## 4. Authority 与恢复

- CP 的 `workspace_jobs`/`workspace_job_history` 是 Job 业务事实源和唯一 durable writer。
- `backendKind`/`executionMode` 支持 `docker | windows-mxc | windows-host`。
- Runtime 返回执行事实、输出、backend diagnostics 和 cleanup 结果；不写 CP DB。
- HTTP/SSE 是命令、查询和通知通道，不是状态真相。
- Client/SSE 断线不改变 Job 状态。
- Runtime 重启后未确认终态标记为 `interrupted`，不自动重放。

对账判据：Runtime `bootId`（`GET /internal/v1/runtime/diagnostics`）与档案 `runtimeBootId` 不一致，该 Job 落 `interrupted`（`cancelReason=runtime_restart`）。

## 5. Canonical API

### 5.1 Start 与幂等

`POST /api/v1/workspaces/{workspaceId}/jobs`，header `Idempotency-Key` 必填。
body 为 `{command, args, cwd, timeoutSecs, scope, sessionId, runId, source, env}`，仅 `command` 必填。

| 条件 | 结果 |
|---|---|
| 同 key 重放 | 返回既有 Job 响应（`200`），不产生第二个进程 |
| 同 key 不同 `command/args/cwd/timeoutSecs` | `409 JOB_IDEMPOTENCY_CONFLICT` |
| 缺 header | `400 IDEMPOTENCY_KEY_REQUIRED` |
| 无 access 或 Workspace 不存在 | `404 WORKSPACE_NOT_FOUND` |
| 无 launcher 的 backend | `501 JOB_BACKEND_LAUNCH_PENDING`，不建 durable Job |
| 派发未确认 | `502 RUNTIME_UNAVAILABLE`，档案落 `interrupted` |

响应中的 `jobId` 是 domain ID，`runtimeJobId` 是 Runtime backend handle。

### 5.2 Runtime start 契约

CP → Runtime request 用 `{jobId, command, args, cwd, timeoutSecs, env}`。
Runtime response 回显同一 `jobId`，另返回 `runtimeJobId`、`status` 与 `bootId`。
CP 拒绝 `jobId` 回显不匹配的响应。

### 5.3 List、输出与取消

`GET /api/v1/workspaces/{workspaceId}/jobs` 返回 Workspace-scoped Job 响应，与 start 响应同形。

- 身份与 scope 字段：`jobId`、`runtimeJobId`、`workspaceId`、`sessionId`、`runId`、`source`、`scope`。
- 状态与收口字段：`status`、`startedAt`、`endedAt`、`exitCode`、`timeoutSecs`、`cancelReason`、`cleanupStatus`、`errorCode`。
- 环境与 actor 字段：`backendKind`、`executionMode`、`actorType`、`createdAt`。

`GET /api/v1/workspaces/{workspaceId}/jobs/{jobId}/output` 与 `POST /api/v1/workspaces/{workspaceId}/jobs/{jobId}/cancel` 以 domain `jobId` 为 public route key。
CP 根据 row 内的 `runtimeJobId` 调用 Runtime。
所有状态变更只记入 `workspace_job_history`。

### 5.4 引擎入口与通用约束

引擎 internal 入口：

- `.../jobs/cleanup`：返回 `CleanupResult`（outcome/reason/processes）。
- `.../jobs/capabilities`：能力清单，含 `unavailableReason`。

进程 Job 的 handle 与有界输出不跨 Runtime 重启；重启后 404 或 `available=false`，不重放。

所有 public route 使用 `/api/v1`、Bearer、Workspace access check 和 RFC 9457 Problem Details。
完整字段与 OpenAPI 以 [`spec/protocol/http/openapi.yaml`](../protocol/http/openapi.yaml) 与 [`docs/api/inventory.md`](../../docs/api/inventory.md) 为准。
