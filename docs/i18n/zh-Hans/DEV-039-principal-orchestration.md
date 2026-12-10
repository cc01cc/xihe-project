---
title: DEV-039 - 主体级编排（Principal Orchestration）
category: dev-guide
sidebar_order: 39
lang: zh-Hans
sidebar_group: "开发指南"
status: active
created: 2026-11-27
updated: 2026-12-11
description: 以当前实现说明 XH 的主体级 Agent 编排：编排单位是 ChatRun 而非图节点；含三类对象与两条边、awaiting_child 汇合边界、授权层、幂等与取消恢复、LangGraph 分工与不覆盖范围。
tags:
  - agent
  - orchestration
doc_type: reference
---

# DEV-039：主体级编排（Principal Orchestration）

> 本文只写**当前实现**。每条断言标证据等级：`[源码]` 给 `文件:行`，`[实测]` 给命令与读数，
> `[文档]` 给契约或设计文档出处。找不到实现依据的能力一律写「未实现」，不写目标态。

## 1. 一句话结论：编排单位是 run

- `[源码]` 编排与授权的持久单位是 ChatRun，一次用户提交或一次 spawn 产生一行；Session 是 run 的容器
  （`packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/entity/ChatRun.java:151`）。
- `[源码]` Session 上承载 spawn 关系的字段是 `kind='spawn'`、`spawned_from_session_id`、`spawned_from_run_id`
  （`packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/entity/Session.java:21`、
  `packages/control-plane/src/main/resources/db/migration/V37__session_provenance.sql:8`）。
- `[文档]` 所以「多 Agent」在 XH 里表现为**多个 run 的父子边与唤醒边**，不是一张图里的多个节点（见第 7 节）。

## 2. 三类对象与两条边

### 2.1 三类对象

| 对象 | 角色 | 关键事实 |
| --- | --- | --- |
| 主体（principal） | 授权主体，可以是用户或 agent principal | 授权判据挂在主体与资源上，见第 4 节 |
| Session | run 的容器与身份作用域 | 承载 `kind`/`spawned_from_*` 溯源（`Session.java:21`） |
| ChatRun | 执行与计量的最小单位 | 状态机与终态所有权见第 3 节 |

- `[源码]` ChatRun 的活跃状态集合由仓储层固定为 7 个：
  `accepted` / `queued` / `running` / `streaming` / `awaiting_approval` / `awaiting_child` / `dispatching`
  （`packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/repository/ChatRunRepository.java:40`）。
- `[源码]` 取消面把同一集合再加 `cancelling`，合计 8 个非终态
  （`packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/chat/ChatRunCancellationService.java:52-53`）。

### 2.2 两条边：spawn 边与 wake 边

- `[源码]` spawn 边是子 run 的 `waiting_on_run_id` 与 `waiting_tool_call_id`，
  父 run 侧由 V191 的 `awaiting_child_run_id` 与 `awaiting_child_tool_call_id` 做镜像；
  写入点在子 run 创建时，读取点见
  `packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/chat/ChatRunReadService.java:251`。
- `[源码]` wake 边是 `chat_runs.parent_run_id`，由 V105 引入；该迁移的注释明确写了
  「spawn 边仍只用 `waiting_on_run_id`，同一条事实不写两列」
  （`packages/control-plane/src/main/resources/db/migration/V105__chat_run_parent_run.sql:3-7`）。
- `[源码]` 深度与链根都不落库：V105 注释写明「不设 depth / chain-root 列，两种读法每次沿边现算」
  （`packages/control-plane/src/main/resources/db/migration/V105__chat_run_parent_run.sql:17-18`）。

## 3. 状态机与 `awaiting_child` 汇合

### 3.1 现有状态机

- `[源码]` 终态集合是 `succeeded` / `partial` / `failed` / `cancelled` / `ambiguous`
  （`packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/chat/ChatRunTerminalService.java:688`）。
- `[源码]` 非终态集合见 2.1，共 7 个（含 `cancelling`）
  （`packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/chat/ChatRunCancellationService.java:52-53`）。
