# XH Principal、Workspace Scope 与资源归属

> 契约状态：`proposed`；实现状态：`partial`；Profile：`security`；Owner：Security + Workspace；Active PLAN：PLAN-0496（凭据原子接入）；PLAN-0622 的 `CREATE_OWN_AGENT` 原子已整体移除（V147，用户裁定 2026-11-09），创建段只剩 `MANAGE_WORKSPACE_AGENTS`（workspace）与 `CREATE_ACCOUNT`（instance）；PLAN-0474 术语同步已归档；来源：PLAN-0386/DEV-032/PLAN-0407（授权模型条款回写自 PLAN-0407 spec/authorization-and-derivation.md）；更新：2026-11-09。
> PLAN-0680 指针（2026-11-07）：技能绑定写入面打开 workspace 轴且由服务端按授权上下文定档（DDL 已双轴；workspace 轴只授本工作区原子，角色轴维持单轴）。本文件正文条款未改，承接登记见 [principal-workspace-binding.md](../agent/principal-workspace-binding.md)。  
> 消费者：CP authorization/session/MCP、Workspace Agent API、Agent、UI Agent 管理与 Session 选择

## 1. 术语

- `principal`：执行决策的主体，目标类型包括 `human`、`agent`、`service` 和平台触发的 `system`。
- `platform role`：JWT/Spring Security 平台角色，例如 `USER`、`ADMIN`、`INTERNAL_SERVICE`。
- `workspace role`：主体在 Workspace membership 中的角色；不得用裸 `role` 替代。
- `resource owner`：资源归属 `(owner_type, owner_id)`；不等于 workspace role owner。
- `workspace operation lock holder`：当前工作区生命周期操作锁持有者；不等于资源归属或成员角色。旧名 `execution lease holder` 不再用于 Runtime 实现语义。
- `scope`：必须带领域限定，例如 authorization scope、OAuth provider scope、tool resource scope。
- `grant`：主体级权限记录（`grants` 表）；permission 原子为 `{actionClass, resource?}`，`resource` 缺省 `*`，**不含 `effect` 字段——未列出即 deny**（PLAN-0407 spec/authorization-and-derivation.md §2.1/§3.1 [d27]）。
- `ask list`：approval-policy 域的「要问 actionClass 清单」`askActionClasses[]`；ask 是审批流程规定，不是授权资格（PLAN-0407 spec §2 [d19]）。

## 2. 当前模型与目标模型分离

CP 当前仍使用 User JWT 作为 API caller 身份；Agent runtime 已有 stable `AgentPrincipal` 与 Workspace binding（V42），Session/Run 由 CP 根据绑定派生。授权仍是 partial：Agent principal grants、Workspace binding cap 与 Session/spawn ancestor snapshot 必须在 CP 串联求交，Agent 不能从 `user_id` 或 `toolMode` 推导额外能力。本 SPEC 的 proposed 规则不能单独启用未实现路由或授权。

## 3. 规则

