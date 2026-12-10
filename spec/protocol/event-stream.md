# XH 事件流

> 契约状态：`proposed`；实现状态：`partial`；Profile：`protocol`。
> Owner：CP/Runtime/Agent 跨边界 owner。
> 来源：PLAN-0385；PLAN-0408 承接 Session 派生状态事件；PLAN-0660 M5-B 承接用户问答；
> task-1693 承接自动化事件；task-1721 收口七事件 wire、Action 与事务边界；
> task-1715 承接 webhook.received（D-1981）。更新：2026-12-01。
> 消费者：CP、UI、Agent、Runtime

## 1. Chat Session SSE

入口：`GET /api/v1/events?sessionId=`。Session SSE payload 单一真源为 [event-stream.schema.json](event-stream.schema.json)。
生成产物见 `sseEvents.d.ts` 与 `sse_events.py`，Java 端校验见 `SseEventSchemaContractTest`。
本文冻结生命周期和 ownership：

- 一个 `sessionId` **MUST** 只有一个 active emitter；新连接替换旧连接并递增 generation。
- `POST /api/v1/chat` **MUST** 先通过 SSE subscription 与每会话 run 上限 gate（`maxConcurrentRunsPerSession`，默认 2；cap 满 → 409 `CHAT_IN_PROGRESS`，PLAN-0645），再持久化消息/run。
- `done` **MUST** 只结束当前 ChatRun，不得关闭 Session SSE。
- `heartbeat` 是 transport event，不得进入 UI MessagePart。
- `derived_state_changed` 是 child terminal 提交后的 best-effort refresh hint，
  发送到**父 Session**的 SSE channel。
  data JSON 恰好 `{sessionId,runId,state,at}` 四键；`sessionId/runId/state` 标识 child Run，
  `at` 等于其 durable `chat_runs.terminal_at`。
  接收端只据此重新读取父 Session derived-state API。
  Inbox 是通知事实源，SSE 不承诺必达、replay 或与 DB 原子。
- `token`、`tool_call`、`tool_result`、`approval_request`、`error` 和 `done` 的顺序/字段以事件实现和 OpenAPI 为准；重连只能回放被授权 Session 的可恢复事件。
- 会话 SSE 的 `approval_request` 是 UI 事件，不是 §5 的 `approval.requested` durable fact。
- `requestId`、`runId`、`sessionId`、`workspaceId` 必须贯通日志、durable record 和 UI 本地视图；不得把 raw tool arguments 放入 approval event。
- **`session_question_asked` 不是会话 SSE 事件**：它出现在 CP ↔ Agent 的内部流上，由 CP 消费后转成 durable 行 + 用户通道 hint，**不转发**给 `GET /api/v1/events`（见 §4）。

## Context durable append（PLAN-0416）

- caller 在首次 append 前生成稳定 `eventId`，复用现有 `context_events` UUID 主键；超时或响应丢失后重试沿用同一身份。同 owner/identity/content 返回原 sequence，owner 或内容冲突必须拒绝。
- append 重试不重放 provider 请求或工具 dispatch，不增加第二套事件身份或持久化表。Context projection 和 UI 不应把同一逻辑事件显示两次。

## 2. Workspace SSE

入口：`GET /api/v1/workspaces/{workspaceId}/events`，Runtime ingress：`POST /internal/v1/runtime/workspaces/{workspaceId}/events`。

- Workspace SSE 不要求 Session 存在，按 Workspace membership 鉴权。
- 事件只携带 Workspace-relative path、变更类型和 Workspace-local sequence；不得包含宿主绝对路径、文件正文或完整目录树。
- v1 不持久化 replay log；sequence gap 发送 `snapshot_required`，UI 通过已有 HTTP/MCP 读取重建。
- SSE 本身仍不持久 replay；`workspace.file.changed` 的 durable fact 另见 §5，二者不是同一身份。
- Workspace 删除提交后关闭订阅；Chat SSE 和 Workspace SSE 不互相注入事件。

## 3. 事件 ownership