- `[源码]` 终态写入集中在 `ChatRunTerminalService`：子 run 的终态通知在同一事务内落 inbox
  （`packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/chat/ChatRunTerminalService.java:571-576`）。

### 3.2 `awaiting_child` 与多子汇合已实现

- `[源码]` durable 投影是 `chat_run_child_joins`：每对父/子 run 与 toolCallId 一行；
  V191 的 `awaiting_child_run_id` / `awaiting_child_tool_call_id` 只保留为单子兼容列。
- `[源码]` spawn 创建子 run 的同一事务写 join 行并把父 run 置为 `awaiting_child`
  （`SpawnSubmissionCoordinator` + `SpawnChildJoinProjection.register`）。
- `[源码]` V3 给 join 行增加 `child_summary`、`child_error_code`、`child_terminal_state` 与
  `child_summary_truncated`；子 run 终态在同一事务内写摘要。
- `[源码]` 最后一个子 run 终态后，`claimLastChildWake` 以 CAS 把父 run 从 `awaiting_child`
  改回 `queued`，清空兼容列；仍有 live child 时父 run 保持等待。
- `[源码]` `RunWakeupService` 读取 `childResultsForParent`，校验七字段、最多 32 条、
  summary 最多 4000 个 code point；格式不合法时保持 `awaiting_child`，不伪造结果。
- `[源码]` `SpawnJoinDispatch` 用同一个 `parentRunId` 和最近安全 checkpoint 续跑，
  `childResults` 作为旁路输入；不会新建一个父 run。
- `[源码]` 进程重启时 `ChatRunDispatchRecoveryService` 重建 queued spawn join；
  `CP_RESTARTED` 不会埋葬已排队的父 run。
- `[源码]` `SessionRunSummary.parentRunId` 把嵌套 run 暴露给读面。

### 3.3 汇合结果与剩余边界

- `[源码]` `childResults` 的七字段是 `toolCallId`、`childSessionId`、`childRunId`、`state`、
  `summary`、`errorCode`、`truncated`；`state` 只接受五个终态。
- `[源码]` 子 run 终态通知仍写父 Session 的 inbox，作为协作提示；权威结论走 join 行与
  `childResults`，父侧不再需要自行再读子 run。
- `[源码]` `WakeFanOutService` 的通用 `terminalAwaiters` 仍是进程内等待，不与 durable join 混用。
- `[文档]` 剩余边界是「一 run 一子」的运行时去重和单个图内多 Agent；见附录 A2/A3。

## 4. 授权判据在哪一层

- `[源码]` 能力原子在 CP 侧定义与求值：`PermissionAtomCatalog` 维护动作原子清单，
  其中 `ACTION_SPAWN_AGENT` 是其中一个原子
  （`packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/policy/PermissionAtomCatalog.java:160`）。
- `[源码]` spawn 的层级判据不是一个独立的后代检查，而是**普通 grant 轴上的资源**：
  资源形态是 `agent-unit:<子树>`，由 `ResourceNamespaces.Matcher#TREE` 判覆盖
  （`packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/chat/AgentSpawnAuthorizationService.java:156-192`）。
- `[源码]` 显式指定目标时，用目标主体的子树作为资源；未指定时用调用方自己的子树
  （`AgentSpawnAuthorizationService.java:167-192`）。
- `[源码]` 通知类工具（TO/CC、`team_task_*`）不走这条 spawn 层级门
  （`AgentSpawnAuthorizationService.java:160-162`）。
- `[文档]` 判据正文与九步求值链在 DEV-037；委派层级见其 §5.6。
- `[源码]` 求值发生在 CP 的提交路径上，Agent 侧不自行判定 spawn 是否被允许
  （`packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/chat/ChatSubmissionService.java:620`）。

## 5. 幂等与 fail-closed

### 5.1 spawn 幂等：键是父 run 的工具调用 id

