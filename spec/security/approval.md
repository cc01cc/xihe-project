# XH 审批契约

> 契约状态：`proposed`；实现状态：`partial`；Profile：`security`；Owner：CP/Security  
> 来源：DEV-014、spec §9（ask 清单补录）  
> 消费者：CP approval gate、Agent approval relay、UI approval modal、Audit  
> 更新：2026-11-22

## 1. 请求身份

Approval request 绑定 `requestId`、`runId`、`sessionId`、`userId`、`workspaceId`、tool、
受限长度的 action/details、可选 arguments hash、origin 和 expiry。
CP **MUST** 在创建或 replay row 前拒绝身份不匹配。

origin 只有 `cp_gate` 与 `agent_relay` 两种。二者不是可互换的审计标签：
审计记录 **MUST** 保留真实来源，不得互相顶替。

## 2. 状态与决策

审批从触发到终态只有一条链路：policy 触发建 pending，派发到 Agent，决策落地为终态。

### 2.1 状态载体

审批状态的事实源是 `approval_requests` 行。
`approval_history` 是 append-only 的状态历史，记录
`requested → dispatching → decided / expired / dispatch_unknown`，由 `ApprovalService` 写入。

approval row、policy summary 与 history **MUST** 在同一审批域事务内提交或一起回滚；
`ApprovalPendingStore` **MUST NOT** 另开隔离事务。

### 2.2 触发源

触发判据只有 approval-policy 的 `askActionClasses[]`：

- actionClass 在册且 `mode=manual`：建 pending，进入审批。
- actionClass 在册且 `mode=auto`：放行并记 `allowed_by`。
- actionClass 不在册：授权（grants 查表）过后直过。

未分类工具 **MUST** 先显式分类，分类前不得直过。

审批不产生拒绝：拒绝来自授权层，审批只决定这次要不要先点头。

### 2.3 状态与复用等级

可挂起或可回放的状态是 `pending`、`dispatching`、`dispatch_unknown`。
终态决策按当前 entity state machine 落地，取值为 approved、rejected、expired。

决策可带复用等级 `once`、`session`、`saved`、`reject_always`；
只有 tool face 与 policy 都允许时才可用：

- `once`：只放行这一次精确操作。
- `session`：**MUST** 同时匹配 arguments hash、mode、policy revision 与 sandbox generation。
- `saved`：在获授权层物化一条持久 allow 规则。
- `reject_always`：在允许的位置物化一条持久 deny 规则。

`saved` / `reject_always` 物化的规则行由审批复用存储写入，并推进 `policy_revision`，
保留失效源。这些规则行**不参与授权裁决**：粘性 allow/deny 不改判后续门禁。
跨会话的长期放行只能来自显式 grant。

## 3. 规则

- Approval 对 expired、unknown、身份不匹配、未分类或 capability 不支持的请求 **MUST** fail-closed。
- `dispatch_unknown` 是可重试的不确定状态，**MUST NOT** 被解释为静默批准。
- 终态 approval row **MUST NOT** 因迟到的 decision 或 event 回退。
- Raw arguments、credentials 和 file content **MUST NOT** 进入 approval payload 或 audit log；只保留受限 details 与 hash。
- Approval 与 authorization、capability policy **MUST** 保持独立 gate；正向决策 **MUST NOT** 覆盖其中任何一层。

### 3.1 批准者判定（proposed）

谁能批准 **MUST** 走授权求值，判据是 `(action:approve, 本次请求的 resource)` 同时命中。

**MUST NOT** 用「是不是会话发起人」「是不是人类账户」这类硬编码分支判定批准权：
它们不进 grants、不可配置、不留审计。审批与授权分离指判定顺序，不是批准者身份可以绕开权限。

批准者可以是人类账户，也可以是持有该原子的 Agent。

四条硬不变式：

- 批准者 **MUST NOT** 是请求方自己，也 **MUST NOT** 在其 spawn 链上（上游或下游都不行）。
- 批准 **MUST** 绑定到具体请求，**MUST NOT** 复用到别的 `(action, resource)`。
- 批准一次性，用过即失效；**MUST NOT** 被「永久记住」而跨会话生效。要长期放行只能显式加一条 grant。
- 批准 **MUST** 有过期时间；超时或拒绝都按拒绝处理（与 §3 fail-closed 一致）。

第三条不变式与 §2 的复用等级不矛盾：`saved` / `reject_always` 物化的规则行不参与授权裁决，
「永久记住」本来就不产生跨会话放行。

实现差距：

- `addressee` 可直接应答，不查 grants。
- 非 `addressee` 且不持有该原子时统一返回 404，与「请求不存在」不可区分。
- 服务端已有 `(action:approve, 请求自身资源)` 求值点，缺口在 `addressee` 旁路。

## 4. 重启后的审批对齐

