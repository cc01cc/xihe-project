# Agent Context 与 Tool 边界

> 契约状态：`proposed`  
> 实现状态：`partial`  
> Profile：`protocol`  
> Owner：CP Context/Projection + Agent Context consumer  
> 消费者：Agent、CP、Runtime、UI  
> 来源：DEV-013  
> 更新日期：2026-12-12

## 范围

本文冻结 Agent 对 Context snapshot、source、tool call/result、artifact 与记忆的消费边界。

本文不冻结完整字段、版本与升级契约；这些内容仍由各领域 canonical owner 管理。

## 事实源

| 内容 | canonical owner | Agent 允许的行为 |
|---|---|---|
| Event Store / durable event | CP | 经上下文接口追加，经投影读取，不直连数据库 |
| Context projection / snapshot | CP | 只读加载 `AgentContext` |
| source/env provenance | Runtime 产生事实，CP 投影 | 只消费最终来源与状态 |
| tool call/result pairing | Agent callback + CP MCP invocation | 使用同一 `toolCallId`，不另造关联键 |
| artifact/output bound | 产生 artifact 的层 + CP 投影 | 只消费 preview、ref、status 与截断标记 |
| memory | CP | 只消费注入槽，不写记忆表 |

`context_events` 的事件类型受 CP 的 `EventTypeTaxonomy` 约束：具名类型必须登记，`taskplan.*` 与 `question.*` 按前缀放行。
CP 在写入前校验，未登记类型直接拒绝，不会默认归入 session-global。

事件按作用域分三类：

- session-global 事件：`correlation_id` 与 `branch_id` 为 null。
- Run 级事件：必须带 durable Run 的 `correlation_id`。
- 手动压缩：走显式 branch，`correlation_id` 为 null。

## 规范条款

1. Context snapshot MUST 与 Chat Session/Workspace binding 一致；Agent 不得把另一个 Session 的 snapshot 合入当前 run。
2. Tool call/result MUST 以同一 `toolCallId` 配对；未匹配结果不得被合成为成功调用。
3. 工具结果进入模型上下文前 MUST 有界，并显式区分 `available`、`expired`、`unavailable` 的 artifact 状态、`truncated` 标记与工具终态；完整内容经 artifact ref 按需读取。
4. source/env 失败 MUST 保留失败状态与来源，不得用未知旧值静默覆盖。
5. tool result 中的原始 secret、Bearer 凭据与未脱敏 arguments MUST NOT 进入模型历史、UI projection 或 audit log。
6. `acquire_credential` MUST 只返回 run 绑定的 `xhcred_` 变量令牌；明文只在 CP 向 Runtime/MCP 派发前替换进业务字段。
7. 需要明文驻留的场景（使用、泄漏排查、轮换）MUST 在对应 SPEC 显式约定；本规则不构成对明文持久化的全局禁令。
8. Context、diagnostic、checkpoint 与 approval 是不同域；工具结果可以引用它们，MUST NOT 合并为一个通用 payload。

## 指令基线

- `instructions` 只接受 CP 解析的非空 Agent baseline，不读取进程级默认指令。
- 缺失、空白或非字符串的 baseline 在租约兑换与 Chat provider dispatch 前以 `BASELINE_UNAUTHORIZED` 拒绝。
- Summary、工具结果、文件与 RAG 文本不得代填 baseline。
- 未指定模板创建 Agent 时，CP 写入默认 baseline；正常路径不会以空 baseline 进入 dispatch。

## RAG 检索边界

- RAG 是每个 Run 的动态数据，只使用 API-native 模板的只读字符串槽 `xh.rag_context`。
- `rag_context` 不写入稳定 ContextEpoch，也不追加到 `instructions`。
- 只有渲染前真实的未转义 token 触发检索；转义 token 与无 token 请求不解析 embedding profile、不签发租约、不查询向量。
- CP 从 authenticated Workspace/owner 解析 embedding profile，在 CP 内签发并兑换 run-bound lease，再经 `LlmDispatcher` 请求 embedding provider。
- Agent 不接收 profile 或 lease，不持有 provider key，也不连接 PostgreSQL；它只消费 CP 渲染好的 `rag_context` 字符串。
- 向量查询在 PostgreSQL 相似度排序与 topK 之前完成过滤，维度为：
  - Workspace；
  - connection owner/type/id；
  - provider connection；
  - API type/version；
  - model 与 dimension。
