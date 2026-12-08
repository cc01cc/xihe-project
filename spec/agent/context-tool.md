# Agent Context 与 Tool 边界

> 契约状态：`proposed`  
> 实现状态：`partial`  
> Profile：`protocol`  
> Owner：CP Context/Projection + Agent Context consumer  
> 消费者：Agent、CP、Runtime、UI  
> 来源：PLAN-0387、PLAN-0381、PLAN-0382、DEV-013、PLAN-0497  
> 更新日期：2026-10-13

## 范围

本文冻结 Agent 对 Context snapshot、source、tool call/result 和 artifact 的消费边界；不冻结 PLAN-0381/0382 尚未接受的完整字段、版本和迁移契约。

## 事实源

| 内容 | canonical owner | Agent 允许的行为 |
|---|---|---|
| Event Store / durable event | CP | 通过既有接口读取，不直接写数据库 |
| Context projection / snapshot | CP | 只读加载 `AgentContext` |
| source/env provenance | Runtime 产生事实，CP 投影 | 只消费最终来源和状态，不自行生成 env 事实 |
| tool call/result pairing | Agent callback + CP MCP invocation | 使用既有 `toolCallId`，不得另造关联键 |
| artifact/output bound | Runtime/CP 既有 output/artifact contract | 只消费 preview/ref/status，遵守 TTL 和访问边界 |

## 规范条款

1. Context snapshot MUST 与 Chat Session/Workspace binding 一致；Agent 不得把另一个 Session 的 snapshot 合入当前 run。
2. Tool call/result MUST 以同一 `toolCallId` 配对；未匹配结果不得被合成为成功调用。
3. 大输出进入模型上下文前 MUST 有界，并显式区分完整、`truncated`、`expired`、`unavailable` 或错误状态；完整内容通过既有 artifact/output ref 按需读取。
4. source/env 失败 MUST 保留失败状态和来源，不得静默用未知旧值覆盖。
5. tool result 中的原始 secret、Bearer、凭据和未脱敏 arguments MUST 不进入模型历史（= durable 可回放面）、
   UI projection 或 audit log；凭据交付类工具按其 SPEC 显式约定处理 durable 占位。
   `acquire_credential` 只返回 run 绑定的 `xhcred_` 变量令牌；明文只在 CP 向 Runtime/MCP
   派发前替换进业务字段。本规则不构成 XH 对明文持久化的全局禁令——需要明文驻留的场景
   （使用、泄漏排查、轮换等）须在对应 SPEC 中显式约定。（2026-10-13，PLAN-0497 wave review B1 裁定）
6. Context、diagnostic、checkpoint 和 approval 是不同域；工具结果可引用它们，但不得把它们合并为一个通用 payload。

## PLAN-0416 已冻结的检索与指令边界

- `instructions` 只接受 CP 解析的授权非空 Agent baseline。缺失、空白或非字符串在租约兑换及 Chat provider dispatch 前以 `BASELINE_UNAUTHORIZED` 拒绝；不读取进程级默认指令。Summary、工具结果、文件和 RAG 文本不得代填 baseline。
- RAG 是每个 Run 的动态数据，使用 API-native 模板的只读字符串槽 `xh.rag_context`，不写入稳定 ContextEpoch，也不追加到 `instructions`。只有渲染前真实的未转义 token 才触发检索；转义 token 和无 token 请求不解析 embedding profile、不签发租约、不查询向量。
- CP 从 authenticated Workspace/owner 解析 0485 profile，在 CP 内签发并兑换 Run-bound lease，再通过 `LlmDispatcher` 直接请求 embedding provider；Agent 不接收 profile/lease、不持有 provider key、不连接 PostgreSQL。
- CP 在 run 启动前完成检索，把已渲染的 `rag_context` 字符串放进 Agent chat 请求；Agent 只消费该字符串，不查询向量库、模型目录或 embedding provider。
- 向量查询在 PostgreSQL 相似度排序和 topK 之前按完整 Workspace、owner、Connection、API Type/version、model、dimension tuple 过滤；不得使用应用层 post-filter 或 legacy 全局 collection 兜底。
- 未启用槽位为 `disabled`，成功零命中为 `empty` 并渲染空字符串。profile 不可用为 `unavailable`，实际 provider/DB 查询失败为 `failed`；后两者在 Chat dispatch 前失败，经既有 Run 事件呈现稳定错误码 `RAG_PROFILE_UNAVAILABLE` 或 `RAG_QUERY_FAILED`。

## 未冻结边界

本文其他领域的状态不因 PLAN-0416 局部契约冻结而整体晋升；tool-call/result durable message shape、artifact TTL 及 Runtime source/env provenance 仍由各领域 canonical owner 管理。

## MVP 记忆归属与生命周期（task-1908）

