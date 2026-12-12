# XH Principal、Workspace Scope 与资源归属

> 契约状态：`proposed`；实现状态：`partial`；Profile：`security`；Owner：Security + Workspace  
> 来源：本仓授权模型、Agent 绑定与术语规范（DEV-032）；更新日期：2026-11-09  
> 消费者：CP authorization/session/MCP、Workspace Agent API、Agent、UI Agent 管理与 Session 选择

## 1. 术语

相关规范：授权模型见 [`authorization.md`](authorization.md)，绑定面见
[`principal-workspace-binding.md`](../agent/principal-workspace-binding.md)。

- `principal`：执行决策的主体，目标类型包括 `human`、`agent`、`service` 和平台触发的 `system`。
- `platform role`：JWT/Spring Security 平台角色，例如 `USER`、`ADMIN`、`INTERNAL_SERVICE`。
- `workspace role`：主体在 Workspace membership 中的角色；不得用裸 `role` 替代。
- `resource owner`：资源归属 `(owner_type, owner_id)`；不等于 workspace role owner。
- `workspace operation lock holder`：当前工作区生命周期操作锁持有者；不等于资源归属或成员角色。
- `scope`：必须带领域限定，例如 authorization scope、OAuth provider scope、tool resource scope。
- `grant`：主体级权限记录（`grants` 表）；permission 原子为 `{actionClass, resource?}`，`resource` 缺省 `*`，
  **不含 `effect` 字段——未列出即 deny**。
- `ask list`：approval-policy 域的「要问 actionClass 清单」`askActionClasses[]`；ask 是审批流程规定，不是授权资格。
- `agent_principals.scope` 列不存在；该表 **MUST NOT** 出现三档 `scope` 值；问责由 `agent_owner_user_id` 表达，创建来源由
  `created_by_user_id` 表达。

## 2. 当前模型与目标模型分离

CP 当前仍使用 User JWT 作为 API caller 身份。Agent runtime 已有 stable `AgentPrincipal` 与 Workspace binding，
Session / Run 由 CP 根据绑定派生。

授权仍为 partial：Agent principal grants、Workspace binding cap 与 Session / spawn ancestor snapshot 必须在 CP 串联求交。
Agent 不能从 `user_id` 或 `toolMode` 推导额外能力。

本 SPEC 的 proposed 规则不能单独启用未实现路由或授权。

## 3. 规则

### 3.1 访问与主体边界

- Workspace access **MUST** 经过 CP membership / access check；unknown 和 foreign resource 使用统一安全错误边界。
- Agent-specific scope **MUST** 由 Security/CP 授权后绑定和传播；Agent **MUST NOT** 自行扩大 scope。
- 所有资源归属、成员角色、工作区操作锁持有者与 OAuth/provider scope **MUST** 使用域限定术语。
- target principal 或 schema 的结构变更 **MUST** 另立变更提案，附字段矩阵、round-trip、兼容与回滚证据。

### 3.2 MCP 调用与错误关联

**caller 分流**：CP 按已验证 Authentication 主体选择授权路径，context headers 不改变身份。

- User Bearer 的 `tools/call` 仅允许 workspace UI 文件工具清单，并验证 Workspace membership + User grant。
- Agent internal service Bearer 的 `tools/call` 必须带真实 application Session，按 AgentPrincipal grants ∩ Workspace
  binding cap ∩ Session/spawn ancestor snapshots 授权。
- User 不能通过 Run/Operation headers 调用 Agent tool 或切换授权路径；`mcp-init` 仅是无 Session UI 请求的审计标签，
  不是 principal/Session。

**error correlation**：Problem Details `requestId` 与 response `X-Request-Id` 复用 RequestIdFilter/MDC 当前请求 ID，
使 CP audit 与响应可直接关联；不得在 MCP controller error helper 中覆盖为另一 ID。该规则不改变授权判定或错误 status。

### 3.3 派生与三道串联

