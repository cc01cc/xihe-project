# XH 事件契约 v1

> 契约状态：`active`；实现状态：`partial`；Profile：`contract`。
> Owner：CP 事件契约 owner。
> 消费者：CP、Runtime、Agent、UI，以及 Go/MoonBit conformance lanes。
> 来源：Lead 触发架构裁定；语言无关 canonical model。
> 更新：2026-12-02。

## 1. 范围与权威

本目录冻结 `Event -> Subscription -> Handler -> Action` 的语言无关模型、
固定事件目录、两套投递语义和机器可读契约。

- 本文是本目录的规范正文；AsyncAPI、JSON Schema 与 fixtures 是同一契约的机器表达。
- HTTP route、请求 schema 与错误响应仍以 `spec/protocol/http/openapi.yaml` 为准。
- `spec/protocol/event-stream.md` §5 保留为当前 CP wire 与实现映射，不拥有第二套事件目录。
- 当前 CP wire 的 `type`、`schemaVersion`、`eventKey` 分别映射本契约的
  `eventType`、`payloadVersion`、`dedupeKey`。这是实现差集，不是兼容别名。
- 业务状态只以 ChatRun、Workspace Job、Approval、Workspace Task、Calendar、Schedule 等权威行为准。
- 事件是权威状态变化后的不可变事实，不是命令、状态重建源或第二套业务主键。

## 2. 非目标

- 不实现通用工作流引擎、任意脚本 Hook、动态插件沙箱或表达式语言。
- 不允许 URL、SQL、JSONPath、正则、类名或 feature-local trigger 进入订阅。
- 不把 `POST /chat`、`spawn_agent` 等命令改造成异步事件入队。
- 不承诺事件全序、exactly-once 或跨业务对象事务。
- 不在事件 payload 中放文件正文、模型上下文、原始工具参数或任何秘密。

## 3. 模型

| 层 | 职责 | 关键约束 |
| --- | --- | --- |
| Event | 已提交事实 | 不可变、最小定位信息、可去重 |
| Subscription | 主体与过滤 | 固定 filter 词汇、当前权限重查 |
| Handler | 通道选择 | 只能为 `advice` 或 `automation` |
| Action | 有界副作用 | 只能为五个固定类型 |

两条执行通道必须分开：

- `advice`：单次有界等待、返回建议、失败默认 `ask`、不创建执行对象、不进 automation outbox。
- `automation`：持久登记、异步执行、可重试、可取消、至少一次、Action 必须幂等。

命令入口保持同步：创建 ChatRun、直接提交工具调用、直接创建 Workspace Job 不先经过事件队列。
事件只服务状态变化后的异步副作用。

## 4. Event envelope

| 字段 | 类型 | 规则 |
| --- | --- | --- |
| `eventId` | UUID | 事件事实主键 |
| `eventType` | string | 固定事件目录中的 wire 名 |
| `payloadVersion` | integer | v1 固定为 `1` |
| `occurredAt` | date-time | 权威事实发生时间 |
| `recordedAt` | date-time | outbox 写入时间，可省略 |
| `workspaceId` | UUID | 租户边界，必填；无 workspace 的 pure-chat 不发事件 |
| `origin` | object | `{kind,id?}`；表示产生子系统，不表示因果主体 |
| `actor` | object | `{kind,id}`；`kind=user/agent/system`，`id` 是 principal 或 system id |
| `subject` | object | `{type,id,revision?}`；指向权威对象 |
| `refs` | array | 有类型引用；用于过滤与审计，不是外键 |
| `revision` | integer | 事件所依据的权威对象 revision；无 revision 的对象写 `0` |
| `dedupeKey` | string | 全局事件去重键，最长 200 字符 |
| `occurrenceKey` | string | 重复实例身份；时间和日历事件必填 |
| `visibility` | string | `session/workspace/owner/participants` |
| `correlationId` | string | 跨部件追踪 id，可省略 |
| `causationEventId` | UUID | 直接上游事件 id，可省略 |
| `rootEventId` | UUID | 自动化链根事件 id；depth>0 时必填 |
| `automationDepth` | integer | `0..4`；超过 4 的投递直接 dead-letter |
| `payload` | object | 事件专属最小事实 |

- `origin.kind` 封闭为 `control_plane`、`runtime`、`agent`、`scheduler`、`calendar`、`webhook`。
- `actor.kind=user/agent` 时 `actor.id` 是 principal id；`system` 时是 producer 名。
- `subject.type` 封闭为 `approval_request`、`chat_run`、`workspace_job`、`file`、`schedule`、
  `calendar_event`、`workspace_task`、`webhook_receipt`。