- Workspace access **MUST** 经过 CP membership/access check；unknown 和 foreign resource 使用统一安全错误边界。
- Agent-specific scope **MUST** 由 Security/CP 授权后绑定和传播；Agent **MUST NOT** 自行扩大 scope。
- **MCP caller 分流**：CP 按已验证 Authentication 主体选择授权路径，context headers 不改变身份。User Bearer 的 `tools/call` 仅允许 workspace UI 文件工具清单，并验证 Workspace membership + User grant；Agent internal service Bearer 的 `tools/call` 必须带真实 application Session，按 AgentPrincipal grants ∩ Workspace binding cap ∩ Session/spawn ancestor snapshots 授权。User 不能通过 Run/Operation headers 调用 Agent tool 或切换授权路径；`mcp-init` 仅是无 Session UI 请求的审计标签，不是 principal/Session。
- **MCP error correlation**：Problem Details `requestId` 与 response `X-Request-Id` 复用 RequestIdFilter/MDC 当前请求 ID，使 CP audit 与响应可直接关联；不得在 MCP controller error helper 中覆盖为另一 ID。该规则不改变授权判定或错误 status。
- `SPAWN_AGENT` 是创建派生 runtime Session 的独立 actionClass；Workspace toolMode 或 binding 本身不授予 spawn。必须存在显式 Agent principal grant，并与当前 binding cap 和 parent Session/spawn ancestor snapshots 求交；该 action 不进入任何默认 grant 集。grant 通过后才按现有 policy/approval mode 判定，grant 缺失必须先拒绝且不得创建 approval。
- 所有资源归属、成员角色、工作区操作锁持有者和 OAuth/provider scope **MUST** 使用域限定术语。
- 任何 target principal/schema 迁移必须另立 PLAN，完成字段矩阵、round-trip、兼容和回滚证据。
- **三道串联（fail-closed）**：道1 授权 = 一跳查表（`GrantAuthorizationService`：交集后的当前权限集含该 actionClass → 过，不含 → deny，制度拒）；道2 capability = 后端包络能否物理执行，不满足即物理拒且**不触发审批**；道3 approval = 触发源之一为 approval-policy 的 ask list（`askActionClasses[]`）。Gate order **G4** = HardGuard L0 → grant 查表 → approval，**grant deny 不得到达 approval，也不得创建 pending approval**；`userDirectMutation` 只评估已认证 human User 的 grant，Agent tool authorization 不自动并入 `sessions.user_id`（PLAN-0407 spec/authorization-and-derivation.md §2/§4.2 [d16][d18][d19]）。既有 `hasRole` 守卫 v1 保留为安全网，与查表并存且两轨不得互相矛盾 [d18]；role 权限再大不得越过 capability 包络 [d16]。
- **grant 模型**：单主体当前权限集 = 该主体 `default|spawn|direct|template` grant permission atoms 的 **union**（G1；`source` 只作溯源，不形成优先级）；操作授权 = 请求的每个 action/resource atom 在驱动链上**每个**主体 set 中均有匹配（G2，subject union 后 path intersection）。仅工具调用边界重算（I4），评估内不重读，评估异常 = fail-closed 拒绝；空集合、词表外 actionClass、坏 JSON 一律 deny（PLAN-0407 spec §3.1/§4.2 [d27][d10]）。
- **注册默认最小集（I-V）**：公共注册 = 系统基线铸造，新注册 USER 的 `source=default` 权限集 = **USER 最小集（read/write/delete/exec/network，`credential` 不在 USER 默认集）+ 仅本人资源**；仅本人资源由 subject 隔离、workspace 成员隔离与 HardGuard L0 路径校验共同收口，不靠 default atom 写 resource 模式。铸造物权限 ⊆ 铸造者当前权限集，公共注册是唯一例外（PLAN-0407 spec §4.1/§4.2 [d15]；断言 `GrantDefaultBootstrapIntegrationTest`）。
- **human grant 授予面（PLAN-0585）**：`CREATE_ACCOUNT`/`MANAGE_WORKSPACE_AGENTS` 的 human 授予只经 `GET/PATCH /api/v1/principal-grants/{username}`（instance ADMIN only、按 username 精确寻址、差集 `{add, remove}`），写目标 USER 的 `source='direct'` 行（V65 `uq_grants_direct_subject` 单行 merge），**禁止**改 `source='default'` 默认集；`CREATE_ACCOUNT` 的 resource **MUST** 为 `*`（实例级），`MANAGE_WORKSPACE_AGENTS` 的 resource **MUST** 为具体 workspace UUID（禁 `*`），跨 workspace 授予合法但生效仍受目标用户 Workspace membership 门约束；`CREATE_TEMPLATE` 不在该面。审计动作 `principal_grant_added`/`principal_grant_removed`（见 `audit.md`）。
- **`CREATE_OWN_AGENT` 原子（PLAN-0622 增补 → **PLAN-0750 M1 以用户级语义恢复**，V148，2026-11-10）**：恢复为独立 actionClass，登记于词表、标签与 `SUPER_ADMIN`/`ADMIN`/`USER` 三个种子（`AGENT_USER` 不授——该原子同时在 `AGENT_FORBIDDEN_ATOMS` 内，agent 主体永不可持有）。语义 = 普通用户创建**自己的** agent 主体：owner 恒为 actor、不进入任何工作区、不写 `owner_user_id`（归属经绑定关系表达，G2=(b)）。
  - **创建授权（两扇门，PLAN-0750 M1，2026-11-10 用户裁定）**：① **用户级创建** = **无显式 workspace 上下文**（`source=default` 视为无上下文）⇒ 由本原子授权（缺 ⇒ 403），**不再返回 409 `WORKSPACE_CONTEXT_REQUIRED`**；② **工作区档创建** = 显式 workspace 上下文 ⇒ 仍为 `MANAGE_WORKSPACE_AGENTS`（该 ws）；③ `INSTANCE` 档主体仍只由 `CREATE_ACCOUNT`（resource `*`）创建。三者独立、永不别名合并（design 决策 #3/#7）；绑定 = `MANAGE_WORKSPACE_AGENTS` + 具体 workspace UUID；使用（**无额外原子**：成员身份 + 可见性 + grants ∩ binding cap）不变。
  - **作用域与形态**：instance scope、resource `*`、`instanceOnly`、非 capability，只表达「建自己的主体」，**不蕴含**任何工作区或实例管理权；默认集显式列入 `USER`（`ADMIN`/`SUPER_ADMIN` 派生继承）。
  - **命中来源审计**：创建审计的 `detail.authorizationAction` 记录**实际授权原子**（`CREATE_OWN_AGENT` 或 `MANAGE_WORKSPACE_AGENTS`），禁止硬编码 —— 硬编码会把用户级创建记成工作区管理员授权。
  - **历史**：option B（2026-11-09）曾把它从词表/种子/数据面整体移除（V147 删 `role_permissions` 3 行 + 数据面物化行）；PLAN-0750 M1 推翻该移除并重新定义语义（旧 `PERSONAL` 档形状已随 V126 作废，**不复活**）。
  - **不变式**：`PERSONAL` 主体的绑定必须由 `owner_user_id` 本人执行（防 A 把 B 的私有主体带进 Workspace）；违反 → `403`（不泄露存在性）；授权判定仍唯一由 `GrantAuthorizationService` 承担，本原子不引入第二裁决点。
