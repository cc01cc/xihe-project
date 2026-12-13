---
title: DEV-024 - 身份、认证与授权
description: XH 身份面合并册：模块认证矩阵与凭据清单、交集授权与能力原子、授权词汇、主体编排、Agent 身份与凭据链、审计与失败关闭。
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 24
status: active
created: 2026-10-19
updated: 2026-12-13
doc_type: reference
tags:
  - security
  - identity
  - authorization
---

# DEV-024: 身份、认证与授权

> 读者：需要判断「谁在操作、凭据从哪来、能力在哪一层判定」的开发与审查者。
> 覆盖：认证矩阵 → 交集授权 → 授权词汇 → 主体编排 → Agent 身份 → 审计与失败关闭。
> 契约正文在 `spec/security/authentication.md` 与 `spec/security/authorization.md`；本文只写实现与读法。

## 1. 认证矩阵

认证分三条主线：对外认「谁在操作」，对内认「这个进程能否调用那个进程」，另有只服务密钥轮换的 operator 面。
三者互不通用；混用通常表现为「认证过了但权限全错」。

| # | 链路 | 凭据 | 校验位置 |
|---|---|---|---|
| L1 | 浏览器 → CP 公开 API | 用户 JWT（`Authorization: Bearer`） | `JwtAuthenticationFilter` + `SecurityConfig` |
| L2 | CP → Agent 内部 API | `XIHE_AGENT_API_TOKEN` | Python `api/shared.py` |
| L3 | Agent → CP 内部 API | `XIHE_AGENT_API_TOKEN` | `InternalTokenFilter` |
| L4 | CP → Runtime 内部 API | `XIHE_RUNTIME_INBOUND_TOKEN` | `has_inbound_auth` |
| L5 | Runtime → CP 通道升级 | `XIHE_RUNTIME_SERVICE_TOKEN` | `ChannelHandshakeInterceptor` |
| L6 | Runtime → 上游远程 MCP | 该 server 自己的 OAuth | `packages/runtime/src/remote_mcp/mod.rs` |
| L7 | 用户 → 第三方 OAuth | Authorization Code + PKCE | `OAuthController` / `OAuthTokenBroker` |
| L8 | operator → 密钥轮换面 | `XIHE_OPERATOR_TOKEN` 或管理员 JWT | `CredentialOperatorTokenFilter` |

- L1 与 L2–L5 是两套独立机制；L6、L7 属外部边界，不算平台认证。
- 一把钥匙一个方向：每个进程只读自己方向的键，禁止回退到别的服务 token。
- operator 面收窄：`XIHE_OPERATOR_TOKEN` 只命中 `/internal/v1/credentials/rotation/**`。
- 服务凭据永远不能执行密钥轮换；禁止引入 `XIHE_CP_API_TOKEN` 这类通用 token。
- 任何 token 不得进入普通日志、审计 payload 或文档示例。
- 排障先判断请求落在哪条链路，再决定查 JWT、方向性服务凭据还是 operator 凭据。

### 1.1 工作区上下文

access token 是用户级的，签发侧不写 `workspace_id`；工作区由逐请求上下文决定。

解析顺序：路径中的 workspace 段 → `X-Workspace-Id` → token 自带 claim → 该账号默认工作区。
路径与 header 同时给出且不一致时拒绝；header 存在时绝不回落 claim；平台不自动创建工作区。

每个请求都校验 active 与 membership。角色：`OWNER` 读写加管理，`EDITOR` 读写，`VIEWER` 只读。
`ADMIN` 与 `MEMBER` 按 `EDITOR` 处理，角色到原子档的映射在 `WorkspaceWriteGuard`。

| 失败 | 结果 |
|---|---|
| header 不是 UUID | 400 `INVALID_WORKSPACE_ID` |
| 非成员或已删 | 403 `WORKSPACE_FORBIDDEN` |
| `VIEWER` 写 | 403 `WORKSPACE_READ_ONLY` |

refresh 不重绑既有会话；可选 `X-Workspace-Id` 只决定新 token 回报的 `workspaceId`。

### 1.2 登录限流

`POST /api/v1/auth/login` 按账号与客户端 IP 双维度计数失败，阈值与窗口见 `cp.auth.login.*`。

