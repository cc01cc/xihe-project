# 入站 Webhook 契约

> 契约状态：`active`；实现状态：`implemented`；Profile：`security`。
> Owner：CP Security/Trigger owner。
> 来源：task-1716 / D-1981；task-1715 实现。更新：2026-12-01。
> 消费者：CP webhook ingress、automation subscription 管理、外部系统集成方。

## 1. 边界

- webhook 是外部事实的入站面，不是用户 API，也不是第二套业务状态。
- 请求线程只登记事实；不得创建 Session、ChatRun、Workspace Job，也不得执行 Action。
- endpoint 不是用户身份：外部请求不能读 workspace、订阅、历史或其他资源。
- 事件目录只新增 `webhook.received`；禁止动态事件类型、任意注入或 feature-local trigger。

## 2. Endpoint 与 secret

- 每个 `webhook.received` 订阅最多一个 endpoint。
- secret 为 32 字节随机值；数据库只存既有的 AES-GCM envelope 密文。
- endpoint id 作为 envelope 的关联数据，防止密文在 endpoint 之间移植。
- 明文只在创建响应返回一次；列表/详情/禁用响应永不返回明文。
- endpoint 管理要求 `AUTOMATION_MANAGE` 并写 durable audit。

## 3. 请求鉴权

公开入口：`POST /api/v1/webhooks/{endpointId}`，不要求用户 JWT。

必填头：

| 头 | 规则 |
| --- | --- |
| `X-XH-Webhook-Timestamp` | epoch 秒或 ISO instant；与服务器时间偏移不超过 300 秒 |
| `X-XH-Webhook-Nonce` | 非空，最长 128 字符；同一 endpoint 持久唯一 |
| `X-XH-Webhook-Event-Id` | 非空，最长 146 字符（`event_key` 固定前缀占 54 字符，整键须 ≤ 200）；同一 endpoint 持久唯一 |
| `X-XH-Webhook-Signature` | 十六进制 HMAC-SHA256；允许可选 `sha256=` 前缀 |

签名原文：

```text
HMAC-SHA256(secret, timestamp + "." + nonce + "." + rawBody)
```

验证使用常量时间比较，并覆盖原始字节，不做 JSON 重序列化。

## 4. 拒绝与幂等

- 坏签名或缺失/过期时间戳：401，不落事件。
- 已用 nonce：409 `WEBHOOK_REPLAYED`，不落事件。
- 重复 event id：202 幂等接受，沿用原 `trigger_events.id`，不新增事件或 receipt。
- body 超过 128 KiB：413 `WEBHOOK_BODY_TOO_LARGE`，不落事件。
- 每 workspace 每分钟默认 60 次请求；超限 429 `WEBHOOK_RATE_LIMITED`，不落事件。
- 所有拒绝都发生在 receipt/event 写入之前。

## 5. 事件

- wire：`webhook.received`；sourceKind：`webhook`；visibility：`workspace`。
- actor：`system` / `webhook:<endpointId>`。
- eventKey：`webhook.received:<subscriptionId>:<externalEventId>`。
- payload 最小字段：`externalEventId,receivedAt,contentType,bodySha256,body`。
- 同一事务写 `webhook_receipts` 与 `trigger_events`；事件失败时 receipt 一并回滚。

## 6. Action 兼容

| Action | 是否允许 |
| --- | --- |
| `notify_human` | 允许 |
| `start_agent_run` | 允许 |
| `start_workspace_job` | 允许 |
| `wake_agent` | 拒绝 |
| `advise` | 拒绝 |

Action 只由 automation delivery worker 执行。actionSpec 仍为固定字段；webhook body 不得成为任意命令或任意 prompt。

## 7. 决策

### Reject before durable write

- 裁定：签名、时间窗、nonce、大小与速率失败一律在 receipt/event 写入前拒绝。
- 边界：只覆盖外部 webhook ingress；不改变其他七事件的同事务发布语义。
- 反例：拒绝请求仍留下 `webhook_receipts` 或 `trigger_events` 行，即判违规。
- 被否掉的替代方案：先写 receipt 再校验。否，因为失败请求会污染幂等身份并让重放不可区分。

### One endpoint per subscription

- 裁定：每个 webhook 订阅只能有一个 endpoint，endpoint 与订阅同事务创建。
- 边界：订阅管理面可以禁用 endpoint；不允许一个订阅注册多个入站 secret。
- 反例：同一订阅出现两个 enabled endpoint，或轮换 secret 时修改旧 endpoint 而非新建，即判违规。
- 被否掉的替代方案：一个订阅多 endpoint 扇出。否，因为它会让 eventKey 中的 subscription 身份不再唯一对应入站事实。

### Action only on delivery

- 裁定：webhook 请求线程不得执行 Action，只登记事实；Action 由 delivery worker 执行。
- 边界：`notify_human`、`start_agent_run`、`start_workspace_job` 都走既有 delivery 路径。
- 反例：webhook 请求内出现 `SessionWakeupService.wakeup`、`WorkspaceJobStartService` 或 `ChatRun` 写入，即判违规。
- 被否掉的替代方案：请求内同步执行 Action。否，因为外部请求延迟与失败会直接变成平台执行状态。