记忆是 CP 持有的主体数据。旧实现只有以 Agent principal 为键的
`agent_memories`，且只包含 `candidate` / `active`；`task-2005` 通过 V267
切换到 `memories` + `memory_refs`。以下是 `task-2005`–`task-2008` 承接的
MVP 目标契约；在实现与真实 PG 读数落地前，不应宣称三层记忆已实现。

### 三层归属

| 归属 | 唯一身份键 | 数据边界 |
| --- | --- | --- |
| `user` | `user_id` | 用户本人跨 Agent 的个人记忆 |
| `agent` | `principal_id` | Agent 自身记忆 |
| `agent_user` | `principal_id` + `subject_user_id` | Agent 为特定用户维护的记忆 |

`agent_user` 同时属于该用户的数据边界。Agent 只能在认证上下文派生出匹配的
`acting_for_user_id` 后读取或写入；不得由请求体指定用户。`agent_owner_user_id`
允许 Owner 管理 Agent 私有记忆，但不能让其读取用户记忆正文。

每条记忆必须有结构化来源引用 `refs`，包括可验证的资源类型、资源 ID、
相关 Workspace/Session/Run 与定位信息。引用用于来源追踪与权限复核，
不得退化为无法验证的自由文本来源。

### 生命周期与冲突

目标生命周期为 `candidate → active → stale → superseded → invalidated`。
只有有效且经授权的 `active` 记忆可被检索；候选、过期、被取代或失效记忆
不得注入上下文。检索预算、来源 refs 与内容权限必须分别校验。

冲突写入不得静默覆盖或丢弃旧断言。冲突成员通过稳定的冲突组关联；
明确采纳的新断言可取代旧断言，但旧记录和来源仍可审计。来源资源被删除
或权限撤销时，相关记忆转为 stale/invalidated，不再参与注入。

用户可导出和删除其 `user` 与 `agent_user` 记忆。删除使用可审计的生命周期
状态；审计只保留必要元数据，不记录记忆正文。Agent 私有记忆由 Agent
Owner 按主体治理权限管理；用户分区内容仍受用户授权与 break-glass 规则约束。

### 上下文注入边界

记忆引用不等于内容授权。默认上下文只携带满足预算的引用与必要元数据；
读取正文必须再次按记忆归属、来源资源权限和当前 acting user 授权。
任何一层拒绝都必须 fail closed，不得回退到跨用户或跨 Workspace 读取。

三层记忆承接 `task-2005`–`task-2008`，acting-user 解析承接 task-1910，Owner 可见性沿用
D-2002/task-1855；所有记忆仍受 D-1999/D-2000 的实例边界约束。

### 候选抽取与晋升（task-1927）

抽取的合法来源只有三类：显式工具写入、会话摘要、判官结论。三者都只产 `candidate`，
且每条候选必须带结构化 `refs`、`confidence`、`owner_kind` 与 owner 分区键；代操作以
`on_behalf_of_user_id` 记录 Actor 与数据主体不是同一人。

默认不自动晋升。候选转 `active` 只有三条路径：用户显式确认/编辑、管理员批量审核、
以及默认关闭的高置信度低风险规则。低风险规则的开关与阈值是部署配置
（`cp.memory.promotion.*`），不是代码常量；敏感 `memory_kind` 与无 `refs` 的候选永远
不适用该规则。

晋升是「通道改写 + 状态迁移」：V269 禁止 `passive.%` 成为 `active`，所以人工确认与
批量审核写 `origin=ui`，低风险规则写 `origin=cli`，审计行另记具体 `decision`。
拒绝写 `invalidated` 并保留原因，不物理删除；合并把败者置 `superseded` 并指向胜者。

去重与冲突沿用 V269/V281 的 slot 语义：同 owner + 同键 + 同内容为 `NOOP`，
同键不同值为 `UPDATE`（旧行 `superseded`），显式 `conflict` 为 `CONFLICT`
（双方保留在同一 `conflict_group_id`）；不提供自动 `DELETE`。

批量重抽以 `passive.<source>:<sessionId>:<cursor>` 为幂等键，提供只读 dry-run，
异步执行且不进入聊天主路径；失败只落可观测事件，不回写主流程。

## 当前实现差距

- `AgentContext.apply_event()` 与 Python `EventType` literal 均覆盖 `context.prune` 与 `context.env_updated`；CP Event Store 仍接收自由字符串，跨层机器校验 gap 见下一条。
- CP Event Store 接收自由字符串 `eventType`，机器校验与 Agent 类型声明尚未形成闭环。
- 当前 tool/output 真实字段由 Agent adapter、CP MCP invocation/Workspace Job projections 和 Runtime artifact contract 分域拥有。

## 验证映射

- 当前对账：PLAN-0387 `evidence/current-state.md`。
- 未冻结承接：PLAN-0387 `evidence/context-boundary.md`。
- round-trip、artifact TTL 和真实输出边界：PLAN-0381/0382 后续验收；0387 V7 不提前宣称通过。
