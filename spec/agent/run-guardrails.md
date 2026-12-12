# Agent Run 护栏总览

> 契约状态：`proposed`
> 实现状态：`partial`。预算、无进展检测、停止与 Guidance 已接线；显式规划器尚未落地。
> Profile：`architecture`
> Owner：Agent owner（总览索引；各领域规则由对应 canonical owner 唯一拥有）
> 消费者：Agent、CP、Runtime、Security、UI
> 更新日期：2026-12-12

## 1 范围

本文提供一次 Agent Run 相关护栏的分类、执行层、canonical owner 与停止/接管边界的跨域导航。

领域细则以各 owner SPEC 与当前代码为准：本文不复制 Context、Security、ChatRun 或 Sandbox 的规则正文，不引入策略引擎、状态机或配置面，也不创建新的策略裁决点。

## 2 护栏分类

| 风险 | 执行层 | canonical owner | 当前状态 |
|---|---|---|---|
| 上下文超窗、历史与工具结果增长 | CP Context + Agent consumer | [Agent Context/Tool](./context-tool.md)、[Session 分支上下文隔离](../session/branch-context-isolation.md) | implemented：装配熔断、prune + tombstone、overflow 一次性重试、auto-compaction |
| 单次工具超时与输出过大 | CP policy 下发 + Agent 执行 + Runtime Job | [Agent Context/Tool](./context-tool.md)、[Execution Job](../workspace/execution-job.md)、[Sandbox](../workspace/sandbox-backend.md) | implemented：per-call timeout、bounded result、回传中段省略 |
| Run 循环持续、语义重复、无进展 | Agent Runner；副作用前仍须过授权/审批/幂等 | [Agent execution](./execution.md) | implemented：累计预算三维度、`RUN_BUDGET_EXHAUSTED`、无进展检测与 `RUN_NO_PROGRESS` |
| 取消、失败、partial/ambiguous 与恢复 | CP ChatRun + MCP invocation + Agent stream | [Agent execution](./execution.md)、[ChatRun lifecycle](../session/chat-run-operation.md) | implemented：cancel 全链路、幂等 409、recovery/reconciliation |
| ChatRun 内图状态 checkpoint/恢复 | Agent Runner + CP-owned 存储 | [ChatRun lifecycle](../session/chat-run-operation.md)、[Agent execution](./execution.md) | implemented：CP-owned `BaseCheckpointSaver`、受控续跑、已完成工具调用对账 |
| 授权、能力与人工审批 | CP/Security + Runtime capability | [Authorization](../security/authorization.md)、[Approval](../security/approval.md)、[Capability Boundary](../security/capability-boundary.md) | implemented：每个 MCP 工具调用过 gate |
| 进程资源、隔离与清理 | Runtime backend | [Sandbox](../workspace/sandbox-backend.md)、[Execution Job](../workspace/execution-job.md) | partial：job 运行时限已交付；Docker 后端能力线未完成 |
| 事件、操作审计与敏感信息 | CP owner-domain history + Agent event adapter | [Audit](../security/audit.md)、[Event Stream](../protocol/event-stream.md) | implemented：owner-domain durable history、allowlisted event fields、paired audit projections |
| 人类停止与运行中接管 | UI → CP → Agent cancel | stop 归 [Agent execution](./execution.md)；排队 Follow-up 与 Run Guidance 归 [ChatRun lifecycle](../session/chat-run-operation.md) | implemented：停止、durable Follow-up 队列、Run Guidance、预算耗尽处置 |
| 显式规划器的步数、进度与重规划预算 | 无生产者 | 计划工具目标态 | unimplemented：`taskplan.*` 事件、表与投影为脚手架，无真实生产者与 UI 消费者 |

## 3 不变式

1. Run 限额 MUST NOT 替代授权、审批、沙盒、单次工具超时或 CP 的 ChatRun durable 终态。
2. 达到限额时的停止、失败与接管语义由 [Agent execution](./execution.md) 定义；本文 MUST NOT 预设阈值或新增 wire 状态。
3. 按 `toolCallId` 的事件去重/配对 MUST NOT 被表述为阻止相同语义操作再次执行；两者必须分开陈述。
4. Context 输入窗口预算与 Run 累计模型/工具/时间预算是不同契约，MUST NOT 由同一 owner 条款承载。
5. ChatRun 图状态 checkpoint/恢复、ExecutionJob 进程续跑、进程 Job 挂起/恢复是三种不同语义，MUST 分别表述。
6. 只有产品真实存在显式规划器与持久计划生产者时，计划步数、进度与重规划限制才登记为实现债务。
7. 本文只链接既有 owner 规则；新增跨域策略条款 MUST 在对应 owner SPEC 生效，本文不直接产生裁决效力。

## 4 边界区分

- 上下文窗口预算 ≠ Run 累计预算。
- 单工具等待/输出上限 ≠ 轮数或累计预算。
- `toolCallId` 事件去重 ≠ 语义重复执行防护。
- 累计预算与无进展检测是两条独立触发路径，分别归因 `RUN_BUDGET_EXHAUSTED` 与 `RUN_NO_PROGRESS`。
- Agent 本地 `done` ≠ CP durable 终态；ChatRun 状态恢复 ≠ 图状态恢复。
- 停止 ≠ steering；接管复用发送路径，不等于恢复旧 Run 图状态。

## 5 验证映射

- 护栏矩阵与触发路径：各 owner SPEC 的验证节与 Agent Runner 单测。
- 图状态 checkpoint/续跑：`spec/session/chat-run-operation.md` 与 Agent checkpoint 测试。
- Run Guidance 与 Follow-up：`spec/session/chat-run-operation.md` 的 Run Guidance 节、`spec/agent/execution.md` 的消费节。
- 授权与审批：`spec/security/authorization.md`、`spec/security/approval.md`。