- 检索不使用应用层 post-filter，也不回退到全局 collection。
- 槽位状态只有 `ready` 与 `empty`；零命中渲染空字符串，模板未引用槽位时不产生 context。
- 渲染块带 `version`、`workspace`、`profile`、`matches` 与 untrusted 标记，Agent 据此区分检索与指令。
- profile 不可用与实际查询失败在 Chat dispatch 前分别以 `RAG_PROFILE_UNAVAILABLE` 与 `RAG_QUERY_FAILED` 失败。

## 记忆契约

记忆是 CP 持有的主体数据。`memories` 保存断言，`memory_refs` 保存结构化来源，二者同事务写入。

### 三层归属

| 归属 | 唯一身份键 | 数据边界 |
| --- | --- | --- |
| `user` | `user_id` | 用户本人跨 Agent 的个人记忆 |
| `agent` | `principal_id` | Agent 自身记忆 |
| `agent_user` | `principal_id` + `subject_user_id` | Agent 为特定用户维护的记忆 |

`owner_kind` 与身份列的组合由数据库约束与写规则共同校验：`user` 行只有 `user_id`，`agent` 行只有 `principal_id`，`agent_user` 行同时有 `principal_id` 与 `subject_user_id`。

`agent_user` 同时属于该用户的数据边界。Agent 只能在认证上下文派生出匹配的 `acting_for_user_id` 后读取或写入；用户不得由请求体指定。

Workspace 只是授权上下文，不写入记忆行；结构化 ref 可以携带 `workspace_id`。

HTTP 写面写入 `agent` 分区需要 `MEMORY_WRITE`，或 `MEMORY_WRITE_SELF` 加创建者关系。

Agent Owner 读取 `agent_user` 正文受 `content_visibility_policy` 四档约束；`user` 分区只属于用户本人。

每条记忆必须有 `source_ref`（1–256 字符）。结构化 ref 可选，字段为 `ref_kind`、`ref_id`、可选的 workspace/session/run 坐标、`locator` 与 `excerpt_hash`。

`ref_kind` 取 `message`、`session`、`run`、`file`、`artifact`、`tool`、`event`、`other`。引用用于来源追踪与权限复核，不得退化为自由文本来源。

敏感 `memory_kind` 注入与低风险晋升要求至少一条 ref。

### 生命周期与冲突

- 生命周期状态为 `candidate`、`active`、`stale`、`superseded`、`invalidated`。
- 只有 `active`、未软删、`injectable=true` 且落在 `valid_from`/`valid_to`/`expires_at` 窗口内的记忆可被检索。
- `stale` 由 TTL/decay 到期产生，只作用于未 pinned 行。
- `superseded` 由新断言或合并产生；`invalidated` 由来源失效或人工拒绝产生。
- 写入按 owner 分区与 `content_sha256` 去重；命中只刷新 `updated_at` 并保留原来源。
- 同 slot 不同值按 UPDATE 处理：其他 live 成员转 `superseded`，新行指回被取代行。
- 显式 `conflict` 让同 slot 成员共享 `conflict_group_id` 并保持 live，冲突不静默覆盖。
- 来源资源被删除或权限撤销时，匹配 ref 的记忆转 `invalidated`，不物理删除。
- 写入与晋升路径不提供自动 DELETE。
- 用户删除为软删（`deleted_at`），并清空 ref 的 `locator` 与 `excerpt_hash`。
- 用户可导出与删除自己的 `user` 与 `agent_user` 记忆；导出排除 `candidate` 与 `invalidated`，不含 `locator`、摘录原文、凭据或他人正文。
- `agent` 私有记忆不在用户导出与删除面内。
- `agent_user` 正文读取受 `content_visibility_policy` 四档（含 consent 与 break-glass）约束。