- `[文档]` 契约：spawn 事件键 = 父 run 下 `spawn_agent` 的 canonical `toolCallId`，
  并作为子 ChatRun 的 `idempotency_key`；同事件同 request hash 返回既有 run，不同 hash 冲突
  （`spec/session/chat-run-operation.md:33`）。
- `[源码]` 并发防重由唯一索引兜住：`(user_id, idempotency_key) WHERE origin='spawn'`
  （`packages/control-plane/src/main/resources/db/migration/V39__chat_run_origin.sql:15-17`）。
- `[文档]` spawn 时必须校验父 run、父 MCP 调用行与子 Session 的 user/workspace/父溯源一致
  （`spec/session/chat-run-operation.md:34`）。

### 5.2 运行时去重未实现

- `[源码]` 「一 run 至多一次 spawn」目前只是**评估期断言**：评估器的
  `delegation_budget_no_retry` 用 `at_most` 观察该工具调用次数
  （`packages/agent/src/xihe_agent/evaluation/evaluator.py:88-91`）。
- `[实测]` CP 主源码里没有对应的运行时拦截：

  ```text
  rg -n 'SPAWN_ALREADY|already spawned' packages/control-plane/src --glob '*.java'
  ⇒ exit 1，0 行命中
  ```

- `[源码]` 因此运行时允许同一 run 发起多次 spawn；去重只发生在幂等键相同的重放上（5.1）
  （`packages/control-plane/src/main/resources/db/migration/V39__chat_run_origin.sql:15-17`）。

### 5.3 深度与环：现算且 fail-closed

- `[源码]` 委托预算是每次现算，遍历节点数有上限，超过即按「已耗尽」处理（fail-closed）
  （`packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/chat/DelegationBudgetService.java:63`、
  `DelegationBudgetService.java:174`）。
- `[源码]` 唤醒链同时计算 wake 深度与 spawn 深度，两者各自对照上限，均 fail-closed；
  环检测以主体为键（`packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/chat/WakeChainService.java:40`、
  `WakeChainService.java:194`）。
- `[文档]` 祖先缺失按 fail-closed 判，不靠 DB 外键
  （`spec/session/chat-run-operation.md:34`）。

### 5.4 会话级并发闸：等人不占执行槽

- `[源码]` `SessionRunConcurrencyGate` 是「一个 Session 允许多少个 ChatRun」的权威判定点，
  在持有 Session 行锁的同一事务内计数
  （`packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/chat/SessionRunConcurrencyGate.java:20-28`）。
- `[源码]` 等人工输入的 run 不计入执行槽；准入条件是「执行中 + 排队 < 上限」
  （`SessionRunConcurrencyGate.java:30-39`）。
- `[源码]` 上限键是 `agent-runtime.maxConcurrentRunsPerSession`，默认 2，范围 1–4
  （`SessionRunConcurrencyGate.java:41-46`）。

### 5.5 断点续跑：三重一致性校验

- `[源码]` 续跑模式只有两种：`resume_pending` 与 `append_user_turn`
  （`packages/agent/src/xihe_agent/agent_runner/langgraph_runner.py:267`）。
- `[源码]` 续跑前校验 `threadId`、`lineageId`、`sourceRunId`、`branchId` 与 CP 准入一致，
  不一致直接 `RuntimeError`
  （`langgraph_runner.py:274-281`）。
- `[源码]` 再校验 checkpoint 的 `checkpointId`、已完成工具调用与事件序号
  （`langgraph_runner.py:282-286`）。
- `[源码]` `resume_pending` 不允许再带用户 prompt；`append_user_turn` 必须恰好一条
  （`langgraph_runner.py:287-290`）。

## 6. 取消与恢复

- `[源码]` 级联取消从根 run 出发，按 `spawned_from_run_id` 找第一层子 Session，
  再按 `spawned_from_session_id` 逐层下钻；`visited` 集合防重复与自环
  （`packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/chat/ChatRunCancellationService.java:262-278`）。
- `[源码]` 每层只取消该 Session 的在飞 run，不删除 Session 或历史 run
  （`ChatRunCancellationService.java:275-277`）。