- 命中阈值返回 429 `AUTH_RATE_LIMITED` 与整数 `Retry-After`，且不执行密码哈希。
- 未知账号与存在账号同形，并执行一次 dummy BCrypt；并发登录另受槽位上限约束。
- `X-Forwarded-For` 默认忽略；仅 `cp.auth.login.trusted-proxies` 命中的来源才解析。
- `/refresh` 豁免；`/register` 按 IP 限流，并默认豁免回环。

### 1.3 MCP 逻辑入口无会话

`/api/v1/mcp` 是逻辑入口，接受用户 JWT（含管理员）与内部服务认证，不签发也不接受 `mcp-session-id`。

- 携带 `mcp-session-id` 一律 403 `MCP_SESSION_INVALID`。
- L4/L5 的 `Authorization` 是 CP↔Runtime 服务认证；L6 的 `mcp-session-id` 是 Runtime 与上游 server 的会话，同名不同义。
- 逻辑入口的应用级 `X-Session-Id` 与协议会话是两件事，前者用于归属核对。

### 1.4 密钥面

- 用户 JWT 由 `XIHE_CP_JWT_SECRET` 签发；prod 拒弱默认值，缺键启动即失败。
- OAuth refresh token、Provider key 与用户级凭据各用独立加密键，互不复用。
- prod 必填项与危险默认清单以 `spec/config-env-target.md` §6 为准。

## 2. 交集授权模型

一次调用能否通过，取决于动作原子 × 资源前缀两轴同时被显式授予，且主体派生链每一级都持有该原子；缺省拒。

- 匹配维度只有两轴：`actionClass` 由工具映射得出，调用方不得声明；`resource` 由工具参数解析。
- 凭证使用必须带具体 uuid；裸 `*` 在凭证类动作上直接拒。
- 主体派生链取自会话叶子加 agent 绑定，不信任请求自带主体；缺环或成环 fail-closed。
- `grant scope` 取 `instance` 或 `workspace:<id>`，只限定候选 grant 集，不参与两轴匹配，请求体也不得携带。

上下文（工作区、组织单元、会话）不是第三轴，只回答「这次请求发生在哪儿」。
它决定取哪一档 grant、能看见哪些数据、链与快照落在哪个容器。

### 2.1 能力原子是入口闸

能力原子只有三个，清单在 `PermissionAtomCatalog.CAPABILITY_ATOM_NAMES`。

- `cap:instance:super` 蕴含 `cap:instance:admin` 与 `cap:workspace:admin`；`cap:instance:admin` 蕴含 `cap:workspace:admin`。
- 蕴含关系在 `AuthzContext` 求值，并按 `cp.capability-cache-ttl-ms` 做短缓存。
- 能力原子只在入口闸读取，不进入 `(actionClass, resource)` 的交集扫描。
- 不可物化：`PresetGrantMaterializer` 遇到能力原子直接跳过，`grants` 表永不含它们。
- `cap:workspace:admin` 是原子，不是资源命名空间；资源串禁止 `workspace:` 前缀。
- 判据禁止角色名特判；新增权限面先定能力原子与默认授予集，再补命中来源审计。

### 2.2 求值链

| 步 | 关卡 | 要点 |
|---:|---|---|
| 1 | 认证与令牌 | 验签、用户行、`token_version` |
| 2 | grant scope 派生 | 从上下文派生，不读请求体 |
| 3 | 能力原子 | 平台与实例闸先判 |
| 4 | 工具面映射 | 工具到 `actionClass` |
| 5 | HardGuard | 路径逃逸、关键路径删除、凭据嗅探 |
| 6 | 两轴交集 | 主体链逐级持有 |
| 7 | 审批门 | 只处理在册动作类 |
| 8 | 执行与记账 | Runtime 或外部 MCP，写 invocation 行 |

- HardGuard 代码内置，任何 mode 或规则都不可覆盖。
- 审批是风险模态不是权限：在册加 manual 弹审批，在册加 auto 放行并记 `allowed_by`，不在册授权通过后直过。
- 工作区层策略规则的判据是工作区所有者，不是第三种 grants 来源。
- 条件（组织树、资源标签、风险上下文）属授权之外的额外限制；引入表达式前先补模型与测试基建。