- **policy rules 裁决退役**：退役 = rules 裁决路径（规则求值产 allow/ask/deny 的授权用途）与 `/api/v1/policy/rules` CRUD；**保留** = HardGuard L0（代码内置、任何模式/规则不可覆盖：路径逃逸 / 关键路径删除 / 凭据嗅探）、`policy_rules` 表与 `PolicyRuleService` 的审批复用存储和 `policy_revision` 失效源（含审批存储侧 `ApprovalGrantWriter.RulePlan`）、`/api/v1/policy/domains` 词表与 ToolFace 分类；rules 中的 ask 语义迁入 `askActionClasses[]`，allow/deny 归查表自然取代；permission-rules UI 页退役归 PLAN-0374 T3.4（PLAN-0407 spec §9 [d18][d19][d21]）。行为翻转：原「无规则默认 ASK」→ 无权限集命中 = **拒不弹**，词表外 actionClass 同拒 [d21]。
- **凭据原子与命名空间（PLAN-0496）**：词表含三个 credential 原子 `credential_use`（租约/工具获取）/ `credential_reveal`（明文展示）/ `credential_manage`（登记/替换/删除/绑定）；旧单字 `credential` 已退役（dev 期直接切换：ADMIN 默认集换为三原子 + `credential:*`，USER 默认集不含，ask 默认清单的旧空转条目清除）。credential 原子的 resource **MUST** 为 `credential:<uuid>`（精确）或 `credential:*`（宽授权，默认仅进 ADMIN 类默认集）；裸 `*`、部分通配（如 `credential:ab*`）与异前缀资源在写入/解析边界拒绝。铸造与绑定写入边界的覆盖规则：`credential:*` 覆盖任意 `credential:<id>`、精确 id 相等才覆盖（非凭据原子维持既有精确/`*` 规则不变）；未覆盖的 credential 原子在写入边界**按边界显式报错**（2026-10-13 裁定：铸造 422 列未覆盖 id、绑定 403 `CREDENTIAL_ATOMS_NOT_OWNED_BY_OPERATOR`、角色模板保存 403 且 detail 透传未覆盖项），求交/派生读路径维持静默收窄。求交请求 **MUST** 携带具体 `credential:<uuid>`；`credential:*` 或裸 `*` 请求 fail-fast 拒绝（fail-closed）。绑定（direct grant）写路径：动作授权 `credential_manage@credential:<id>`，仅新增原子受操作者天花板约束，principal grant 与 Workspace cap 同事务同步（全有全无），引用存在性经 0495 `existsForOwner` 校验（悬空拒绝）；绑定**只影响新会话**，既有会话权限快照冻结（0494 #13；断言 `CredentialBindingServiceIntegrationTest`）。授权判定仍唯一由 `GrantAuthorizationService` 内核承担，本计划不建第二裁决点。

