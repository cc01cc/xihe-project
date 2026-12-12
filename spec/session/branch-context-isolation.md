# Session 分支上下文隔离

> 契约状态：`active`
> 实现状态：`implemented`。分支路径、投影读模型、分支创建 API 与 Agent 输入过滤均已落地。
> Profile：`protocol`
> Owner：CP Context 与 Agent Context owners
> 消费者：CP Chat/EventStore/Context、Agent Context、UI Session 分支视图
> 更新日期：2026-12-12

## 1 范围

本规范定义同一 Chat Session 中分支路径对 CP 持久化事件、Context projection 读模型、摘要与压缩、以及 Agent prompt 的可见性。

Session 生命周期见 [`chat-session.md`](chat-session.md)；ChatRun 终态由 CP domain owner 实现；User/Agent principal 与授权见 Security 契约。公开分支 route 以 OpenAPI 为准。

## 2 分支模型

- 每个 Session 恰有一个 root branch，`parent_branch_id IS NULL`。
- 每个非 root branch 只属于一个 Session，其 parent 必须属于同一 Session。
- `session_branches` 保存 branch 身份与 fork 点：

| 列 | 语义 |
|---|---|
| `id` | branch UUID |
| `session_id` | 所属 Session |
| `parent_branch_id` | 父 branch；root 为空 |
| `fork_point_message_id` | anchor Message |
| `fork_point_run_id` | anchor Message 所属 ChatRun |
| `fork_point_sequence` | anchor 的 EventStore sequence |
| `idempotency_key` | 创建幂等键 |
| `request_hash` | 幂等请求哈希 |
| `created_at` | 创建时间 |

- ChatRun 创建时由 CP 固化 `branch_id`；该字段不可变。
- Message、run-scoped ContextEvent 与 ContextProjection 的 branch 归属必须与 Session 一致。

## 3 分支路径与可见性

给定 branch 的 Agent 输入只包含：

- Session/global facts；
- 祖先路径中未被 fork cursor 截断的 facts；
- 当前 branch 的 facts。

以下内容不可见：兄弟 branch，以及 cursor 之后的消息、工具结果、摘要、usage、prune tombstone 与 recovery/circuit 状态。

Branch 只过滤上下文，不授予读取 Session、Workspace、Message、Attachment 或 Run 的权限；CP 仍执行既有 principal、owner 与 Workspace 授权。

Session-wide EventStore sequence 保持唯一事实源；branch path 通过 parent 与 cursor 过滤，不创建 per-branch sequence 或第二套 EventStore。

## 4 Anchor 与分支创建

Anchor 必须是当前 source branch path 上的 User 或 Assistant Message，且属于 terminal ChatRun：

- 未知、跨 Session、兄弟路径、无 Run 的历史内容或 active Run 的 Message 不得作为 anchor。
- User Message 的 cursor 是所属 Run 唯一的 `prompt.admitted` event sequence。
- Assistant Message 的 cursor 是所属 Run 最后一个 correlated ContextEvent sequence。
- CP 在同一事务中校验并保存 Message、Run 与 cursor；缺少可信 cursor 时 fail-closed，不按时间猜测。
- 同一 Session 存在 active ChatRun 时，分支创建返回 `409 BRANCH_LOCK`。
- `Idempotency-Key` 必填；同键同请求返回原 branch，同键不同请求返回 `409 IDEMPOTENCY_KEY_CONFLICT`。

跨 Session fork 由独立 fork 流程处理：source Session 的其他 active Run 不阻止对更早 terminal anchor 的 fork，但 active Run 本身不是合法 anchor；快照不得包含 anchor cursor 之后的事件。

## 5 API

| 方法与路径 | 语义 |
|---|---|
| `GET /api/v1/sessions/{sessionId}/branches` | 列出分支 |
| `POST /api/v1/sessions/{sessionId}/branches` | 创建分支，body `{sourceBranchId, anchorMessageId}` |

创建要求 `Idempotency-Key` 请求头，成功返回 `201` 与 `{branchId, parentBranchId, forkPointMessageId}`。

读取分支要求调用方可读该 Session；创建要求 Session owner。

错误码：

| 错误码 | HTTP | 触发条件 |
|---|---|---|
| `INVALID_REQUEST` | 400 | UUID 形状错误或缺少必填字段 |
| `IDEMPOTENCY_KEY_REQUIRED` | 400 | 缺少 `Idempotency-Key` |
| `SESSION_NOT_FOUND` | 404 | Session 不存在或不可见 |
| `BRANCH_LOCK` | 409 | 存在 active ChatRun |
| `IDEMPOTENCY_KEY_CONFLICT` | 409 | 同键不同请求 |
| `BRANCH_ANCHOR_INVALID` | 409 | anchor 不在 source branch 路径上 |

## 6 EventStore 与投影

- Session/global events 的 `correlation_id` 与 `branch_id` 为空，对该 Session 的所有 branch 可见。
- Run-scoped Agent events 必须携带 canonical `correlation_id=ChatRun.id`；CP 校验 Run 所属 Session 后派生 branchId，请求体不得覆盖 Session、Workspace、principal 或 branch 权威。
- 未知 EventType 在登记分类前不得被默认视为 global。
- 手工 compaction 经 CP 校验 branch 后写 branch-scoped event，不伪造 ChatRun correlation；Run-triggered compaction 从 durable `ChatRun.branch_id` 派生。
- ContextProjection 按 `(session_id, projection_type, branch_id)` 独立缓存与重建；`latestCompaction`、manual/automatic/overflow compaction、preflight、UsageAggregator、recovery-band、circuit 与 prune replay 必须使用同一 branch path。

## 7 Fork seed

- Child `session.forked` seed 是 Session/global root event：`branch_id=NULL`、`correlation_id=NULL`；其持久化 sequence 是 child-local 读模型与 compaction cursor。
- Source branch 与 anchor cursor 只选择 seed 输入，不作为 child cursor。
- Seed 含 anchor 前的规范化 `messages` 与可选 SUM `summary`/`summaryHash`，并分配新的 child-owned `contextEpoch`。
- 不复制 source Run、correlation、usage、runtime 或 audit state。
- Source 读模型与 summary lookup 必须经同一 branch path 且 `sequence <= anchorCursor`；anchor 之后的 compaction 不得进入 child。
- CP `ContextProjectionService` 与 Agent `AgentContext.apply_event("session.forked")` 必须对 seed 产生等价的 messages/SUM。
- Parent L1/env 不复制；child 首次 Chat 前由 `ContextSourceRefreshService` 重新装入 Workspace L1。

## 8 快照与 occurrence

- Snapshot 始终返回该 branch 的完整可见投影；`afterSequence` 只作游标或缓存提示，不得返回孤立后缀。
- Agent 从空态恢复时必须全量 replay。
- 新 prune 以事件 `sequence` 与 `toolCallId` 指定 occurrence；同文本不同事件独立存活。
- 内容 hash 只用于读取历史 tombstone，不作为新 prune 身份。
- 增量读取、空态 replay、Agent 重启与 compaction 后，同一 branch 的可见事件投影必须逐项等价。

## 9 验证映射

- 分支路径与 anchor：`BranchPathService`、`SessionBranchActionService` 及其集成测试。
- 投影与 compaction：`ContextProjectionService`、`AgentContext.apply_event` 测试。
- wire：OpenAPI 的 `/api/v1/sessions/{sessionId}/branches` 路由与 schema。