> 本节是 `proposed` 目标态契约，不代表当前实现已完成。Owner：CP/Security；消费者：CP 恢复/对账服务、Agent approval relay、UI。

CP 启动时对「非终态 run 且存在 pending/dispatching/dispatch_unknown 审批行」的记录逐条对齐，
每条记录 **MUST** 落入且仅落入一态。

### 4.1 三态判据（互斥且穷尽）

| 状态 | 判据 | 用户可见结果 | 允许动作 |
|---|---|---|---|
| `resolved` | CP 有终态决策、Agent 回执一致、身份与 hash 校验通过 | 展示真实决策 | 不重放、不重复 gate、不改写终态行 |
| `orphaned` | run 已终态，或 Agent 明确无 waiter，且探针可达 | 「这次审批不会有结果，请重新发起」 | 提示重新发起；不得自动批准或拒绝 |
| `unrecoverable` | run 已死，或决策缺失、不可验证 | 「这次审批不会有结果，请重新发起」 | 只允许重新发起或显式拒绝；写审计日志 |

完整判据如下。

**`resolved`** 需要三条同时成立：

- CP 侧该 requestId 有终态决策（approved/rejected/expired，含幂等终态回放）。
- Agent 侧回执为 `200/accepted`；`already_decided` 仅在 CP 终态与之一致时可接受。
- runId/sessionId/userId/workspaceId 与审批行一致，且 arguments hash 校验通过。

**`orphaned`**：CP 侧存在审批行或终态决策，但 run 已是终态；
或 Agent `GET /internal/v1/agent/approval/pending` 明确返回 `404/NOT_FOUND`，表示该 requestId 确实无 waiter。

探针本身 **MUST** 可达且查询成功，超时、异常与网关错误都不算。
终态 run 连坐的 pending 行按 `expirePendingForTerminalRun` 收敛为 expired，并记录 history 与日志。

**`unrecoverable`**：run 已死或不可恢复（终态，或租约与状态不一致且无活跃进程），
且 CP 侧缺失决策或决策无法验证（无终态行、arguments 不匹配、身份漂移、expiry 已过）。
Agent 探针给不出确定结论时 **MUST NOT** 降级为 `resolved`。

「假已恢复」的判据：仅有 CP 侧的 `awaiting_approval` 状态或 live approval 行**不足以**判 resolved。
没有 Agent 回执双证据，或 CP 推送失败仅 WARN 后仍 `markDecided`（`ApprovalService.java:539-559` 的 cp_gate 路径），
重启后 **MUST** 判 `orphaned` 或 `unrecoverable`。

以上两种情形 **MUST NOT** 恢复成 `awaiting_approval`，
也 **MUST NOT** 展示「等待审批」或让 UI 认为模型还在等回执。

### 4.2 对齐探测与失败语义

CP 恢复路径 **MUST** 在改 run 状态前调用探针 `GET /internal/v1/agent/approval/pending`
（`ApprovalAgentClient.java:83-93`），核对 requestId 在 Agent 侧是否仍为等待。无此调用即视为缺口。

探针端点自身不可用（路由 404、超时、异常、非 2xx 网关错误）一律映射 `AGENT_UNAVAILABLE`，
**MUST NOT** 据此判 `orphaned`。该请求保持 `unrecoverable` 或延迟到下一轮对账重试，并记录失败原因。

只有探针可达且查询成功、返回中明确给出「该 requestId 不在 Agent pending 集合」，才进入 `orphaned`。

- 具体 requestId 的 `404/APPROVAL_NOT_FOUND`：可作为「Agent 侧无 waiter」的业务事实。
- `409/APPROVAL_DECISION_CONFLICT`、`410/APPROVAL_EXPIRED`：按 CP 侧终态行交叉核验，一致才进入 resolved 或 orphaned。

`ChatRunReconciliationService.java` 在 600s 宽限 + 300s 周期后把卡住的 `awaiting_approval`
收敛为 `ambiguous/CP_RESTARTED`。这是兜底收敛，不是恢复语义。

兜底收敛 **MUST NOT** 替代 4.1 的三态对齐，
也 **MUST NOT** 在宽限期内把不可验证记录展示成真实 `awaiting_approval`。

### 4.3 Hard rules

- **禁止超时自动批准或自动拒绝**：超时、不可达、缺证据都只能落入 `unrecoverable` 或延迟重试，**MUST NOT** 合成决策。
- 重复 gate 与 replay 队列项在行非 `dispatching` 时 **MUST** 为 `skipped`，不重复执行。
- 每次启动对齐 **MUST** 输出读数：检查条数、逐条判定（resolved/orphaned/unrecoverable）、每条原因码。无日志即视为未对齐。
- 用户可见文案固定为「这次审批不会有结果，请重新发起」，**MUST NOT** 伪装成仍在等待。