## 4. 分级查询（Tier-1 / Tier-2）

- Tier-1 状态元数据：沿 provenance **单向向下** + 同 workspace **免 grant**，返回形状 `{sessionId, runId, state, at}`，**无内容字段**；反向、链外、跨 workspace 与 dangling/cyclic provenance 一律 403。
- Tier-2 内容访问：先适用同一链规则，再经唯一评估内核 `GrantAuthorizationService.allows` 判定；无显式 grant 即 403；workspace 文件内容仍走既有 workspace 文件通道。
- 内部路由 `GET /internal/v1/queries/tier1/status` 与 `GET /internal/v1/queries/tier2/access`（service Bearer）。评估内核唯一，PLAN-0408 消费本 API，不建第二套（PLAN-0407 spec/authorization-and-derivation.md §5 [d2]）。

- **通信作用域与授权作用域分离（PLAN-0646 MVP）**：`conversation_threads.scope_type` 的 `user|agent|workspace` 是**通信寻址**，不是授权 scope；不新增授权原子、不进入 `role_bindings`/`grants`。MVP 只解析 `user`/`agent` 两档（按线/主体归属），`workspace` 档在服务层 fail-closed（`403 THREAD_SCOPE_UNRESOLVED`），能力受众（`workspace:message:receive`）与快照/审计审计面属 V4/V5，延后到全量 thread 语义。

## 5. MVP 主体与组织边界（task-1908）

本节冻结人类、普通 Agent 与守卫 Agent 的主体边界。主体类型和组织位置本身
不授予能力；具体授权仍按本文件与 `authorization.md` 的 grant 判据执行。

### 主体能力矩阵

| 维度 | 人类 | 普通 Agent | 守卫 Agent |
| --- | --- | --- | --- |
| `CLONE` | 人类操作不检查 Agent 自我派生原子 | 新建同主体实例需 `SPAWN_AGENT` 与 `CLONE` | 不接受派生或任务分派 |
| 多用户服务 | 默认以本人身份行动 | 由 `data_partition` 限定服务对象 | 与普通 Agent 相同，不因守卫身份扩权 |
| 问责 | 认证主体与操作审计 | `agent_owner_user_id` 是责任人 | Owner 规则相同，`SYSTEM_PRESET` 只记来源 |
| 组织位置 | 按成员关系加入组织单元 | 显式组织位置，不从层级自动获得权限 | 可在中枢组呈现，不进入汇报链 |
| 可被分派 | 不作为 Agent spawn 目标 | 目标侧允许时可被分派 | 不可被分派，不接团队任务 |
| 代决 | 按本人 grant 与授权上下文行动 | 仅按显式 grant、scope 与审批策略 | 只在模板、grant 与触发条件共同允许时决策 |
| 数据可见性 | 本人数据及逐项授权资源 | 按主体、acting user 或 workspace 分区 | 不因守卫身份读取额外正文 |