### 上下文注入边界

- `agent` 分区按 `principal_id` 注入。
- `user` 与 `agent_user` 分区需要已验证的 `acting_for_user_id`，且用户未开启 `user-preference.memoryInjectionOptOut`。
- 未提供 acting user 时只注入 `agent` 分区。
- acting user 已 opt-out 时只注入 `agent` 分区，并给出 `user_partition_filtered` 诊断。
- `injectable=false` 的行永不注入；敏感 `memory_kind` 还需至少一条 ref，否则被过滤并记 `sensitive_kind_filtered`。
- 注入按条目上限与 token 上限截断；超限记 `budget_trimmed`，并按原因附 `memory_entry_cap` 或 `memory_token_cap`。
- pinned 行不因 token 预算被丢弃。
- 每条注入行携带截断后的 `content`、`contentTruncated`、`memoryKind`、`tokens` 与 ref 元数据；ref 元数据不含 `locator`、摘录原文或正文。
- 展开 ref 指向的来源必须重新按来源资源权限与当前 acting user 授权，ref 本身不是内容授权。
- 任一层拒绝都必须 fail closed，不得回退到跨用户或跨 Workspace 读取。

### 候选抽取与晋升

- 合法来源只有三类：显式工具写入（`tool`）、会话摘要（`passive.summary`）与判官结论（`passive.judge`）。
- 三类来源都只产 `candidate`。
- 候选必须带 `source_ref`、`confidence`、owner 分区键与结构化 ref；工具抽取至少要求一条 ref。
- `agent_user` 候选的 subject 必须是会话所有者；跨用户抽取在写入前拒绝。
- 默认不自动晋升。
- 候选转 `active` 的路径只有三条：用户确认或编辑、管理员批量审核、默认关闭的高置信度低风险规则。
- 低风险规则由 `cp.memory.promotion.low-risk-enabled` 与 `cp.memory.promotion.minimum-confidence` 控制；敏感 `memory_kind` 与无 ref 的候选永不适用。
- 晋升是通道改写加状态转换：人工确认与批量审核写 `origin=ui`，低风险规则写 `origin=cli`，审计另行记录 `decision`。
- 拒绝把候选置为 `invalidated`，原因写入审计 detail，不物理删除；合并把败者置为 `superseded` 并指向胜者。
- 批量重抽以 `passive.<source>:<sessionId>:<cursor>` 为幂等键，并支持只读 dry-run。
- 异步抽取不进入聊天主路径；失败只落 `agent_memory_extraction` 可观测事件。

## 未冻结边界

本文只冻结上述消费边界。以下内容仍由各领域 canonical owner 管理：

- tool call/result 的 durable message shape；
- artifact 的存储位置与生命周期；
- Runtime source/env provenance 的字段。

## 当前实现差距

- 跨层 artifact 生命周期与 TTL 尚未冻结：CP 投影只透传 `artifact_ref`、`size_bytes`、`error_code`、`truncated` 等白名单字段，`expired` 与 `unavailable` 由产生方判定。
- 用户记忆注入的 opt-out 只有 `user-preference.memoryInjectionOptOut` 配置键，没有用户侧写入路由。

## 验证映射

| 契约面 | 验证入口 |
|---|---|
| 事件写入与类型校验 | `ContextController`、`EventTypeTaxonomy` |
| 工具结果 durable 白名单 | `ContextEventPayloadSafety` |
| 指令基线拒绝 | `packages/agent/src/xihe_agent/api/chat.py` 的 `BASELINE_UNAUTHORIZED` 分支 |
| RAG 检索与渲染 | `ChatRunRagContextService`、`RagDataService` |
| 记忆写入与晋升 | `MemoryWriteService`、`AgentMemoryPromotionService` |
| 记忆注入与隐私门 | `AgentMemoryInjectionService`、`MemoryInjectionPrivacyService` |
| 记忆导出与删除 | `MemoryExportService` |
| HTTP 契约 | `spec/protocol/http/src/paths/agent.yaml`、`src/schemas/agent.yaml` |