### 2.3 会话级临时能力令牌

临时令牌把能力封进会话级短期凭据，只缩小候选集，不扩大授权；过期或撤销后必须 fail-closed。
它与 run 租约正交：前者扩权，后者验身（见 §5.2）。

## 3. 授权词汇

对外主名是**授权预设**（grant preset）；`role` 与「角色」不再作对外名称。

### 3.1 四层

| 层 | 求值期是否读 | 权威来源 |
|---|---|---|
| 动作原子 | 读，逐级求交 | `policy/PermissionAtomCatalog.java` |
| 能力原子 | 只读入口闸 | `policy/AuthzContext.java` |
| 授权预设 | 不读 | `policy/SystemGrantPresetCatalog.java` |
| 资源族 | 读，做前缀覆盖 | `policy/ResourceNamespaces.java` |

### 3.2 动作原子与预设

- 原子名是闭集，定义在 `PermissionCatalogData.ACTION_ATOM_NAMES`；新增原子必须显式改目录。
- `scopeClass` 取 `instance` 或 `both`，由 `INSTANCE_ONLY_ATOMS` 派生，不另设类型。
- canonical 名只属契约侧：`action:<动作类>` 与 `cap:<…>`；界面上屏走展示名，未登记原子收敛为「其他权限」。
- 工具面到动作类的映射在 `policy/ToolFaceRegistry.java`；未分类工具落 `UNCLASSIFIED`。
- 预设只把原子物化成 `grants` 行，求值不读预设定义；改预设不改既有 grants，必须重新物化。

| 预设 | 档 | 用途 |
|---|---|---|
| `SUPER_ADMIN` | 实例 | 全部动作原子与能力原子，不可变 |
| `ADMIN` | 实例 | 用户默认集加凭证与实例管理面 |
| `USER` | 实例 | 注册默认集，含自有 Agent 创建 |
| `WS_OWNER` | 工作区 | 工作区管理与编辑面 |
| `WS_EDITOR` | 工作区 | 读写删与会话写 |
| `WS_VIEWER` | 工作区 | 只读加工作区运行时 |
| `AGENT_DELEGATOR` | 工作区 | 仅 `SPAWN_AGENT` 与 `clone`，需显式绑定 |
| `AGENT_USER` | 实例 | Agent 默认基集 |
| `AGENT_READER` | 实例/工作区 | 只读 Agent 档 |
| `AGENT_WORKER` | 实例/工作区 | 读写删 Agent 档 |
| `WS_RUNNER` | 实例/工作区 | 显式 `exec` 档，默认不授予 |
| `ORG_LEADER` | 组织单元 | 组织单元治理三原子，显式绑定 |

- 原子是判据闭集：可枚举、可逐条测试；工具改名不影响原子名。
- 三个机制缺一即退化：写入期 ceiling、资源前缀 matcher、主体链逐级持有。
- 自派生（无目标或目标等于调用方）需同时持 `SPAWN_AGENT` 与 `clone`；委派只查 `SPAWN_AGENT`。
- 人类预设默认不含 `clone`；复用已有子会话不消耗 `clone`，新建同主体子会话才消耗。

### 3.3 资源族

| 形态 | 能进 grants | 用法 |
|---|---|---|
| `fs:<workspaceId>[/<rel>]` | 能 | 路径声明键，展开成 `phys:` 比物理身份 |
| `phys:<绝对路径>` | 永不 | 只在求值期展开，API 提交即 400 |
| `credential:<uuid>` / `credential:*` | 能 | 管理面宽口径 / 使用面具体对象 |
| `skill:<uuid>` / `skill:*` | 能 | 技能面前缀匹配 |
| `mcp:<serverId>` / `mcp:*` | 能 | 通道闸，与对象资源同时求值 |
| `agent-unit:<path>` | 不能 | spawn 目标是否在调用方单元子树内 |
| `agent:<principalId>` | 不能 | 主体治理边界 |

- 未登记前缀出现在 grant 资源里必须 fail-closed。
- `credential:*` 只表示管理面宽口径；使用凭证的判定请求必须带具体 uuid。
- `*` 不覆盖 `mcp:`，否则持有 `write@*` 的 preset 会静默穿过通道闸。
- `fs:` 两侧都展开后比物理身份，绝不回退成字符串比较；同一 `fs:` 换 host root 后仍命中同一条授权。
- `workspace:` 与 `session:` 禁止作资源命名空间；组织树留在 visibility scope，`org:` 不注册。