- `refs[].type` 封闭为 catalog 声明的引用类型；无值时为 `[]`。
- envelope 与 payload 都必须 `additionalProperties=false`；新增字段属于契约变更。
- envelope 与 payload 不得包含 token、密码、私钥、cookie、Authorization 头或凭据明文。

## 5. Event catalog

| Event | Origin | Visibility | Automation Actions | Identity |
| --- | --- | --- | --- | --- |
| `approval.requested` | `control_plane` | `session` | advice only | `approval.requested:<requestId>` |
| `chat.run.terminal` | `control_plane` | `session` | notify, wake, start run | `chat.run.terminal:<runId>` |
| `job.terminal` | `control_plane` | `workspace` | notify, start run, start job | `job.terminal:<jobId>` |
| `workspace.file.changed` | `runtime` | `workspace` | notify, start run, start job | `workspace.file.changed:<sourceEventId>` |
| `schedule.due` | `scheduler` | `owner` | all four automation actions | `schedule.due:<scheduleId>:<occurrenceKey>` |
| `calendar.event.starting_soon` | `calendar` | `participants` | notify, wake, start run | `calendar.event.starting_soon:<occurrenceKey>:<offsetSec>` |
| `workspace_task.completed` | `control_plane` | `workspace` | all four automation actions | `workspace_task.completed:<taskId>:<revision>` |
| `webhook.received` | `webhook` | `workspace` | notify, start run, start job | `webhook.received:<externalEventId>` |

`webhook.received` 的机器 schema 已预留，但入站 webhook 能力在 MVP 中标记为后续。

### 5.1 Event invariants

- `approval.requested` 在 pending approval 与 history 同事务提交后发布；重复 requestId 返回原事件。
- `chat.run.terminal` 每个 Run 最多一条；pure-chat 无 workspace 时不发布。
- `job.terminal` 只在首次非终态到终态时发布；后续补 `exitCode` 或 `endedAt` 不重发。
- `workspace.file.changed` 必须有持久 `sourceEventId`；Workspace SSE hint 与事件身份不相等。
- `schedule.due` 的 `scheduledFor` 是计划时间，`occurredAt` 是发布事实时间。
- `calendar.event.starting_soon.occurrenceKey` 必须标识具体重复实例；日历 event id 不足以去重。
- `workspace_task.completed` 只在 `in_progress -> done` CAS 成功后发布，revision 必须递增。
- `webhook.received` 的 body 是 opaque 且至多 128 KiB UTF-8；不得参与模板、命令或 prompt 展开。

## 6. Subscription

Subscription 的必填身份为 `subscriptionId`、`workspaceId`、`owner`、`eventTypes`、`handler`、
`action`、`enabled`、`revision` 与 `enabledSince`。

- `owner` 只允许 active `user` 或 `agent` principal；执行权限不得使用创建时快照。
- `eventTypes` 是 catalog 的非空子集；同一订阅的每个事件都必须与 Action 兼容。
- `revision` 用 CAS 更新；禁用订阅时取消尚未成功的 pending delivery。
- 新启用订阅不接收早于 `enabledSince` 的事件。
- 过滤词汇固定为 actor kind、origin、subject type、typed refs、path prefix 与 change type。
- `refs` 过滤采用 all-match：事件必须包含订阅列出的每一个 typed ref。
- `pathPrefixes` 只接受 Workspace-relative POSIX path，必须先规范化再比较。
- `excludeActor=true` 表示 actor 与订阅 owner 相同的投递不产生副作用，用于阻断自触发。
- advice 订阅由 principal hook 配置投影，不由普通 automation HTTP 面创建。
- 系统守卫模板的 `trigger_subscriptions` 只是声明的只读投影，随模板版本校验；
  真正落库的 advice 订阅在 principal 绑定 Workspace 后生成，四类守卫事件默认
  `enabled=false`，只有 `approval.requested` 沿历史行为自动启用。
- automation 订阅写面按 owner 当前 `AUTOMATION_SELF_MANAGE` 或 `AUTOMATION_MANAGE` 鉴权。

事件可见性在求值时必须与订阅主体相交：

- `session`：订阅 owner 必须仍可读该 Session。
- `workspace`：订阅 owner 必须仍是该 Workspace 的 active member。
- `owner`：只允许 source owner 的订阅。
- `participants`：只允许事件声明的 participant 或当前可读该来源的主体。

## 7. Action