| 事件面 | 生产者 | 中继/持久化 owner | 消费者 |
|---|---|---|---|
| ChatRun/Agent event | Agent | CP | UI、durable ChatRun/context projection |
| approval event | CP gate 或 Agent relay | CP | UI、Agent decision path |
| user question event | Agent（内部流 `session_question_asked`） | CP：`user_questions`（V128）是唯一事实源；公开面只有用户通道 hint | CP relay、UI 投影（**不进**会话 SSE） |
| user channel hint | CP（`UserChannelPort`） | 无 durable 副本；推送失败只记日志 | UI（refresh hint，重读投影） |
| derived_state_changed | CP ChatRunTerminalService（child terminal commit 后 best-effort） | Inbox 是 durable source；CP SSE 仅提示 | 父 Session UI → refetch derived-state |
| Workspace file hint | Runtime watcher | CP Workspace event manager | UI |
| Automation event | CP 领域服务或 Runtime ingress | `trigger_events` + `trigger_deliveries` | 固定 Action 执行器 |
| Domain history / audit projection | CP domain services/Runtime callback | Owning ChatRun, Workspace Job, MCP invocation or Approval record; CP audit read model | UI audit、内部 trace |

会话与用户通道的 wire schema 不在本文复制；自动化事件 wire 以 §5 为准。来源和语义冲突必须登记到 PLAN-0385 evidence。

## 4. 用户问答事件（PLAN-0660 M5-B）

> 事件名以代码为准（`grep -n "session_question_asked\|user_question"`）。
> **没有** `user_question_asked` / `user_question_answered` /
> `user_question_cancelled` / `user_question_expired` 这四个独立事件名。
> 全链只有**两条 wire 事件**，四态只作为 hint 的 `state` 字段值出现。

| 事件 | 面 | 载荷 | 消费 |
|---|---|---|---|
| `session_question_asked` | CP ↔ Agent 内部流 | `{question, expiresAt?, askedByParticipantId?}` | CP relay 后不进入会话 SSE |
| `user_question` | 用户通道 `GET /api/v1/user-events` | `{questionId, sessionId, state}`，`state` 当前恒为 `pending` | UI 收到即重读 `GET /api/v1/user-questions` |

`session_question_asked` 的穷举分支见 `ChatController` 的 relay 段。
`question` 最长 2000 字符；`expiresAt` 只在 `askTimed` 时携带。

冻结的语义：

1. **顺序 = durable 先、hint 后**：CP 先在同一事务里落 `user_questions` 行，再推 `user_question`。hint 是 fire-and-forget，推送失败只记日志，不回滚、不影响 Agent 的等待。
2. **正文不出 CP**：问答正文只出现在 `session_question_asked` 与内部 respond wire。
   不写日志、审计或 problem detail，不进任何 SSE 公开载荷。
   会话流里 grep 不到问题或回答正文（T5.11 判定）。
3. **结算不产生事件**：`answered`/`expired`/`cancelled` 不推新事件，也不重推 hint。
   作答方从 `POST /api/v1/user-questions/{id}/answer` 收敛，其他端重读投影
   （`spec/session/user-channel.md` §6a.4）。
4. **被拒的提问没有事件**：relay 门拒绝只记 CP 日志，不落行、不推 hint。
   UI 不会出现“卡片没有对应行”；子 run 上也不会发出该事件（T5.16）。
5. **通道无 replay**：用户通道没有 `Last-Event-ID` 语义，订阅晚于发送就丢 hint。
   重连是全新订阅；hint 只是 refresh 提示，事实源是用户问答读面与派生 `pendingCount`。
6. 事件名集合封闭：用户通道只有 `connected` / `participant_notified` / `user_question` /
   `announcement_changed` / `security_notice_created` 五个（`spec/session/user-channel.md` §4），
   内部 `wake_*` 名永不过该通道。

## 5. Automation event stream

> 实现状态：八事件与固定 Action 已落地；task-1721 收口前七事件，task-1715 收口第八事件。
> 语言无关 canonical model、固定 catalog 与机器契约见 [`../events/README.md`](../events/README.md)。
> 本节只保留当前 CP wire/实现映射；HTTP 订阅面以 OpenAPI 为准。
> 当前 wire 的 `type`、`schemaVersion`、`eventKey` 对应 canonical
> `eventType`、`payloadVersion`、`dedupeKey`；这是实现差集，不是第二套契约。

### 5.1 边界与不变量

