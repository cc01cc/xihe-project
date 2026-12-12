# XH 安全审计

> 契约状态：`proposed`；实现状态：`partial`；Profile：`security`；Owner：CP/Security
>
> 来源：`logging-observability-security`
>
> 消费者：CP AuditLogger、授权 / 审批调用方、Operation audit
>
> 更新：2026-09-20

## 1. 记录内容

| 字段 | 内容 |
|---|---|
| action | 动作名 |
| principal | 主体摘要 |
| resource / workspace | 目标资源与所属工作区 |
| 关联键 | operation 与 request 标识 |
| policy / approval | 策略与审批结果 |
| source layer / origin | 调用来源分层与原点 |
| 时间 | 发生时间 |
| reason | 安全原因 |

诊断日志可以单独保留 stack trace；audit 不包含 raw request body。

## 2. 落点与采集现状

- CP `AuditLogger` 写专用 AUDIT JSONL logger，并保留有界的内存 recent view。
- `recordDurableChange` 与登录锁定 / 解锁事件同时写 `audit_logs`。
- 集中式 ELK 与日志采集尚未实现；该差距必须显式保留，不得暗示已接入外部审计平台。

## 3. 脱敏与关联

- Logs 与 audit **MUST NOT** 含 token、secret、Cookie、完整 Authorization、raw tool arguments 或 provider credentials。
- 关联键用 requestId / runId / sessionId / workspaceId、owner-domain entry ID 与安全 hash / summary；不引入跨域 operationId。
- 脱敏发生在 serialization boundary，不能只依赖调用点自觉处理。
- Log / audit scan 测试使用固定 fake credentials，断言原文不存在，同时保留安全 code 与 requestId。

## 4. 必须可区分的事件

以下事件 **MUST** 可区分：

- authentication failure
- authorization denial
- capability rejection
- approval decision
- credential refresh 与 scope mismatch
- credential 交付动作 `credential_lease_issued` / `credential_lease_redeemed` / `credential_revealed` / `credential_reveal_failed`，均不含值
- operation 终态

## 5. 授权数据变更

授权数据变更（`/api/v1/principal-grants/{username}` 管理面）**MUST** 逐条落 durable `audit_logs`。

- 动作名固定 `principal_grant_added` / `principal_grant_removed`。
- `resource_type=principal_grant`，`resource_id=<目标 userId>`，`user_id=<actor>`。
- `workspace_id`：实例级 `CREATE_ACCOUNT` 为 null，`MANAGE_WORKSPACE_AGENTS` 为目标 workspace。
- `details` 为 key=value 摘要：`subjectType=user subjectId=… atom=<ACTION>@<resource> self=<bool>`。
- 幂等重放不重复记审计。

## 6. 拒绝路径

- 越权或非法目标的拒绝（403 / 404 / 400）**MUST NOT** 写 durable audit，只进 JSONL 可观测通道。
- 原因是不给攻击者提供刷库面；这与 `AuditLogger` 的既有口径一致。