| Action | Channel | Effect | Idempotency |
| --- | --- | --- | --- |
| `advise` | advice | 返回 advisory result | 不创建执行对象 |
| `notify_human` | automation | 写 durable human notification | `(deliveryId,recipient)` 唯一 |
| `wake_agent` | automation | 唤醒已有 AGENT participant | `automation:<deliveryId>` |
| `start_agent_run` | automation | 在已有 Session 启动 Run | `automation:<deliveryId>` |
| `start_workspace_job` | automation | 启动 Workspace Job | `automation:<deliveryId>` |

- `advise` 只允许 `approval.requested`，只写 approval 的 `policySummary.hooks`。
- `notify_human` 的 selector 封闭为 `self/taskOwner/taskLeader/participants/completedBy`。
- `notify_human` 收件人必须是 active human 且仍可读 source；不存在任意 userId 广播。
- `wake_agent` 只唤醒同一 Session 的 AGENT participant，并要求当前 `SPAWN_AGENT`。
- `start_agent_run` 必须引用已存在且可准入的 Session；不得创建 Session。
- `start_workspace_job` 必须通过 Workspace membership、`EXEC`、runtime policy 与配额。
- 四个 automation Action 在执行前重新鉴权；容量错误可重试，目标消失按 Action 规则结算。
- Action spec 是固定 schema：不放 URL、脚本、环境变量、动态 provider 选择或任意命令模板。

## 8. Advice channel

- 仅消费 `approval.requested`；默认超时 2 秒，单次尝试，不重试。
- 超时、异常、空结果与 lease 过期都结算为 `ask`。
- advisory result 只作为建议展示，MUST NOT 自动 approve、deny、执行工具或创建 Run/Job/Task。
- advice 事件和 attempt 可以持久化审计，但 MUST NOT 进入 automation outbox 或 delivery worker。
- 重复 advice 投递不得重复 patch 同一 approval；结果必须可幂等重放。

## 9. Automation channel

automation 使用 durable outbox / consumer record，不以进程内 after-commit 回调作为投递保证。

| 状态 | 含义 |
| --- | --- |
| `pending` | 已登记，等待 claim |
| `leased` | 已被 worker claim |
| `succeeded` | 副作用完成 |
| `dead_letter` | 永久失败或超过预算 |
| `cancelled` | 订阅禁用、目标取消或策略取消 |

- 权威状态与 event outbox 行必须在同一数据库事务提交；事件写入失败必须回滚权威状态。
- 同一 transaction 内还应写 consumer delivery/result 行；请求线程不得执行 Action。
- `eventId` 是事实身份，`dedupeKey` 是事件去重键；重复 dedupeKey 返回原 eventId。
- `(dedupeKey, subscriptionId)` 唯一决定一次副作用；重复投递只允许一个成功结果。
- 至少一次投递；瞬时错误重试，永久错误 dead-letter。
- 默认最多 8 次尝试，2 秒起指数退避，封顶 300 秒；每次写 `attempts`、`lastError`、
  `nextAttemptAt` 与 `deadLetterAt`。
- worker 在 claim 后重放必须复用同一 `deliveryId`；lease 过期回到可 claim 状态。
- `notify_human` 以 `(deliveryId,recipient)` 唯一约束保证不会重复通知。
- 命令型 Action 把 `automation:<deliveryId>` 传给领域命令，重放返回原 Run 或 Job。
- 订阅禁用、日历取消/改期或源目标消失时，未成功 delivery 必须取消或重排。
- dead-letter 不自动复活；人工 replay 必须保留原 delivery 身份与审计。

## 10. Feature boundaries

### 10.1 Approval

- `approval.requested` 是 durable fact；会话 SSE 的同名 UI 提示不是该事实。
- guard 只属于 advice，不得把 Hook 变成普通 automation 或自动决策器。
- approval 决定本身不自动生成第二个 `approval.requested`。

### 10.2 Runs, jobs and files

- `chat.run.terminal` 与 `job.terminal` 的权威状态仍在 ChatRun 与 Workspace Job。
- Workspace watcher/ingress MUST NOT 直接创建 Session、ChatRun、Workspace Job 或 Checkpoint。
- 文件事实登记成功后，只有固定 Subscription + Action 可间接创建 Run/Job。
- 文件事件没有持久 `sourceEventId` 时不得进入 automation 总线。
- 文件 SSE sequence 只服务 UI 顺序，不是事件身份或 replay cursor。

### 10.3 Schedules and calendars