`SPAWN_AGENT` 是创建派生 runtime Session 的独立 actionClass；Workspace toolMode 或 binding 本身不授予 spawn。

- 必须存在显式 Agent principal grant，并与当前 binding cap 和 parent Session/spawn ancestor snapshots 求交。
- 该 action 不进入任何默认 grant 集。
- grant 通过后才按现有 policy/approval mode 判定；grant 缺失必须先拒绝，且不得创建 approval。

**三道串联（fail-closed）**：

- 道 1 授权：一跳查表（`GrantAuthorizationService`）；交集后的当前权限集含该 actionClass → 过，不含 → deny，属制度拒。
- 道 2 capability：后端包络能否物理执行；不满足即物理拒，且**不触发审批**。
- 道 3 approval：触发源之一为 approval-policy 的 ask list（`askActionClasses[]`）。

门序固定为 HardGuard L0 → grant 查表 → approval。**grant deny 不得到达 approval，也不得创建 pending approval**。

`userDirectMutation` 只评估已认证 human User 的 grant，Agent tool authorization 不自动并入 `sessions.user_id`。
既有 `hasRole` 守卫保留为安全网，与查表并存且两轨不得互相矛盾；role 权限再大不得越过 capability 包络。

### 3.4 grant 模型与默认最小集

**单主体权限集** = 该主体 `default|spawn|direct|template` grant permission atoms 的 **union**；`source` 只作溯源，
不形成优先级。

**操作授权** = 请求的每个 action/resource atom 在驱动链上**每个**主体 set 中均有匹配（subject union 后 path intersection）。

- 仅工具调用边界重算；评估内不重读。
- 评估异常 = fail-closed 拒绝。
- 空集合、词表外 actionClass、坏 JSON 一律 deny。

**注册默认最小集**：公共注册 = 系统基线铸造。

- 新注册 USER 的 `source=default` 权限集 = **USER 最小集（read/write/delete/exec/network，`credential` 不在 USER
  默认集）+ 仅本人资源**。
- 仅本人资源由 subject 隔离、workspace 成员隔离与 HardGuard L0 路径校验共同收口，不靠 default atom 写 resource 模式。
- 铸造物权限 ⊆ 铸造者当前权限集；公共注册是唯一例外（断言 `GrantDefaultBootstrapIntegrationTest`）。

### 3.5 human grant 授予面

`CREATE_ACCOUNT` / `MANAGE_WORKSPACE_AGENTS` 的 human 授予只经 `GET/PATCH /api/v1/principal-grants/{username}`：
instance ADMIN only、按 username 精确寻址、差集 `{add, remove}`。

写入目标是 USER 的 `source='direct'` 行（`uq_grants_direct_subject` 单行 merge），**禁止**改 `source='default'` 默认集。

- `CREATE_ACCOUNT` 的 resource **MUST** 为 `*`（实例级）。
- `MANAGE_WORKSPACE_AGENTS` 的 resource **MUST** 为具体 workspace UUID（禁 `*`）。
- 跨 workspace 授予合法，但生效仍受目标用户 Workspace membership 门约束。
- `CREATE_TEMPLATE` 不在该面。

审计动作 `principal_grant_added` / `principal_grant_removed`（见 `audit.md`）。

### 3.6 `CREATE_OWN_AGENT` 原子

`CREATE_OWN_AGENT` 是独立 actionClass，登记于词表、标签与 `SUPER_ADMIN` / `ADMIN` / `USER` 三个种子。
`AGENT_USER` 不授该原子：它在 `AGENT_FORBIDDEN_ATOMS` 内，agent 主体永不可持有。

语义 = 普通用户创建自己的 agent 主体：`created_by_user_id` 记录创建者，`agent_owner_user_id` 记录问责人；主体不进入任何工作区，归属经 `workspace_agents` 绑定关系表达。

**创建授权两扇门**：