- 自动化事件流不是客户端 SSE，也不替代 Chat SSE、Workspace SSE 或 user channel。
- 事件是权威状态变化后写入的不可变事实；不是命令，也不是第二套业务状态。
- 读取当前业务状态必须回源权威行；事件 payload 只放定位与最小事实。
- 事件写入与权威状态变更同事务；事件插入失败必须回滚权威写入。
- v1 事件目录封闭为 5.3 的八个 wire 名；新增、删除或改名必须新裁定并补兼容矩阵。
- 事件名、Action 名、filter 键与 actionSpec 都是封闭集合。
- 禁止脚本、插件、类名、URL、JSONPath、SQL、正则与 feature-local trigger。
- 事件没有全序承诺；顺序由 `revision`、`occurrenceKey` 或 durable 时间字段表达。
- `workspace.file.changed` 属于八事件正文；Runtime 持久 `sourceEventId` 是它的幂等身份。
- `webhook.received` 是第八事件：外部请求通过 endpoint HMAC 后登记的不可变事实。
- `workspace_task.completed` 的 `blocked` 是读时派生状态，不是第四种持久状态，也不是独立事件。
- 事件不是状态重建源；不从 `trigger_events` 重放业务状态。
- `trigger_events.workspace_id` 必填；没有 workspace 的 pure-chat run 不发布 `chat.run.terminal`。
- user channel 的 `security_notice_created`（以及 trigger notification hint）不属于本节事件目录。
- 进程内终态通知仍可服务现有观察者，但不是 durable wire 事件。

### 5.2 Event envelope

| 字段 | 契约 |
| --- | --- |
| `eventId` | `trigger_events.id`，CP 生成 UUID |
| `eventKey` | 业务幂等键，全局唯一，最长 200 字符 |
| `type` | 5.3 的八个 wire 名之一 |
| `schemaVersion` | 固定 `1` |
| `workspaceId` | 租户边界，必填 |
| `occurredAt` | 权威事实发生时间 |
| `recordedAt` | CP 写入事件行时间 |
| `sourceKind` | 5.3 的 source 值之一 |
| `sourceId` | 权威对象 id |
| `actor` | `{kind,id}`；kind 为 `user`、`agent` 或 `system` |
| `subject` | `{type,id,revision?}`；当前事件用 source 对象作为 subject |
| `visibility` | `session`、`workspace`、`owner` 或 `participants` |
| `correlationId` | 跨部件追踪 id，可空 |
| `causationEventId` | 直接上游事件 id，可空 |
| `rootEventId` | 自动化链根事件 id，可空；depth>0 时必填 |
| `automationDepth` | `0..4`；worker 对 `>4` 直接 dead-letter |
| `payload` | JSON object；最小字段见 5.3 |

源码事实：当前八个 publisher 均写 `automationDepth=0`，`causationEventId` 与
`rootEventId` 为空；`correlationId` 由各 publisher 选值。链式 depth/root 传播尚未
端到端落地，worker 只拒绝显式 `>4` 的事件；不得据此宣称自动链已闭环。

### 5.3 Event catalog v1

| wire | sourceKind | visibility | actor kind / id | eventKey |
| --- | --- | --- | --- | --- |
| `approval.requested` | `approval` | `session` | `user` / run.userId 或 `agent` / run.agentPrincipalId | `approval.requested:<requestId>` |
| `chat.run.terminal` | `chat_run` | `session` | `system` / `system` | `chat.run.terminal:<runId>` |
| `job.terminal` | `workspace_job` | `workspace` | `system` / `system` | `job.terminal:<jobId>` |
| `workspace.file.changed` | `file` | `workspace` | `system` / `runtime-file-watcher` | `workspace.file.changed:<sourceEventId>` |
| `schedule.due` | `schedule` | `owner` | `system` / `scheduled-task-scanner` | `schedule.due:<scheduleId>:<occurrenceKey>` |
| `calendar.event.starting_soon` | `calendar` | `participants` | `system` / `calendar-reminder-scanner` | `calendar.event.starting_soon:<occurrenceKey>:<offsetSec>` |
| `workspace_task.completed` | `workspace_task` | `workspace` | `user` / completedByUserId | `workspace_task.completed:<taskId>:<revision>` |
| `webhook.received` | `webhook` | `workspace` | `system` / `webhook:<endpointId>` | `webhook.received:<subscriptionId>:<externalEventId>` |