- `scheduled_tasks` 只是时间源与提醒投影载体，不是通用事件总线或第二套业务状态。
- 事件行不得复用 `next_fire_at` 作为唯一身份；扫描 claim 后必须生成 occurrence。
- `schedule.due` 的 `occurrenceKey` 至少包含 schedule 身份与计划实例；rerun 必须使用新实例身份。
- 日历业务实体留在 Calendar，不得复制进 `scheduled_tasks`；可引用 reminder projection 或 task id。
- 简单会前提醒只配置 `notify_human`，不得强制创建 Agent Run。
- 开启会前准备后才允许 `start_agent_run`；准备 Action 读取关联 task/decision refs，知识库未落地不阻塞提醒。
- `calendar.event.updated/cancelled` 必须停用旧时间源、取消 pending delivery；已发布事实不可改写。
- 重复日历实例以 `occurrenceKey` 为唯一 occurrence 身份，事件 id 不是 occurrence id。

### 10.4 Task completion

- 任务持久状态仍只有 `todo/in_progress/done`；`blocked` 是由依赖派生的读时状态。
- `workspace_task.completed` 只在 CAS `in_progress -> done` 成功时发布；replay 不重发。
- payload 定位 task、completedBy、completedAt、owner/leader；workspaceId、revision、refs 在 envelope。
- 订阅必须能按 actor、origin、subject/ref 范围过滤。
- `excludeActor=true` 用于避免 leader 完成任务后再次触发自己。
- leader 为 human 时使用 `notify_human`；leader 为 agent 时按配置选择 `wake_agent` 或 `start_agent_run`。
- 若要表达 blocked 变化，使用独立的派生事件并新裁定；不得把 `blocked` 落成第四种持久状态。

### 10.5 Webhook

- `webhook.received` 在 MVP 中为 reserved；启用前必须冻结签名、时间窗、nonce、重放、幂等与 body 上限。
- 签名通过、nonce/event id 去重与 receipt/outbox 写入必须在同一事务完成。
- webhook 请求线程只登记事实，不执行 Action。

## 11. Security, visibility and audit

- 事件 payload 只放定位与最小事实，不放原始工具参数、完整 LLM 输入、文件正文或秘密。
- 审计记录 eventId、eventType、subscriptionId、deliveryId、action、outcome 与错误码。
- 审计不得记录凭据、Authorization 头、prompt 正文或 webhook signing secret。
- 每次 Action 必须重新判定当前权限、可见性与配额。
- `notify_human` 的可见受众必须来自 authority row，不由客户端提交任意 recipient 列表。
- dead-letter 与错误日志必须使用已脱敏错误；不得把原始 provider 响应写入事件。

## 12. Change control

- Event/action/filter/origin/visibility 都是封闭集合；扩展必须修改 catalog、schema、fixtures 与消费者矩阵。
- `payloadVersion=1` 内不得增加或删除字段；不兼容变化提升 payload version 或新增事件类型。
- 删除、改名或改变语义必须提供 supersede 指针与消费者迁移说明。
- 新事件必须同时声明 producer transaction boundary、visibility、dedupe 身份、occurrence 需求与 Action 兼容性。
- 不从事件重放重建业务状态；需要当前状态时回源权威行。

## 13. Machine contract

| 文件 | 内容 |
| --- | --- |
| `asyncapi.json` | AsyncAPI 3.x 事件目录、channels、operations 与兼容矩阵 |
| `schemas/event-envelope.schema.json` | envelope 与 typed refs |
| `schemas/event.schema.json` | 八个事件的 payload 与 envelope 约束 |
| `schemas/subscription.schema.json` | 两通道订阅和固定 filter |
| `schemas/action.schema.json` | 五个强类型 Action |
| `schemas/automation-delivery.schema.json` | durable delivery 状态与重试字段 |
| `fixtures/` | 正反例、订阅样例、delivery 与去重向量 |
| `verify.mjs` | 无第三方依赖的 schema/ref/枚举/幂等键校验 |

运行：

```powershell
node spec/events/verify.mjs
```

期望输出 `event contract check PASS`，并打印事件数、fixture 数、dedupe case 数与 schema ref 数。

## 14. Representative flows

- 日历简单提醒：Calendar 写事件 -> automation subscription -> `notify_human` -> durable notification；不创建 Run。
- 日历会前准备：用户开启准备 -> `start_agent_run` -> Agent 读取 task/decision refs；知识库不可用只降级检索。
- 任务完成：CAS 成功 -> `workspace_task.completed` -> 按 leader 类型通知或唤醒；`excludeActor` 阻断自触发。
- 审批建议：pending approval 提交 -> `approval.requested` -> advice -> `ask` 默认；不进入 outbox。