- **用户级创建**：无显式 workspace 上下文（`source=default` 视为无上下文）⇒ `CREATE_OWN_AGENT`（instance scope，resource `*`），缺则 403；`409 WORKSPACE_CONTEXT_REQUIRED` 不适用于该路径。
- **工作区级创建**：显式 workspace 上下文 ⇒ `MANAGE_WORKSPACE_AGENTS`（该 workspace），缺则 403。

两门独立、永不别名合并。绑定 = `MANAGE_AGENT_PRINCIPALS`（instance tier）或 `MANAGE_WORKSPACE_AGENTS`（授权 workspace）；新建主体允许创建者首绑，这是可见性例外，不绕过原子门。使用无额外原子，由成员身份、可见性与 grants ∩ binding cap 决定。

**作用域与形态**：instance scope、resource `*`、`instanceOnly`、非 capability，只表达「建自己的主体」，不蕴含任何工作区或实例管理权。默认集显式列入 `USER`（`ADMIN` / `SUPER_ADMIN` 派生继承）。

**命中来源审计**：创建审计的 `detail.authorizationAction` 记录实际授权原子（`CREATE_OWN_AGENT` 或 `MANAGE_WORKSPACE_AGENTS`），禁止硬编码；硬编码会把用户级创建记成工作区管理员授权。

**不变式**：`agent_principals` 不存在 `scope` 三档或 `owner_user_id` 列；`PERSONAL`/`WORKSPACE`/`INSTANCE` 值不得写入该表。主体问责恒为 `agent_owner_user_id`，创建溯源恒为 `created_by_user_id`，二者都不直接授予数据读取权。授权判定仍唯一由 `GrantAuthorizationService` 承担，本原子不引入第二裁决点。

### 3.7 policy rules 不参与授权裁决

`/api/v1/policy/rules` 的 CRUD 与 rules 裁决路径（规则求值产 allow/ask/deny）**MUST NOT** 存在。

保留项：

- HardGuard L0：代码内置，任何模式/规则不可覆盖（路径逃逸、关键路径删除、凭据嗅探）。
- `policy_rules` 表与 `PolicyRuleService`：只作审批复用存储与 `policy_revision` 失效源（含审批存储侧
  `ApprovalGrantWriter.RulePlan`）。
- `/api/v1/policy/domains` 词表与 ToolFace 分类。

语义归位：rules 的 ask 语义归入 `askActionClasses[]`；allow/deny 由 grant 查表取代；permission-rules UI 页不存在。

行为：无权限集命中即**拒不弹**（不产生审批），词表外 actionClass 同拒。

### 3.8 凭据原子与命名空间

词表含三个 credential 原子：

- `credential_use`：租约/工具获取。
- `credential_reveal`：明文展示。
- `credential_manage`：登记/替换/删除/绑定。

单字 `credential` 不是原子名，不得写入新数据。

**resource 形态**：

- 合法：`credential:<uuid>`（精确）或 `credential:*`（宽授权，默认仅进 ADMIN 类默认集）。
- 拒绝：裸 `*`、部分通配（如 `credential:ab*`）与异前缀资源，在写入/解析边界拒绝。

默认授予：ADMIN 类默认集含三个 credential 原子与 `credential:*`；USER 默认集不含任何 credential 原子。

**覆盖规则**（铸造与绑定写入边界）：`credential:*` 覆盖任意 `credential:<id>`；精确 id 相等才覆盖。非凭据原子维持
既有精确 / `*` 规则不变。

未覆盖的 credential 原子在写入边界**按边界显式报错**：铸造 422 列未覆盖 id；绑定 403
`CREDENTIAL_ATOMS_NOT_OWNED_BY_OPERATOR`；角色模板保存 403 且 detail 透传未覆盖项。求交/派生读路径维持静默收窄。

**求交请求** **MUST** 携带具体 `credential:<uuid>`；`credential:*` 或裸 `*` 请求 fail-fast 拒绝（fail-closed）。

**绑定（direct grant）写路径**：