| wire | payload 必填 | publisher 追加 |
| --- | --- | --- |
| `approval.requested` | `requestId,runId,sessionId,tool,actionClass,expiresAt` | `—` |
| `chat.run.terminal` | `runId,sessionId,status,terminalOutcome,terminalAt` | `parentRunId?` |
| `job.terminal` | `jobId,status,scope,endedAt` | `sessionId?,runId?,exitCode?,cancelReason?,errorCode?` |
| `workspace.file.changed` | `sourceEventId,rootId,path,changeType` | `—` |
| `schedule.due` | `scheduleId,occurrenceKey,scheduledFor,ownerPrincipalId` | `workspaceId,triggerKind,targetKind,refs` |
| `calendar.event.starting_soon` | `occurrenceId,occurrenceKey,startsAt,offsetSec` | `calendarEventId,reminderId,preparationEnabled,participantIds,refs` |
| `workspace_task.completed` | `taskId,revision,completedAt,completedBy,ownerPrincipalId,refs` | `leaderAssigned,taskLeaderPrincipalId?` |
| `webhook.received` | `externalEventId,receivedAt,contentType,bodySha256,body` | `—` |

必填列来自 `TriggerValidation.requirePayloadShape`；publisher 追加列是当前实际写入，
消费方必须容忍额外字段。

- `approval.requested` 的 actor 取产生审批的 run 主体，不是审批决定人。
- `chat.run.terminal` 只在 workspace-scoped run 发布；pure-chat run 无 workspace 时跳过。
- `job.terminal` 只在首次非终态到终态发布；后续补 `exitCode` 或 `endedAt` 不产生第二条事件。
- `schedule.due` 的 `occurredAt` 是发布时刻，`scheduledFor` 是计划时刻；`refs` 至少含 `schedule:<scheduleId>`。
- `calendar.event.starting_soon` 源码当前把 `occurrenceId` 与 `calendarEventId` 都写日历事件 id；
  重复实例身份以 `occurrenceKey` 为准，`occurrenceId` 不是第二套 occurrence 主键。
- `workspace_task.completed` 无 leader 时 `ownerPrincipalId` 回退创建者并写 `leaderAssigned=false`；
  `refs` 末尾追加 `workspace_task:<taskId>` scope 标记。
- `webhook.received` 的 `body` 是有界 opaque 事实，上限 128 KiB；不得参与模板展开、命令拼接或 prompt 注入。
- `webhook.received` 的 `actor` 是 `system` / `webhook:<endpointId>`，不是用户 JWT 身份。

### 5.4 投递语义

| 维度 | advice | automation |
| --- | --- | --- |
| handler / action | `advice` / `advise` | `automation` / 4 个固定 Action |
| 事件范围 | 仅 `approval.requested` | 其余七个事件 |
| 等待 | 单次有界，默认 2 秒 | 异步 |
| 持久化 | 事件 + delivery + attempt | 事件 + delivery + result |
| 重试 | 不重试；`attempts < 1` | 最多 8 次；2 秒起指数退避，封顶 300 秒 |
| 失败默认 | 超时、异常、空结果、lease 过期都记 `ask` | 永久错误 dead-letter；瞬时错误重试 |
| 执行器 | `TriggerAdviceService` | `TriggerDeliveryWorker` |
| 结果落点 | 只 patch `policySummary.hooks` | 领域命令或 durable 通知 |
| 投递身份 | `deliveryId` 单次尝试 | `deliveryId` 稳定；命令键 `automation:<deliveryId>` |

