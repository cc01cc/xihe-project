---
title: DEV-039 - 主体级编排（Principal Orchestration）
category: dev-guide
sidebar_order: 39
lang: zh-Hans
sidebar_group: "开发指南"
status: active
created: 2026-11-27
updated: 2026-12-12
description: 以当前实现说明 XH 的主体级 Agent 编排：ChatRun 是编排单位，含对象与两条边、状态机与汇合、spawn 幂等与预算、授权、取消恢复、LangGraph 分工与验证入口。
tags:
  - agent
  - orchestration
doc_type: reference
---

# DEV-039：主体级编排（Principal Orchestration）

本文只写当前实现。行为以 CP/Agent 源码与 `spec/` 契约为准，验证命令见第 10 节。

## 1. 一句话结论：编排单位是 run

多 Agent 协作的持久单位是 ChatRun，不是图节点。一次用户提交、一次 spawn 或一次排期派发产生一行 run，Session 是 run 的容器与身份作用域。

- `chat_runs` 是执行、计量与终态的单位。
- `sessions.kind` 取 `spawn` 或 `fork`；spawn 子会话带 `spawned_from_session_id`、`spawned_from_run_id` 与 `spawned_at`。
- 每个 run 记录 `agent_principal_id`（可空），标记本次执行的 Agent 主体。
- 所以「多 Agent」表现为 run 之间的父子边与唤醒边，不是一张图里的多个节点。

## 2. 三类对象与两条边

### 2.1 三类对象

| 对象 | 角色 | 关键事实 |
| --- | --- | --- |
| 主体 | 授权主体 | 用户或 agent principal；判据见第 4 节 |
| Session | run 容器与身份作用域 | `kind` 与 `spawned_from_*` 记录溯源 |
| ChatRun | 执行与计量单位 | 状态机与终态写入见第 3 节 |

- 非终态 8 个：`accepted`、`queued`、`running`、`streaming`、`awaiting_approval`、`awaiting_child`、`dispatching`、`cancelling`。
- 仓储层另定义 7 个可持租约状态 `ACTIVE_LEASE_STATUSES`，不含 `cancelling`。

### 2.2 两条边：spawn 边与 wake 边

spawn 边记录「哪个子 run 等哪个父 run 的哪个工具调用」：

- 子 run 写 `waiting_on_run_id` 与 `waiting_tool_call_id`。
- 父 run 写 `awaiting_child_run_id` 与 `awaiting_child_tool_call_id`，作为单子标量锚点，保存第一个子 run。
- 完整子集合在 `chat_run_child_joins`，每个父/子 run 与 `toolCallId` 一行。

wake 边记录「哪个 run 的输出唤醒了这个 run」：

- `chat_runs.parent_run_id` 是 wake 边，只对 `trigger_source` 为 `chain` 或 `judge` 的唤醒 run 写入。
- spawn run 不写 `parent_run_id`；父子事实只在 spawn 边。
- 用户提交与 schedule 唤醒是根 run，`parent_run_id` 为 NULL。

### 2.3 深度与链根

- 深度与链根不落库，每次沿 spawn 边与 wake 边现算。
- `DelegationChainWalker` 的遍历上限是 512 个节点，超过即按链断裂处理。
- 祖先缺失与树断裂都 fail-closed，不按深度 0 根处理。

## 3. 状态机与 `awaiting_child` 汇合

### 3.1 现有状态机

- 终态 5 个：`succeeded`、`partial`、`failed`、`cancelled`、`ambiguous`。
- 终态由 CP 的 `ChatRunTerminalService` 落定，并同步写 `chat_run_history`。
- Agent SSE 的 `done`、晚到的工具结果与 UI 关闭都不能单独改写 durable 终态。
- `awaiting_approval` 是中间状态，不是授权结论；拒绝或过期必须进入明确终态。

### 3.2 `awaiting_child` 与多子汇合

- 建子 run：spawn 事务创建子 run，同时写一条 `chat_run_child_joins`，`state=waiting`。
- 置等待：同一事务把父 run 置为 `awaiting_child`；标量锚点只保留第一个子 run。
- 结算：子 run 终态在同一事务内写 `child_terminal_state`、`child_summary`、`child_error_code` 与 `child_summary_truncated`。
- 唤醒：最后一个子 run 结算后，`claimLastChildWake` 用 CAS 把父 run 从 `awaiting_child` 改回 `queued`，并清空标量锚点。
- 保持：仍有 live child 时父 run 保持 `awaiting_child`。

- `chat_run_child_joins.state` 只有 `waiting` 与 `joined`。
- 摘要在写入时按 4000 个 code point 截断，并标记 `child_summary_truncated`。
- 子 run 终态还会写父 Session 的 inbox 通知，作为协作提示；权威结论是 join 行与 `childResults`。

### 3.3 汇合结果与边界