人类发起的 Agent 创建、复制或委派使用相应的人类授权原子；
不检查 Agent 自我派生的 `CLONE`。Agent 对其他 Agent 的委派仍按
`SPAWN_AGENT` 与目标授权判定。

Agent 无 target 或 target 等于自身时，新建同主体实例都要求
`SPAWN_AGENT + CLONE`；target 是其他 Agent 时按目标授权判定，不检查
调用者的 `CLONE`。复用已有子会话不消耗 `CLONE`。

`agent_owner_user_id` 表示 Agent 的问责关系，不等同于资源 owner、
Workspace Owner 或自动读取用户数据的权限。目标侧接受委派由独立治理判定；
普通 Agent 的接受状态沿用 task-1889 的 `accepts_delegation`，不引入通用
`assignable` 主体字段。

### 中枢组

`org_units.kind` 的枚举为 `root | central | team`。MVP 的中枢组是组织内
业务总容器，不是系统资产仓库，也不是授权角色。

- 每个实例一棵组织树，含一个 `root` 与一个 `central`；`team` 表示具体业务组。
- 中枢组可显式持有 grant；其 grant 不自动向子 team 继承。
- 组织树只提供可见范围与授权上下文；组成员关系或树深度不自动授予 action。
- 守卫 Agent 可在中枢组出现以便识别，但不属于任何 team 的上级、
  不进入 `reports_to`，也不接受组织任务分派。

该模型承接 task-1909；Owner 与 Workspace Owner 的区别沿用 D-2002。

### 授权与数据边界

组织树回答“哪些组织对象处于本次授权上下文”，不回答“允许执行什么”。
能力只由已认证主体的 grant atom、资源与适用 scope 求值；主体派生链仍逐级
求交。Owner、组织位置、系统预置来源和模板分类均不能代替 grant。

禁止新增 `guard_policy`、`guard_kind` 或通用 `assignable` 主体字段。
守卫分类归 Agent 模板；目标侧接受委派沿 task-1889 的专门治理面；
权限仍由 grant 求值，触发仍由 hooks 与既有生命周期处理。

### 追溯关系

| 冻结事项 | 既有裁定与实现卡 |
| --- | --- |
| 主体矩阵与问责 | D-2002、task-1855、task-1889 |
| 中枢组与组织位置 | D-2002、task-1909 |
| Grant 与组织 scope | `authorization.md`、task-1909 |
| 实例数据边界 | D-1999、D-2000 |
| 用户生命周期与配额 | task-1853 |
| Agent 数据分区 | D-2002、task-1855、task-1910 |
| 模板与守卫分类 | task-1907、task-1914 |
| 三层记忆 | D-2002、task-1910、task-1916 |

D-1999/D-2000 定义实例部署与持久数据边界；D-2002 定义 Agent Owner。
本节不重编号、不替代上述裁定，也不把目标态描述成已完成实现。

## 决策

### communication-scope-is-not-authorization

- 裁定：`conversation_threads.scope_type` 是通信寻址，不是授权 scope。
- 边界：不新增授权原子，不进入 `role_bindings` / `grants`；MVP 只解析 `user` / `agent` 两档。
- 反例：按 thread scope 生成 grant 行，或让它决定 `PolicyRequest` 的资源。
- 被否掉的替代方案：复用 thread scope 表达授权范围——会让通信分组成为第二权限来源。

### scope-columns-retired

- 裁定：`agent_principals.scope` 三档列与 CHECK 已整体删除，不复活。
- 边界：存量 `PERSONAL` 档形状只作历史记录；`agent_owner_user_id` 表达问责，`created_by_user_id` 表达来源，数据分区与可见性按 task-1910 和本文件执行。
- 反例：重新引入 `scope` 列，或按档位名做授权特判。
- 被否掉的替代方案：保留档位列——同一语义会有列与绑定两个出处。