- 动作授权 `credential_manage@credential:<id>`。
- 仅新增原子受操作者天花板约束。
- principal grant 与 Workspace cap 同事务同步（全有全无）。
- 引用存在性经 `existsForOwner` 校验，悬空拒绝。
- 绑定**只影响新会话**，既有会话权限快照冻结（断言 `CredentialBindingServiceIntegrationTest`）。

授权判定仍唯一由 `GrantAuthorizationService` 内核承担，本文件不建第二裁决点。

## 4. 分级查询（Tier-1 / Tier-2）

- **Tier-1 状态元数据**：沿 provenance **单向向下** + 同 workspace **免 grant**，返回形状
  `{sessionId, runId, state, at}`，**无内容字段**；反向、链外、跨 workspace 与 dangling/cyclic provenance 一律 403。
- **Tier-2 内容访问**：先适用同一链规则，再经唯一评估内核 `GrantAuthorizationService.allows` 判定；无显式 grant 即 403；
  workspace 文件内容仍走既有 workspace 文件通道。
- **内部路由**：`GET /internal/v1/queries/tier1/status` 与 `GET /internal/v1/queries/tier2/access`（service Bearer）。
  评估内核唯一，消费本 API，不建第二套。

**通信作用域与授权作用域分离**：`conversation_threads.scope_type` 的 `user|agent|workspace` 是**通信寻址**，不是授权
scope；不新增授权原子、不进入 `role_bindings` / `grants`。

- MVP 只解析 `user` / `agent` 两档（按线/主体归属）。
- `workspace` 档在服务层 fail-closed（`403 THREAD_SCOPE_UNRESOLVED`）。
- 能力受众（`workspace:message:receive`）与快照/审计面不在本节范围。

## 5. MVP 主体与组织边界

本节冻结人类、普通 Agent 与守卫 Agent 的主体边界。主体类型和组织位置本身不授予能力；具体授权仍按本文件与
`authorization.md` 的 grant 判据执行。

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

人类发起的 Agent 创建、复制或委派使用相应的人类授权原子，不检查 Agent 自我派生的 `CLONE`。Agent 对其他 Agent 的委派仍按
`SPAWN_AGENT` 与目标授权判定。

Agent 无 target 或 target 等于自身时，新建同主体实例都要求 `SPAWN_AGENT + CLONE`；target 是其他 Agent 时按目标授权判定，
不检查调用者的 `CLONE`。复用已有子会话不消耗 `CLONE`。

`agent_owner_user_id` 表示 Agent 的问责关系，不等同于资源 owner、Workspace Owner 或自动读取用户数据的权限。目标侧接受
委派由独立治理判定；普通 Agent 的接受状态沿用 `accepts_delegation`，不引入通用 `assignable` 主体字段。

### 中枢组

`org_units.kind` 的枚举为 `root | central | team`。MVP 的中枢组是组织内业务总容器，不是系统资产仓库，也不是授权角色。

- 每个实例一棵组织树，含一个 `root` 与一个 `central`；`team` 表示具体业务组。
- 中枢组可显式持有 grant；其 grant 不自动向子 team 继承。
- 组织树只提供可见范围与授权上下文；组成员关系或树深度不自动授予 action。
- 守卫 Agent 可在中枢组出现以便识别，但不属于任何 team 的上级，不进入 `reports_to`，也不接受组织任务分派。

### 授权与数据边界

组织树回答「哪些组织对象处于本次授权上下文」，不回答「允许执行什么」。能力只由已认证主体的 grant atom、资源与适用 scope
求值；主体派生链仍逐级求交。Owner、组织位置、系统预置来源和模板分类均不能代替 grant。

禁止新增 `guard_policy`、`guard_kind` 或通用 `assignable` 主体字段：

- 守卫分类归 Agent 模板。
- 目标侧接受委派沿用专门治理面。
- 权限仍由 grant 求值，触发仍由 hooks 与既有生命周期处理。