- `childResults` 每条 7 个字段：`toolCallId`、`childSessionId`、`childRunId`、`state`、`summary`、`errorCode`、`truncated`。
- `state` 只接受 5 个终态；`summary` 上限 4000 code point；一次唤醒最多 32 条。
- 缺失字段、重复 `toolCallId`/`childRunId`、未知 `toolCallId` 或非终态都拒绝。
- 拒绝时父 run 保持 `awaiting_child`，不伪造结果。
- `WakeFanOutService.terminalAwaiters` 是进程内等待，不参与 durable join 判定。

### 3.4 唤醒、续跑与重启

- `RunWakeupService` 在唤醒前用同一校验器检查 `childResults`。
- 唤醒复用同一个父 run：`SpawnJoinDispatch` 从最近安全 checkpoint 以 `resume_pending` 续跑，`childResults` 是旁路输入。
- checkpoint 必须等于当前可见分支头；缺失或过期时拒绝派发，不新建父 run。
- CP 重启后 `ChatRunDispatchRecoveryService` 为已结算但仍在 `queued` 的 spawn 父 run 重建队列项。
- 会话 run 列表投影暴露 `parentRunId`、`waitingOnRunId` 与 `waitingToolCallId`。

## 4. 授权判据在哪一层

### 4.1 原子与资源

- `spawn_agent` 的能力原子是 `SPAWN_AGENT`。
- 层级判据是普通 grant 轴上的资源，形态 `agent-unit:<子树>`，由 `ResourceNamespaces.Matcher.TREE` 判覆盖。
- 显式指定目标时用目标主体的子树；未指定时用调用方自己的子树。
- 自派生（无目标或目标等于调用方）还要求 `CLONE` 面；显式不同目标是委派，只查 `SPAWN_AGENT`。
- 通知类工具（TO/CC、`team_task_*`）不走 spawn 层级门。

### 4.2 求值位置

- 求值在 CP：`AgentSpawnAuthorizationService` 是唯一裁决点。
- Agent 通过 CP 自有的 `spawn_agent` MCP 工具发起；CP 在授权后本地派发，Agent 不自行判定。
- 人工委派面走同一个 gate，但评估调用者的人类 grant 路径。
- 结果可以是 allow、ask 或拒绝；ask 返回 `409 APPROVAL_REQUIRED`，拒绝返回 `403 FORBIDDEN`。
- 目标的 `accepts_delegation=false` 是独立门，拒绝发生在审批弹窗、子会话与子 run 之前。

## 5. 幂等与 fail-closed

### 5.1 spawn 幂等：键是父 run 的工具调用 id

spawn 先校验父 run、父工具调用与子 Session 溯源，再走幂等判重。

- spawn 要求父 run 处于 `ACTIVE_LEASE_STATUSES` 之一，父 Session 为 workspace 模式。
- 父工具调用行必须是 `source=agent`、`run_id=parentRunId`、`tool_name=spawn_agent`。
- 子 Session 的 user/workspace/父溯源必须与父一致。
- spawn 事件键 = 父 run 下 `spawn_agent` 的 canonical `toolCallId`。
- 该键同时作为子 ChatRun 的 `idempotency_key`。
- 唯一索引 `(user_id, idempotency_key) WHERE origin='spawn'` 防并发重复。
- 同事件同 request hash 返回既有 run；不同 hash 冲突。
- replay 还要求既有子 run 的 `waiting_on_run_id` 与 `waiting_tool_call_id` 匹配本次调用，否则按溯源冲突拒绝。

### 5.2 fan-out 预算与 32 条唤醒上限

- fan-out 预算只看树级 `delegation_policy.maxCount`；没有「一 run 一子」的运行时限制。
- 预算来源是根主体的 `delegation_policy`，默认 `maxCount=8`、`maxDepth=3`；`maxCount=0` 表示禁用委派。
- 计数是根树内非终态 spawn 子会话数，在父 Session 与父 run 行锁内求值，两个并发 spawn 不能同时通过。
- 实例层 `agent-config.delegationMaxCountCeiling` 与 `delegationMaxDepthCeiling` 可再收紧，0 表示不额外收紧。
- 单次唤醒的 `childResults` 上限是 32 条；超过时校验失败，父 run 不会被唤醒。

### 5.3 深度与环：现算且 fail-closed

- 委托预算每次现算，遍历节点上限 512，超过按「已耗尽」处理。
- 唤醒链同时算 wake 深度与 spawn 深度，各自对照上限。
- 环检测以主体为键，不按 participant 名。
- 拒绝原因包括 `cycle`、`depth_exceeded`、`ancestor_missing`、`tree_broken`、`delegation_limit_exceeded`、`root_principal_missing` 与 `policy_unreadable`。

### 5.4 会话级并发闸：等人不占执行槽

- `SessionRunConcurrencyGate` 是「一个 Session 允许多少个 ChatRun」的权威判定点，在 Session 行锁内计数。
- 占用 = 执行中 + parked；parked 占虚拟槽，防止排队 resume 被新请求插队。
- 等人工输入的 run 不计入执行槽：`awaiting_approval`、pending user question、live approval。
- `awaiting_child` 不是人工等待，它占一个槽。
- 上限键 `agent-config.maxConcurrentRunsPerSession`，默认 2，范围 1–4；满额返回 `409 CHAT_IN_PROGRESS`。