- advice 订阅由 principal hooks 投影物化，按 workspace、owner、advisorKind 唯一。
- advice 不在 automation HTTP 创建枚举中，也不进入 automation worker。
- advice 默认 2 秒（`cp.trigger.advice-timeout-ms`）；不重试，不创建 run、job、session 或 task。
- advice 超时、异常、空结果或 lease 过期都结算为 `ask`；重复投递不得重复 patch。
- advice 只写 approval 的 `policySummary.hooks`，不执行 approve、deny 或工具调用。
- automation 只承诺 at-least-once；`event_key` 全局唯一，delivery 以 `(subscription_id,event_id)` 唯一。
- 新订阅不接收早于 `enabledSince` 的事件；禁用订阅取消尚未成功的 pending delivery。
- delivery 状态为 `pending`、`leased`、`succeeded`、`dead_letter`、`cancelled`。
- 可重试结果回到 `pending`；通用 `target_gone` 结果记 `cancelled`；永久错误进 `dead_letter`。
- `wake_agent` 的目标消失是显式 dead-letter，不走通用 `target_gone` 的 cancelled 分支。
- dead-letter 不自动复活；当前只有 service 层 `replayDeadLetter` 入口，未暴露 HTTP 路由。
- Action 执行前按 owner 当前权限重新鉴权，不能信任订阅创建时的权限快照。
- `notify_human` 收件人必须是 active human 且当前可读 source；不存在任意 userId 广播。

源码事实修正：`notify_human` 以 `(delivery_id,recipient_user_id)` 唯一约束幂等，
resultRef 为 `notification:<deliveryId>`。`automation:<deliveryId>` 只用于
`wake_agent`、`start_agent_run`、`start_workspace_job` 的领域命令；不要把四者写成
同一个落库键。

### 5.5 Action catalog v1

固定 Action 共 5 个；automation 仅允许 4 个。`advise` 是 advice 通道，
不进入 automation worker。

| Action | handler | 允许事件 |
| --- | --- | --- |
| `advise` | advice | `approval.requested` |
| `notify_human` | automation | 七个 automation 事件 |
| `wake_agent` | automation | `chat.run.terminal`、`schedule.due`、`calendar.event.starting_soon`、`workspace_task.completed` |
| `start_agent_run` | automation | 七个 automation 事件 |
| `start_workspace_job` | automation | `job.terminal`、`workspace.file.changed`、`schedule.due`、`workspace_task.completed`、`webhook.received` |

- `advise`：actionSpec `{advisorKind?}`；入口 `TriggerAdviceService` 调用 `GuardAdviceService`。
- `notify_human`：actionSpec `{selector,title,body?}`；selector 封闭为
  `self`、`taskOwner`、`taskLeader`、`participants`、`completedBy`。
- `notify_human`：入口 `HumanNotificationStore`；先写 durable 通知，提交后再发 user hint。
- `notify_human`：幂等以 `(delivery_id,recipient_user_id)` 唯一约束实现，resultRef 为 `notification:<deliveryId>`。
- `wake_agent`：actionSpec `{participantId}`；入口 `WakeDispatchService.fire`。
- `wake_agent`：要求同会话 AGENT participant 与当前 `SPAWN_AGENT`；容量拒绝重试，目标消失 dead-letter。
- `start_agent_run`：actionSpec `{sessionId,prompt}`；入口 `SessionWakeupService.wakeup`。
- `start_agent_run`：要求 `SPAWN_AGENT` 与会话准入；容量拒绝重试，目标消失 cancelled。
- `start_workspace_job`：actionSpec `{command,args?,cwd?,timeoutSecs?,scope?}`；
  入口 `WorkspaceJobStartService.startForWorkspace`。
- `start_workspace_job`：只允许 human owner；要求可访问 workspace、`EXEC`、
  `USE_WORKSPACE_RUNTIME` 与 backend policy。
- `start_workspace_job`：容量或 5xx 重试；参数、鉴权或 4xx 永久错误 dead-letter。
- 三个命令型 Action 把 `automation:<deliveryId>` 传给领域命令；重放返回原 run 或 job。
- `webhook.received` 只允许 `notify_human`、`start_agent_run`、`start_workspace_job`；
  `wake_agent` 与 `advise` 被拒绝。
- actionSpec 上限以 `TriggerActionSpec` 与 OpenAPI 为准：prompt 20000、command 4096、
  cwd 1024、args 128 项且单项 4096、timeoutSecs 1..86400、scope 为 `run|session|workspace`。
- 订阅 HTTP 面为 `GET/POST /api/v1/workspaces/{workspaceId}/automation/subscriptions`
  与 `PATCH/DELETE /api/v1/workspaces/{workspaceId}/automation/subscriptions/{id}`。
- 写面按 owner 使用 `AUTOMATION_SELF_MANAGE` 或 `AUTOMATION_MANAGE`；owner 权限每次执行时重查。