- `[源码]` 有取消发生时记录 `spawn_cancel_propagation` 日志，带 Session 数与 run 数
  （`ChatRunCancellationService.java:279-281`）。
- `[源码]` 恢复侧的派生投影由 `SessionDerivedStateService` 提供，包含 `activeChildren`
  与 `terminalNotices` 两个列表
  （`packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/service/SessionDerivedStateService.java:60`、
  `SessionDerivedStateService.java:74-90`）。
- `[源码]` `terminalNotices` 的条目来自 inbox payload，字段与 3.3 相同，因此也不含结论正文
  （`SessionDerivedStateService.java:86`）。

## 7. 与 LangGraph 的分工

- `[文档]` 分工是：LangGraph 负责**单个 run 内**的图执行与工具循环；CP 负责**跨 run** 的创建、
  授权、状态与唤醒。
- `[源码]` 监督者图与 workspace 工具模式当前互斥：两者同时开启会抛
  `ApprovalExecutorUnsupportedError`
  （`packages/agent/src/xihe_agent/api/chat.py:582-583`）。
- `[源码]` CP 托管的 checkpointer 只接受固定节点名集合：
  `__input__` / `__start__` / `__end__` / `__interrupt__` / `model` / `tools`
  （`packages/agent/src/xihe_agent/agent_runner/checkpoint_saver.py:84`）。
- `[源码]` 结论：多节点图无法挂上这套 CP 托管 checkpointer，图内多 Agent 当前不可达（附录 A3）
  （`packages/agent/src/xihe_agent/agent_runner/checkpoint_saver.py:84`）。

## 8. 不覆盖什么

- **跨 run 汇合**：多子持久等待、结论摘要与同一父 run 续跑已实现；超过 32 个子结果或超过
  4000 code point 的摘要按契约截断/拒绝（3.2、3.3）。
- **图内多 agent**：受第 7 节两条源码约束，当前不可达（附录 A3）。
- **显式 Deny**：本面只描述 allow 侧的交集授权；拒绝语义以 DEV-037 为准。
- **形式化证明**：本文给实现事实与机械可查的读数，不给形式化模型或证明。
- **数据面 IO 强制**：run 的 IO 与沙盒边界属于沙盒与存储契约（DEV-031、DEV-017），不在本面。

## 9. 读者地图

- 契约本体：`spec/session/chat-run-operation.md`（三类对象、关联与幂等、状态与终态所有权、恢复）。
- 授权判据：DEV-037《授权模型详解》§5.6「委派层级：`action:spawn × agent-unit:<子树>`」。
- 会话模型：DEV-017《会话架构》§1「Session 领域模型」。
- CP 实现：DEV-014《控制平面架构》§6「ChatRun 与错误终态」。
- 沙盒边界：DEV-031《沙盒后端契约》。

## 附录 A：缺口清单（不裁决优先级）

- **A1** 汇合剩余项：已由 `chat_run_child_joins` + `childResults` 关闭；后续只跟踪摘要
  截断与 32 条上限的运维读数。
- **A2** spawn 运行时去重：把「一 run 一子」从评估断言升级为运行时约束。
- **A3** 图内多 agent：先定多节点图 checkpoint 语义，再谈接线。
- **A4** 文档总纲（本文）。
- **A5** 决策链 explain。
- **A6** 三源快照同步。
- **A7** 撤权延迟。
- **A8** 原子覆盖：能力原子与工具面入口的覆盖差。

## 附录 B：复现读数

```text
rg -n 'awaiting_child|AWAITING_CHILD' packages/control-plane/src --glob '*.java'
⇒ 非空命中（V191、spawn 写点、RunWakeupService、恢复扫描）

rg -n 'SPAWN_ALREADY|already spawned' packages/control-plane/src --glob '*.java'
⇒ exit 1，0 行命中（运行时无 spawn 去重拦截）

rg -c 'NON_TERMINAL_STATUSES' packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/chat/ChatRunCancellationService.java
⇒ 3（定义 + 两处引用）
```