### 5.5 断点续跑：身份与 checkpoint 校验

- 续跑模式只有 `resume_pending` 与 `append_user_turn`。
- continuation 信封的身份字段：`mode`、`sourceRunId`、`continuationRunId`、`lineageId`、`threadId`、`branchId`。
- continuation 信封的 checkpoint 字段：`checkpointId`、`eventSequence`、`completedToolCallIds`；可选 `childResults`。
- `continuationRunId` 必须等于本次 run id。
- 续跑前校验 `threadId`、`lineageId`、`sourceRunId`、`branchId` 与 CP 准入一致。
- 再校验 checkpoint 的 `checkpointId`、已完成工具调用与事件序号。
- `resume_pending` 不允许再带用户 prompt；`append_user_turn` 必须恰好一条。
- `childResults` 只能出现在 `resume_pending`。

## 6. 取消与恢复

- 级联取消从根 run 出发，只沿 `kind=spawn`。
- 第一层按 `spawned_from_run_id` 找子 Session。
- 之后按 `spawned_from_session_id` 逐层下钻。
- `visited` 集合防重复与自环；fork Session 不是后代，不被带走。
- 每层只取消该 Session 的在飞 run，不删除 Session 或历史 run。
- 有取消传播时记 `spawn_cancel_propagation` 日志，带 Session 数与 run 数。
- 恢复侧 `SessionDerivedStateService` 提供 `activeChildren` 与 `terminalNotices`。
- `terminalNotices` 来自父 Session 的 child-terminal inbox；孤儿指针会跳过，不用 inbox 时间伪造终态。
- `terminalNotices` 是 inbox 指针加 run 终态，不包含子 run 的结论正文。

## 7. 与 LangGraph 的分工

- LangGraph 负责单个 run 内的图执行与工具循环；CP 负责跨 run 的创建、授权、状态与唤醒。
- `useSupervisor` 与 workspace 工具模式同时开启时，buffered supervisor executor 在构建前 fail-closed（`ApprovalExecutorUnsupportedError`）。
- CP 托管 checkpointer 只接受固定节点名：`__input__`、`__start__`、`__end__`、`__interrupt__`、`model`、`tools`、`spawn_barrier.before_model`。
- 多节点图不在白名单内，因此图内多 Agent 当前不可达。

## 8. 不覆盖什么

- 图内多 Agent：受第 7 节约束，当前不可达。
- 跨 Workspace 委派：子会话继承父 run 的 workspace，不跨 Workspace、不跨实例。
- 跨子会话消息：走独立 inter-session 通道，默认 `context_eligible=false`，不改变 run 的等待或结算状态。
- 显式 Deny：本面只描述 allow/ask 侧的授权交集；拒绝语义见 DEV-037。
- 形式化证明：本文给实现事实与可复现读数，不给形式化模型。
- 数据面 IO 强制：run 的 IO 与沙盒边界属于 DEV-031、DEV-017。

## 9. 读者地图

- 契约本体：`spec/session/chat-run-operation.md`。
- 团队任务板与 steer：`spec/session/team-tasks.md`。
- 主体与 Workspace 绑定：`spec/agent/principal-workspace-binding.md`。
- 授权判据：DEV-037《授权模型详解》§5.2「资源族」。
- 会话模型：DEV-017《Session 架构》§1「领域模型」。
- CP 实现：DEV-014《CP 架构》§3.2「ChatRun 终态」。
- 沙盒边界：DEV-031《沙盒后端契约》。

## 10. 验证入口

在 `A03-xihe` 仓库根执行；命令只读。

```text
rg -n "NON_TERMINAL_STATUSES|TERMINAL_STATUSES|ACTIVE_LEASE_STATUSES" packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/chat/repository/ChatRunRepository.java packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/chat/ChatRunCancellationService.java
rg -n "claimLastChildWake|childResultsForParent" packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/chat
rg -n "MAX_RESULTS|MAX_SUMMARY_CODE_POINTS" packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/chat/SpawnJoinChildResult.java
rg -n "agent-unit|Matcher.TREE" packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/policy/ResourceNamespaces.java
rg -n "maxConcurrentRunsPerSession|DEFAULT_MAX_CONCURRENT_RUNS" packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/chat/SessionRunConcurrencyGate.java
rg -n "resume_pending|append_user_turn" packages/agent/src/xihe_agent/api/chat_helpers.py
```

- 状态集合：应命中 8 个非终态与 5 个终态。
- 幂等索引：`rg -n "uq_chat_runs_spawn_event_idempotency" packages/control-plane/src/main/resources/db/migration`。
- join 上限：应命中 `MAX_RESULTS = 32` 与 `MAX_SUMMARY_CODE_POINTS = 4000`。