### 5.6 同事务发布边界

- `approval.requested`：`ApprovalService.recordPending`（`@Transactional`）在 pending 行保存后发布；
  事件失败回滚 pending 与 history；重复 requestId 返回原行，不补第二条事件。
- `chat.run.terminal`：`ChatRunTerminalService.terminalize`（`REQUIRES_NEW`）在 CAS 成功后、
  同一事务发布；事件失败回滚终态与 history；进程内终态通知仍在提交后单独发送。
- `job.terminal`：`JobStateService.applyIncoming` 在持有行锁的 Job 事务内、首次非终态到终态时发布；
  事件失败回滚 Job 与 history；后续补字段不重发。
- `workspace.file.changed`：`RuntimeWorkspaceEventIngressService.registerFileChanged`（`@Transactional`）
  先提交事件，controller 再发 SSE hint；SSE 失败不回滚事件；重复 `sourceEventId` 返回原事件。
- `schedule.due`：`TriggerScheduleOccurrenceService.fireDue`（`@Transactional`）或
  `dispatchRerun`（`MANDATORY`）
  顺序为 CAS 时间源、插 occurrence、发事件、mark published、推进 `next_fire_at`；任一步失败整体回滚。
- `calendar.event.starting_soon`：`CalendarReminderDueService.fireDue`（`@Transactional`）
  使用共享 occurrence 表，顺序同上；stale config 只取消 time source，不发事件。
- `workspace_task.completed`：`WorkspaceTaskService.complete`（`@Transactional`）在
  `in_progress -> completed` CAS 成功后发布；CAS 失败或重放不发事件；事件失败回滚状态与审计。
- `webhook.received`：`WebhookIngressService.accept`（`@Transactional`）在签名、时间窗、nonce
  与 event id 去重都通过后，同一事务写 `webhook_receipts` 与 `trigger_events`；请求线程不执行 Action。

同事务的含义是事件行与权威行在同一 DB 事务；不允许先提交业务再 best-effort 补事件。
进程内 Spring event、Workspace SSE hint 与 user channel hint 都不是 durable 事件。

日历改期边界：旧 reminder 已发布 immutable 事件后不能改写旧 `event_key`；当前实现
取消旧 projection 与 pending delivery，停用旧 time source，已发布事实保留；新时间使用
新 occurrence 或 offset key。

### 5.7 消费者与停止条件

- 消费者需要业务状态时必须回源权威行；不得从事件 payload 重建第二套状态。
- `event_key` 重复插入返回原 event id；不得产生第二条事件。
- 同一 `(subscription_id,event_id)` 只生成一条 delivery；重试复用同一 `deliveryId`。
- 命令型 Action 重试必须复用 `automation:<deliveryId>`；`notify_human` 复用唯一约束。
- `chat.run.terminal` 每个 run 最多一条；`job.terminal` 每个 job 最多一条。
- `workspace_task.completed` 的 key 含 revision；重新打开后再次完成产生新 revision 事件。
- `schedule.due` 与日历提醒使用 occurrence key；rerun 不复用旧 occurrence 身份。
- 没有全序承诺；需要顺序时使用 revision、occurrenceKey 或 durable 时间字段。
- Workspace SSE sequence 仍只是 UI 顺序提示，不是自动化事件顺序或身份。
- 目录外事件、派生状态事件与审批决定事件都不在 v1；`webhook.received` 是唯一的第八事件。
- 新事件必须同批补 wire、visibility、actor、eventKey、payload、Action 兼容与事务边界。

### 5.8 与 OpenAPI 和 inventory 对齐

- OpenAPI `AutomationSubscriptionCreateRequest.eventType` 只列七个 automation 事件，
  不含 `approval.requested`；后者由 hooks 投影为 advice 订阅。
- 八个事件的 wire 与 payload 以本节为准；OpenAPI 冻结订阅管理、webhook ingress 与 Runtime ingress 的 HTTP 面。
- Runtime ingress `POST /internal/v1/runtime/workspaces/{workspaceId}/events` 的
  `sourceEventId` 在 `file_changed` 时必填；202 响应的 `eventId` 是 durable fact id。
- `docs/api/inventory.generated.md` 由 OpenAPI 生成；本节改动不直接改变 inventory。
