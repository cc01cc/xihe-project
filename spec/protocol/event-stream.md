# XH 事件流

> 契约状态：`proposed`；实现状态：`partial`；Profile：`protocol`。
> Owner：CP/Runtime/Agent 跨边界 owner。
> 来源：PLAN-0385；PLAN-0408 承接 Session 派生状态事件；PLAN-0660 M5-B 承接用户问答；
> task-1693 承接自动化事件。更新：2026-12-01。
> 消费者：CP、UI、Agent、Runtime

## 1. Chat Session SSE

入口：`GET /api/v1/events?sessionId=`。完整 event payload 以 OpenAPI/代码类型为准，本文冻结生命周期和 ownership：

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

事件 wire schema 不在本文复制；来源和语义冲突必须登记到 PLAN-0385 evidence。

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
6. 事件名集合封闭：用户通道只有 `connected` / `participant_notified` / `user_question` / `announcement_changed` 四个（`spec/session/user-channel.md` §4），内部 `wake_*` 名永不过该通道。

## 5. Automation event stream

自动化事件流不是客户端 SSE 通道，也不替代 Chat SSE、Workspace SSE 或 user channel。

- 事件是权威状态变化后写入的不可变事实；不是命令，不是第二套业务状态。
- 事件写入与权威状态变更必须同事务提交。
- 事件通过 `event_key` 去重；同一事实不得生成第二条事件。
- 消费以 `(subscription_id,event_id)` 生成唯一 delivery；同一 delivery 可重试多次。
- v1 的自动化投递是 at-least-once；不承诺 exactly-once。
- Action 使用稳定 `deliveryId` 作下游幂等键；效果已发生但回执丢失时重试必须复用效果。
- 没有全序承诺；顺序由对象 `revision`、`occurrenceKey` 或 durable 时间字段表达。
- 新订阅不接收早于其启用时间的事件；禁用订阅取消尚未成功的 pending delivery。
- 事件 payload 只放定位与最小事实，不放正文、secret、stdout 或完整 tool arguments。
- 订阅只允许固定事件类型、强类型 filter 与固定 Action；禁止任意脚本、插件、URL 或类名。
- Action 执行前必须按当前权限重新鉴权，不能信任事件发生时的权限快照。
- `advice` 单次最多等待 2 秒、不重试、失败默认 `ask`、不创建 run/job/task。
- `automation` 持久重试，最多 8 次指数退避，失败进 dead-letter。
- automation 链深度上限为 4；同一订阅不得被自己产生的后续事件再次触发。

### 5.1 Event envelope

`eventId`、`eventKey`、`type`、`schemaVersion`、`workspaceId`、`occurredAt`、`recordedAt`、
`sourceKind`、`sourceId`、`actor`、`subject`、`visibility`、`correlationId`、
`causationEventId`、`rootEventId`、`automationDepth`、`payload`。

### 5.2 Event catalog v1

`approval.requested`、`chat.run.terminal`、`job.terminal`、`workspace.file.changed`、
`schedule.due`、`calendar.event.starting_soon`、`workspace_task.completed`。

目录封闭。新增、删除或改名事件必须补新的架构裁定与兼容矩阵。

### 5.3 Action catalog v1

`advise`、`notify_human`、`wake_agent`、`start_agent_run`、`start_workspace_job`。

Action 只能调用领域命令服务；不得直接写领域表，也不得形成第二套执行路径。

task-1708 已落地后三个执行器；actionSpec 是封闭强类型对象：

| Action | actionSpec | 领域入口 |
| --- | --- | --- |
| `advise` | `{}` | approval advice 通道 |
| `notify_human` | `{selector,title,body?}` | `HumanNotificationStore` |
| `wake_agent` | `{participantId}` | `WakeDispatchService.fire` |
| `start_agent_run` | `{sessionId,prompt}` | `SessionWakeupService.wakeup` |
| `start_workspace_job` | `{command,args?,cwd?,timeoutSecs?,scope?}` | `WorkspaceJobStartService` |

执行前按订阅 owner 的当前原子重新鉴权：`wake_agent` 需 `SPAWN_AGENT`；
`start_agent_run` 需 `SPAWN_AGENT` 与会话准入；`start_workspace_job` 需 `EXEC` +
`USE_WORKSPACE_RUNTIME` 与 ResourceGovernor。下游幂等键统一为 `automation:<deliveryId>`。

task-1708 同时提供订阅 HTTP CRUD：`GET/POST /api/v1/workspaces/{workspaceId}/automation/subscriptions`
与 `PATCH/DELETE /api/v1/workspaces/{workspaceId}/automation/subscriptions/{id}`。
写面按 owner 使用 `AUTOMATION_SELF_MANAGE` 或 `AUTOMATION_MANAGE`；`advise` 不进 automation worker。

### 5.4 与命令的边界

- `POST /chat`、`spawn_agent`、job start 与工具调用是命令，保留现有同步或异步入口。
- 主请求路径不得先进入事件队列再等待执行。
- automation worker 调用领域命令服务时携带 `deliveryId` 与 source refs，保留准入、配额与幂等。
- user channel 的 hint 丢失只触发重读；不能把 hint 当 durable 事实源。
- Workspace 文件事件的自动化资格依赖 Runtime 持久 `sourceEventId`；没有身份的事件不得订阅。