### 3.4 界面词表

- 成员角色：工作区 `OWNER`/`EDITOR`/`VIEWER`；会话参与者 `MEMBER`/`GUARD`；参与者类型 `HUMAN`/`AGENT`。
- 授权预设回答「能做什么」，权限原子是最小可授予项；两者不混写。
- `isSystem=true` 显示为**默认绑定**，表示平台维护、不可解绑，不是「系统角色」。

## 4. 主体编排

多 Agent 协作的持久单位是 ChatRun，不是图节点。一次用户提交、一次 spawn 或一次排期派发各产生一行 run。
Session 是 run 的容器与身份作用域，所以「多 Agent」表现为 run 之间的父子边与唤醒边。

### 4.1 对象与状态

| 对象 | 关键事实 |
|---|---|
| 主体 | 用户或 agent principal，即授权主体 |
| Session | run 容器；`kind` 取 `spawn`/`fork`，记 `spawned_from_*` |
| ChatRun | 执行、计量与终态单位，记 `agent_principal_id` |

- 非终态 8 个：`accepted`、`queued`、`running`、`streaming`、`awaiting_approval`、`awaiting_child`、`dispatching`、`cancelling`。
- 终态 5 个：`succeeded`、`partial`、`failed`、`cancelled`、`ambiguous`，由 `ChatRunTerminalService` 落定。
- 仓储另定义 7 个可持租约状态 `ACTIVE_LEASE_STATUSES`，不含 `cancelling`。
- SSE 的 `done`、晚到工具结果与 UI 关闭都不能单独改写 durable 终态。
- `awaiting_approval` 是中间状态，不是授权结论；拒绝或过期必须进入明确终态。

### 4.2 spawn 边、wake 边与汇合

- spawn 边：子 run 写 `waiting_on_run_id` 与 `waiting_tool_call_id`；父 run 写标量锚点保存第一个子 run。
- 完整子集合在 `chat_run_child_joins`，每个父/子 run 与 `toolCallId` 一行。
- wake 边 `parent_run_id` 只对 `chain` 与 `judge` 唤醒写入；spawn run 不写它，父子事实只在 spawn 边。
- 最后一个子 run 结算后，`claimLastChildWake` 用 CAS 把父 run 从 `awaiting_child` 改回 `queued`。
- `childResults` 每条 7 字段、每次最多 32 条；摘要按 4000 code point 截断并标记 `truncated`。
- 缺失字段、重复 `toolCallId`/`childRunId`、未知 `toolCallId` 或非终态一律拒绝，父 run 保持 `awaiting_child`。
- 深度与链根不落库，每次沿两条边现算；遍历上限 512，祖先缺失或树断裂按 fail-closed。

### 4.3 授权、幂等与预算

- CP 的 `AgentSpawnAuthorizationService` 是唯一裁决点；Agent 经 CP 自有的 `spawn_agent` MCP 工具发起。
- 层级判据是普通 grant 轴上的 `agent-unit:<子树>`，由 `ResourceNamespaces.Matcher.TREE` 判覆盖。
- 结果三态：allow、ask（409 `APPROVAL_REQUIRED`）、deny（403 `FORBIDDEN`）。
- 目标 `accepts_delegation=false` 是独立门，拒绝发生在审批弹窗、子会话与子 run 之前。
- spawn 幂等键是父 run 下 `spawn_agent` 的 canonical `toolCallId`，同时作子 run 的 `idempotency_key`。
- 唯一索引 `(user_id, idempotency_key) WHERE origin='spawn'` 防并发重复；同事件异 hash 按冲突拒绝。
- fan-out 预算只看树级 `delegation_policy`：默认 `maxCount=8`、`maxDepth=3`，`maxCount=0` 表示禁用委派。
- 实例层 `delegationMaxCountCeiling` 与 `delegationMaxDepthCeiling` 可再收紧，0 表示不额外收紧。
- 环检测以主体为键；拒绝原因含 `cycle`、`depth_exceeded`、`ancestor_missing`、`tree_broken`。

### 4.4 并发闸与边界

- `SessionRunConcurrencyGate` 在 Session 行锁内计数，默认上限 2，配置区间 1–4；满额 409 `CHAT_IN_PROGRESS`。
- 等人工输入的 run 不占执行槽；`awaiting_child` 不是人工等待，它占一个槽。
- CP 托管 checkpointer 只接受固定节点名白名单，多节点图不在内，因此图内多 Agent 当前不可达。
- 子会话继承父 run 的 workspace，不跨 Workspace、不跨实例。

## 5. Agent 身份

目标是「防外部伪造 + 防跨主体冒用」。三条判据同时成立：凭据携带 run/session/workspace 绑定；
声明与凭据不符即拒绝且不覆盖；凭据缺失 fail-closed，不回退实例级 token。

### 5.1 主体模型

主体记录在 `agent_principals`，生命周期状态只有 `disabled_at` 一列；停用可逆，没有物理删除。

| 维度 | 事实 |
|---|---|
| 归属 | `agent_owner_user_id` NOT NULL，且不得等于主体自身 |
| 创建来源 | `created_by_user_id` 只记来源，不授予权限 |
| 来源类型 | `origin` = `USER` / `SYSTEM_PRESET` |
| 数据分区 | `data_partition` = `principal` / `acting_user` / `workspace` |
| 内容可见性 | `content_visibility_policy` 四值，默认 `owner_metadata_only` |
| 委派预算 | `delegation_policy`，NULL 走默认 8 / 3 |
| 目标同意 | `accepts_delegation`，默认 true |

- `agent_owner_user_id` 是唯一问责人，不等于 Workspace Owner，也不等于 creator。
- `data_partition=acting_user` 时，`acting_for_user_id` 只从已验证租约、run 行与 Session owner 派生。
- 绑定 Workspace 走 `workspace_agents`，`permissions_snapshot` 是该 Workspace 的 cap。
- 使用不新增原子；没有 active binding cap 时 Agent 动作 fail-closed。
- `template_snapshot` 在创建时冻结；模板后续修改不回写。

### 5.2 凭据链

- 三把方向性服务凭据见 §1；三者在所有环境必填且互不相同，公开 dev 值在任何环境都拒。
- operator 可选；缺省时 instance admin JWT 仍可进入 rotation 面。
- 每个 run 在 dispatch 时由 CP 签发 `xhlease.v1` 租约，它是 Agent 访问 run-scoped 面的身份。
- 载荷：`jti`、`runId`、`sessionId`、`workspaceId`、`aud=xihe-run-bound`、`ops`、`iat`、`exp`。
- 下发用 `X-Run-Token`；回调用 `x-xh-run-lease`；Bearer 中形似租约的值被拒（401 `RUN_LEASE_MISSING`）。
- DB 只存 SHA-256 摘要、吊销时间与绑定列，不存明文；同一 run 重派发复用同一行。
- 端点白名单在 `RunLeaseEndpointPolicy`；未命中直接 403 `RUN_LEASE_SCOPE_DENIED`。
- CP 校验签名、audience、过期、吊销、run 终态与 Agent disabled；Runtime 另校验 op mask 与 60 秒偏移。
- TTL 默认 24 小时、上限 168 小时；吊销是主控制，过期只是兜底。
- run 终态在同一事务写 `revoked_at`，提交后由 notifier 把 `jti` 复制到 Runtime。
- MCP 代理与工具桥在租约通过后再核对归属，矛盾返回 403 `RUN_CONTEXT_MISMATCH`。
- provider 出网由 CP 代理；Agent 用 per-run provider lease 引用 key，默认 5 分钟、不持久化明文。

### 5.3 生命周期

| 动作 | 事实 |
|---|---|
| 停用 | 写 `disabled_at`、吊销租约、停 participant、提交后取消在飞 run |
| 启用 | 清 `disabled_at`、恢复 participant、写启用审计 |
| 幂等 | 第二次停用返回 false，不改行 |

- 授权五通道：instance super、`AGENT_LIFECYCLE_MANAGE`、`MANAGE_AGENT_PRINCIPALS`、绑定的 `MANAGE_WORKSPACE_AGENTS`、`AGENT_OWNER_STOP`。
- 无权限返回 403 `AGENT_LIFECYCLE_FORBIDDEN`。
- 停用只取消该 Agent 自己的非终态 run，不带走同 Session 其他 Agent 的 run。
- 停用同时取消该主体的 scheduled task、pending trigger delivery 与 calendar reminder。
- 启用不复活已停的 run 或租约；新 run 必须重新签发。
- 停用态是 409 `AGENT_PRINCIPAL_DISABLED`，属状态冲突；403 会被读成权限不足，误导运维。

### 5.4 错误语义

| 面 | 条件 | 结果 |
|---|---|---|
| chat admission | 主体已停用 | 409 `AGENT_PRINCIPAL_DISABLED` |
| chat admission | run 无 principal | 403 `AGENT_PRINCIPAL_MISSING` |
| principal API | 主体不存在 | 404 `AGENT_PRINCIPAL_NOT_FOUND` |
| 租约 | 缺失 / 过期 / 吊销 | 401 `RUN_LEASE_MISSING` / `_EXPIRED` / `_REVOKED` |
| 租约 | audience 错或主体停用 | 401 `RUN_LEASE_INVALID` |
| 租约 | 端点越界或 ops 不足 | 403 `RUN_LEASE_SCOPE_DENIED` |
| 工具桥 | 声明与租约矛盾 | 403 `RUN_CONTEXT_MISMATCH` |

## 6. 审计与失败关闭

### 6.1 按主体审计

- 端点 `GET /api/v1/audit/entries/principals/{principalId}`，带 `from` 与 `to`。
- 列表面 `GET /api/v1/audit/entries` 支持 `principalId` 过滤。
- 需要 `read` 原子；结果只统计调用者自己 `user_id` 名下、可归因到该主体的 activity。
- 无可归因 activity 返回 403 `PRINCIPAL_NOT_VISIBLE`；拒绝探测记 `principal_summary_denied`。
- 行模型 `PrincipalAuditRow` 与 `PrincipalAuditSummary`；这是只读视图，不写审计表也不参与判定。

### 6.2 失败关闭清单

| 触发 | 结果 |
|---|---|
| 未知 `actionClass` 或未登记资源前缀 | 拒 |
| grant 资源出现 `phys:` | 400 |
| 主体链缺环或成环 | 拒 |
| 租约缺失、过期、吊销 | 401 |
| 端点不在白名单或 ops 不足 | 403 |
| 审批拒绝或过期 | 进明确终态 |
| 无 active binding cap | Agent 动作 fail-closed |
| 会话临时令牌过期或撤销 | 拒 |

- 无身份、无 grant scope、未知 resource 一律 fail-closed，不按默认放行。
- 拒绝路径必须留下可查记录，但不写原始 arguments 与 secret。

## 7. 验证与读者地图

在 `A03-xihe` 仓库根执行，命令只读。

```text
rg -n "NON_TERMINAL_STATUSES|ACTIVE_LEASE_STATUSES" packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/chat
rg -n "CAPABILITY_ATOM_NAMES|INSTANCE_ONLY_ATOMS" packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/policy
rg -n "agent-unit|Matcher.TREE" packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/policy/ResourceNamespaces.java
rg -n "MAX_TTL_HOURS|revokeForRun" packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/auth/AgentRunTokenService.java
rg -n "x-xh-run-lease|RUN_LEASE_HEADER" packages/agent/src/xihe_agent/run_lease.py
```

- 状态集合：应命中 8 个非终态与 7 个可持租约状态。
- 租约面：`agent_run_tokens.run_id` 唯一，同一 run 不产生第二行。

| 想了解 | 读 |
|---|---|
| CP 如何查表与落终态 | [DEV-001 §2.2](DEV-001-system-architecture.md) |
| Session 与 ChatRun 领域模型 | [DEV-001 §2.6](DEV-001-system-architecture.md) |
| MCP 逻辑入口与代理 | [DEV-001 §2.5](DEV-001-system-architecture.md) |
| 术语正名与禁用别名 | [DEV-030 §4](DEV-030-documentation-layout-and-frontmatter.md) |
| 主体与 Workspace 绑定契约 | `spec/agent/principal-workspace-binding.md` |
