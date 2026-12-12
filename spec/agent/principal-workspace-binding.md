# Agent principal 与 Workspace 绑定

> 契约状态：`active`
> 实现状态：`partial`。principal、Workspace binding、技能双轴与守卫模板已实现；数据分区按资源逐步落地，Agent 自助铸造与多层审批未实现。
> Profile：`security`
> Owner：Agent binding owner
> 消费者：CP 授权与 Session/Chat admission、Workspace Agent 管理 API、UI Agent 管理与 Session 选择
> 来源：本仓 Agent principal 与 Workspace 绑定契约
> 更新日期：2026-12-12

## 范围与边界

本文覆盖 Agent 独立主体（`agent_principals`）、Workspace 绑定 cap（`workspace_agents`）、
Session 参与者名册（`session_participants`），以及创建、绑定、撤销与技能绑定的授权、审计和失败语义。

相关契约：

- 授权内核、grant 模型与 atom 词表：`spec/security/principal-workspace-scope.md`。
- Agent 角色绑定与传播：`spec/agent/role-scope-binding.md`。
- fork 创建与分支上下文：`spec/session/fork-and-branch-actions.md`、`spec/session/branch-context-isolation.md`。

本文不定义模板字段与模板 CRUD、审批策略 Settings、Agent 自助铸造或多层审批；这些面各自维护契约。
用户停用与数据保留策略也不在本文范围。

术语：

- `principal`：执行决策的主体；Agent 主体由 `agent_principals` 行标识。
- `Agent Owner`：`agent_owner_user_id` 指向的 ACTIVE human，是唯一问责人；不等于 Workspace Owner 或资源 owner。
- `creator`：`created_by_user_id`，只记录创建来源，不授予权限。
- `workspace binding cap`：`workspace_agents.permissions_snapshot`，是该 Workspace 内 Agent 动作的上限。
- `default TO`：`session_participants.delivery_defaults` 含 `to` 的参与者行，是 Session 的默认响应者。
- `data partition`：`agent_principals.data_partition`，决定 Agent 消费数据的归属。

## 静态模型

principal grants、Workspace binding cap 与参与者的 `sessionPermission` 是三个独立收窄面。
系统不引入 `users.type` Agent 身份或 polymorphic membership。

实体：

- `agent_principals`：`id`、`name`、`origin`、`template_id`、`template_snapshot`、`created_by_user_id`、`agent_owner_user_id`。
  治理字段为 `data_partition`、`content_visibility_policy`、`accepts_delegation`、`disabled_at`；主体表没有 `scope` 列，创建时冻结模板快照。
- `agent_templates`：模板配置的独立表；`scope` 取 `instance`、`workspace-default`、`user`、`workspace`。
  `template_kind` 标注守卫分类，`enabled` 与 `trigger_subscriptions` 服务守卫投影。
- `agent_template_presets`：模板权限声明；`preset_id` 与模板同 scope，`permissions` 是 atom 数组。
- `sessions`：`user_id` 只表达 owner/visibility；`workspace_id` 可空；没有 Agent principal 列或 per-session cap 副本。
- `session_participants`：`principal_kind`、`principal_id`、`role`、`delivery_defaults`、`session_permission`、`disabled_at`。
  `role` 仅 `MEMBER`/`GUARD`，`OWNER` 由 `sessions.user_id` 派生。
- `workspace_agents`：PK `(principal_id, workspace_id)`；`permissions_snapshot` 是 binding cap；
  `cap_source` 取 `baseline`/`explicit`；双 FK RESTRICT。

一个 principal 可被多个 Workspace 绑定；一条 binding 只属于一个 Workspace。
模板修改不回溯既有 principal 的 `template_snapshot`。

## 创建、绑定与撤销

创建、绑定、使用是三段彼此独立的授权；任何一段都不能替代另一段。
创建与绑定各自独立授权，缺对应原子即拒绝；使用不新增原子。

### 创建门

创建只有一条 HTTP 面：`POST /api/v1/agent-principals`。
请求带显式 Workspace 上下文时走工作区门，否则走用户级门。

- 用户级：无 `X-Workspace-Id`（或 `source=default`）⇒ `CREATE_OWN_AGENT`（instance scope、resource `*`）；缺原子 ⇒ 403。
- 工作区级：显式 `X-Workspace-Id` ⇒ 该 Workspace 的 `MANAGE_WORKSPACE_AGENTS`；缺原子 ⇒ 403。

两条门互不别名；用户级创建不写 Workspace binding，工作区级创建也不改变主体的组织归属。

请求体接受 `name`、`templateId`、`defaultModelProvider`、`defaultModelName`、`allowedModels`、`hooks`、`presetIds`。
其他键（含 `scope`、`ownerUserId`）⇒ 400 `INVALID_REQUEST`；`name` 必填。

创建审计写 `agent_principal_created`，`detail.authorizationAction` 记录实际命中的原子：
`CREATE_OWN_AGENT` 或 `MANAGE_WORKSPACE_AGENTS`，不硬编码。

创建时解析 Agent Owner：ACTIVE human creator → 最近的人类组织祖先 → 该 Workspace 的 `WS_OWNER` → 实例 owner。
四者都无 ⇒ 409 `AGENT_OWNER_UNRESOLVED`。

系统守卫主体由首启 seed 从系统模板创建，`origin=SYSTEM_PRESET` 与 `preset_id` 成对；HTTP 创建体不提供这两个字段。

典型顺序：创建主体 → 首绑 Workspace → 建 Session → 按 cap 增删角色。
绑定不是移动，主体仍由组织成员面管理。

### 绑定门

绑定写 `workspace_agents`，必要时物化该 Workspace 的默认角色绑定。
调用者需要目标 Workspace 的成员身份与该 Workspace 的 `MANAGE_WORKSPACE_AGENTS`。

`permissions` 省略 ⇒ `cap_source=baseline`，按该 Workspace 的角色基线派生。
`permissions: []` ⇒ `explicit` 零 cap；显式数组 ⇒ `explicit`。

显式 cap 同时受 principal 当前有效原子集与操作者在该 Workspace 的有效原子集约束；
超出 ⇒ 403 `AGENT_PERMISSION_SCOPE_EXCEEDED`，detail 列出超限原子。
agent 基线原子（如 `action:clone`）不要求 human 操作者持有；baseline 路径只校验 principal 天花板。

preset guard 的 cap 固定：显式改写 ⇒ 403 `GUARD_CAP_IMMUTABLE`；上层默认名册只写 membership 行与固定快照。

绑定成功写 `workspace_agent_bound`（新建）或 `workspace_agent_cap_updated`（改 cap），
含 `permissionsBefore`、`permissionsAfter`、`capSource`。

### 撤销门

解绑删除 `workspace_agents` 行，并撤销该 Workspace 的角色绑定。
调用者需要该 Workspace 的 `MANAGE_WORKSPACE_AGENTS`；行不存在 ⇒ 404 `WORKSPACE_AGENT_NOT_FOUND`。

解绑只影响这个 Workspace：阻止该 Workspace 的新 Session/Run，保留既有 Session 与其他 Workspace 的 binding；
审计写 `workspace_agent_unbound`。

禁用主体是另一条门：`POST /api/v1/agent-principals/{id}/disable` 需要 instance super capability（`cap:instance:super`）、
`AGENT_LIFECYCLE_MANAGE`、`MANAGE_AGENT_PRINCIPALS`、绑定 Workspace 的管理权或 `AGENT_OWNER_STOP`；
否则 403 `AGENT_LIFECYCLE_FORBIDDEN`。
enable 清 `disabled_at` 并恢复参与者行，但不复活已停的 Run/token。

### 三段独立

| 段 | 动作 | 授权 |
|---|---|---|
| 创建 | 建主体 | `CREATE_OWN_AGENT` / `MANAGE_WORKSPACE_AGENTS` |
| 绑定 | 挂到 Workspace | `MANAGE_WORKSPACE_AGENTS` |
| 使用 | 会话内选用 | 无额外原子 |

无显式上下文用 `CREATE_OWN_AGENT`，显式上下文用该 Workspace 的 `MANAGE_WORKSPACE_AGENTS`。

- 创建与绑定的原子彼此独立，不得别名合并，也不得由模板写权限替代。
- 绑定不创建主体；创建不自动绑定。
- 使用不新增原子；没有 binding cap 时 Agent 动作 fail-closed。
- 授权判定唯一由 `GrantAuthorizationService` 承担，本文件不建第二裁决点。
- 只有 `CREATE_OWN_AGENT` 的用户可在用户级创建主体，但在目标 Workspace 无管理权时绑定 403，且不写 binding 或成功审计。

## 授权求交与不变式

- **求交链**：Agent action 判定 = principal grants ∩ 当前 Workspace binding cap ∩ 会话 default TO 主体与每个 spawn ancestor hop 的当前 Workspace binding cap ∩ 成员 `sessionPermission`（只能收窄）。
  任一环缺失、撤销或路径非法 ⇒ fail-closed。
- **user_id**：`user_id` 不参与 Agent grants；user-only 路径与 Agent 路径互不替代。
  Workspace 成员关系与 Agent binding 独立生效；成员身份不产生 Agent grant，binding 也不授予人类成员权。
- **cap subset**：actionClass 一致；ceiling resource 必须按该 action 的匹配规则覆盖候选 resource。
  `*` 覆盖具体值；注册命名空间用声明 matcher；MCP 通道需显式授权。
  写入同时受操作者当前 grants 与 principal grants 限定；违规 ⇒ 403 `AGENT_PERMISSION_SCOPE_EXCEEDED`。
- **原子独立**：`CREATE_ACCOUNT`、`CREATE_TEMPLATE`、`MANAGE_WORKSPACE_AGENTS` 是独立 action，默认 deny，不得别名合并或由模板 config 写权限替代。
  `CREATE_OWN_AGENT` 只表达用户级创建，不蕴含工作区或实例管理权。
  agent 主体的禁授原子集包含 `CREATE_OWN_AGENT`、`MANAGE_AGENT_PRINCIPALS` 与 `MANAGE_WORKSPACE_AGENTS`。
- **internal spawn**：CP internal spawn route（`POST /internal/v1/agents/spawn`）仅认 service Bearer；请求严格 `{parentRunId, toolCallId}`。
  principal、owner、workspace、tool 由 durable parent run 与匹配的 MCP invocation（`source='agent'`、`run_id=parentRunId`、`tool_call_id`）派生；
  注入字段一律拒绝。该 route 不是 Agent 的 tool caller。
- **spawn caller**：Agent 生产 spawn caller 必须是 CP logical MCP endpoint 发布的 CP-owned `spawn_agent` tool。
  `LCToolAdapter` 以 LangChain `run_manager.run_id` 贯通 EventStore、Agent SSE 与 MCP `X-Tool-Call-Id`；
  provider ToolMessage ID 只作 LangGraph 内部关联，不作 CP invocation key。
  CP 在 grant/approval gate 后本地派发，禁止 Agent 直调 internal spawn route。
- **Session 入口**：`POST /api/v1/sessions` 可显式携带 `agentPrincipalId`，也可省略后由会话默认名册（`agent-config` 链）决定 default TO。
  给定主体必须通过 active Workspace binding 校验。
  - 显式主体写成一条普通 `MEMBER` 行：`wake_policy=ALL_MESSAGES`、`respond_policy=ALWAYS`、`delivery_defaults=['to']`。
  - Chat 请求不携带 per-run `agentPrincipalId`；响应者由 `toParticipantIds` 或 default TO 集合解析。
  - 没有 default TO 的 Session 只落消息、不派发 run；没有 Agent principal 的 run 不能取得 credential lease cap ⇒ 403 `AGENT_PRINCIPAL_MISSING`。
  - Chat admission 没有 lazy-create，也没有 principal-null 占位首绑。参与者行可按策略编辑/停用；不维护不可移除的单一角色行。
- **审计**：变更写 `audit_logs`：`agent_principal_created`、`workspace_agent_bound`、`workspace_agent_cap_updated`、
  `workspace_agent_unbound`、`agent_principal_skill_bind`、`agent_principal_skill_unbind`、`agent_ownership_transferred`；
  Owner 正文读取另写 `agent_owner_data_access`。
  审计含 actor、authorizationAction、object 与 permission diff；`workspace_id` 对实例级操作为 null，对 Workspace 操作为目标 Workspace。
  审计不含 systemPrompt 原文、provider secret 或 token。
- **human-only**：人类创建主体与创建模板是分离的授权/审计操作；创建主体的模板权限不得超出操作者当前权限子集。
  未被覆盖的 credential 原子 ⇒ 422 `CREDENTIAL_ATOMS_NOT_COVERED`。
  创建主体按 human 身份授权；Agent 自助铸造与多层审批后置，不得由模板 CRUD、spawn 或 config 写权限旁路。

spawn 子 Session 复用 parent principal；每个 hop 只增加天花板，不能放宽。
root cap 收窄在下一边界重新拒绝相应子级动作。
fork 是授权 root：路径止于 fork Session，不继承 source Session 的祖先链。

## Agent Owner 与数据分区

`agent_owner_user_id` 是 Agent 唯一的人类问责关系；`created_by_user_id` 只记录创建来源。
Owner 不是 Workspace Owner、资源 owner 或默认权限角色。Owner 权限按字段派生，不按角色名称判断。

### Owner 与可见性

- 创建时冻结 Owner：ACTIVE human creator → 最近的人类组织祖先 → Workspace `WS_OWNER` → 实例 owner；无 ⇒ 409 `AGENT_OWNER_UNRESOLVED`。
- Owner 转移仅 instance super capability（`cap:instance:super`）；新 Owner 必须是 ACTIVE human；
  错误 `AGENT_OWNER_TRANSFER_FORBIDDEN` / `AGENT_OWNER_INVALID`；审计 `agent_ownership_transferred`。
- 读取可见性：持有 `MANAGE_AGENT_PRINCIPALS` 者可见全部；否则只可见 `agent_owner_user_id = 调用者` 的主体。
  单条读取同样，否则 404 `AGENT_PRINCIPAL_NOT_FOUND`。
- Workspace 列表任何成员可读；行 = 显式 binding ∪ 该 Workspace 有角色绑定的主体；角色-only 行 `bound=false`。

### 数据分区

| 值 | 数据归属 | 代操作要求 |
|---|---|---|
| `principal` | Agent principal | 不要求 acting user |
| `acting_user` | 当前被服务用户 | 必须有认证派生的 `acting_for_user_id` |
| `workspace` | 当前 Workspace | 通过成员与 grant 检查 |

默认分区 `principal`。`acting_for_user_id` 只从已验证 run token、Session 参与者行与 `sessions.user_id` 派生；
请求体、工具参数与模型输出不得自报。缺失或不匹配 ⇒ 403 `ACTING_USER_CONTEXT_REQUIRED`。

`acting_user` 分区只允许访问该用户的数据，不得借用另一用户的 grant。
`workspace` 分区按 Workspace membership、资源授权与 grant 判定。

### Owner 可见性

- 私有分区归 Agent principal；Owner 可读正文。
- 用户分区归用户；Owner 默认只读治理元数据。
- `owner_metadata_only`：只读治理元数据；正文 403 `AGENT_OWNER_CONTENT_FORBIDDEN`。
- `owner_content_always`：可读正文；每次读取写审计与通知。
- `owner_content_with_consent`：需要 `(target user, agent, resourceType, resourceId)` 的有效同意；否则 403 `AGENT_USER_DATA_CONSENT_REQUIRED`。
- `break_glass_only`：每次读取提供 ≤500 字原因并通过 `AGENT_OWNER_BREAK_GLASS`；
  否则 400 `AGENT_OWNER_BREAK_GLASS_REASON_REQUIRED` 或 403 `AGENT_OWNER_BREAK_GLASS_FORBIDDEN`。
- 所有正文读取先要求 `AGENT_OWNER_READ`（resource `agent:<principalId>`）。
  审计 `agent_owner_data_access` 与通知 `agent_owner_access` 同事务；任一失败则不返回正文。
- 通知只含访问元数据，不含正文或 secret；收件人从资源记录派生。
- `agent_owner_user_id` 本身不扩大 Workspace 或用户分区的内容可见性。

## 模板与克隆

模板承载可复用配置：persona、模型意图、工具/技能、hooks、context policy、delegation policy 与默认 grants。
模板及快照不包含记忆、日历、便签、token、Run、Session、凭据或审计。

模板不存 provider secret；一个模板可建多个 principal，模板修改不回溯既有 `template_snapshot`。

创建路径：

- 从模板创建主体。
- 复制现有主体。
- 把主体配置另存为模板。

复制只复制获准的配置字段，不复制上述状态与数据。
新主体的 Owner 按 Owner 派生规则重新解析，不继承模板来源或被复制主体的 Owner。

`origin=SYSTEM_PRESET` 与 `preset_id` 必须成对；系统模板的分类由 `template_kind` 承载。

## 守卫 Agent

守卫是系统资产：四个系统模板在实例层 `agent_templates` seed，ID 固定；分类由 `template_kind` 承载。
四类为 `decision_guard`、`context_guard`、`tool_guard`、`skill_guard`。

能力由 `default_grants` 定义；触发由 `hooks.advisors[].on` 决定。模板本身不授予额外权限。

每个模板带只读投影 `trigger_subscriptions`；事件闭集为 `user.question.asked`、`approval.requested`、
`run.context.assembled`、`tool.surface.assembled`、`skill.surface.assembled`。
执行只读 `hooks` 与 `trigger_subscriptions`，不另建守卫注册表。

首启 seed 从模板创建四个守卫主体：`origin=SYSTEM_PRESET`、`preset_id` 匹配，查找键是 templateId + presetId。
已存在的行不覆盖，删除后的行可重建。

模板默认 `enabled=false`；`hooks.advisors[]` 未写 `enabled` 时，`approval.requested` 订阅默认启用，
其余四个守卫事件默认关闭。显式 `enabled: true` 才启用；显式 `false` 总是关闭。

守卫不得进入组织汇报链，不得成为可分派目标。
不新增 `guard_policy`、`guard_kind` 或通用 `assignable` 字段。

preset guard 的 cap、hooks、context policy、delegation policy、model intent 与 `acceptsDelegation` 均只读。
写入分别返回 403：`GUARD_CAP_IMMUTABLE`、`GUARD_HOOKS_IMMUTABLE`、`GUARD_CONTEXT_POLICY_IMMUTABLE`、
`GUARD_DELEGATION_POLICY_IMMUTABLE`、`GUARD_MODEL_INTENT_IMMUTABLE`、`GUARD_DELEGATION_CONSENT_IMMUTABLE`。

默认名册绑定 preset guard 时只写 membership 行与固定快照（`cap_source=baseline`），
审计记 `fixedCapability=true`，不派生可编辑角色绑定。模板 CRUD 与 UI 选择器不在本文展开。

## 技能绑定

`skill_bindings` 是唯一绑定存储，按 subject 轴 × scope 轴定档。
Agent 面可写两档：`agent_principal × instance`（默认）与 `agent_principal × workspace`（显式）。
解析同时读取调用者的 `user` 绑定；它由 `/api/v1/skill-bindings` 管理，优先级低于 `agent_principal`。

唯一键 `(skill_id, subject_type, subject_id, scope_type, scope_id)`；同档重复 ⇒ 409 `SKILL_BINDING_EXISTS`，跨档并存允许。

### 定档与优先级

- scope 由服务端派生：带授权 Workspace 上下文（`X-Workspace-Id` 或 `?workspaceId=`）⇒ `workspace(caller.workspaceId)`；无上下文 ⇒ `instance`。
- 请求体只带 `skillId`；出现 `scopeType`、`scopeId` 或其他键 ⇒ 400 `INVALID_REQUEST`。
- 两个 Workspace 上下文冲突 ⇒ 400 `WORKSPACE_CONTEXT_CONFLICT`。
- 解析顺序：`agent_principal` 先于 `user`；`workspace` 先于 `instance`；再按技能名。
- 同一技能在多个档位只列一次，取最高档；快照 `tier` 三元组为 `subjectType/scopeType/definitionScopeType`。

### 跨工作区与解绑

- 解析同时过滤绑定行与技能定义：行须 `scope_type='instance'` 或 `scope_id=当前 Workspace`；
  定义须 `definition_scope_type='instance'` 或 `definition_scope_id=当前 Workspace`。
- 他工作区私有定义按不存在处理 ⇒ 404 `SKILL_NOT_FOUND`；user 档定义同样 404。
- workspace 轴只引用本工作区私有定义或实例库定义；写入行固定 `scope_id=本工作区`，不产生 instance 行；只收窄生效范围，不扩大可见面。
- 解绑按行自身档位授权：instance 行需要 instance tier；workspace 行需要该行所属 Workspace 的管理权。
  workspace tier 删他工作区行或 instance 行 ⇒ 404 `SKILL_BINDING_NOT_FOUND`。
- 解绑只删该行：不级联技能定义、不影响同技能其他档位、不改既有 Session 快照。

### 授权与审计

- instance tier = `MANAGE_AGENT_PRINCIPALS`；workspace tier = 授权 Workspace 的 `MANAGE_WORKSPACE_AGENTS`；两者都无 ⇒ 403 `FORBIDDEN`。
- actor 不得是 subject 本身 ⇒ 403 `FORBIDDEN`；缺失或禁用的 principal ⇒ 404 `AGENT_PRINCIPAL_NOT_FOUND`。
- 审计 `agent_principal_skill_bind` / `agent_principal_skill_unbind`，字段 `skillId`、`bindingId`、`principalId`、`scopeType`、`scopeId`、`result`。
- 用户面 `/api/v1/skill-bindings` 仍由调用方指定档位，并以 400 `SKILL_DEFINITION_OUT_OF_SCOPE` 拒绝越界定义；
  agent 面不返回该码，越界统一 404 `SKILL_NOT_FOUND`。
- 角色绑定面与 cap 规则见 `spec/agent/role-scope-binding.md`；本文只写技能轴。

## 失败语义

- binding 缺失、撤销、空 cap、principal disabled、非法 provenance 链 ⇒ 拒绝且不写入；
  撤权在下一工具边界生效，已返回的决策不被追溯修改。
- grant 拒绝发生在 approval 评估之前；pending approval 不绕过重评，也不得先建 approval 再拒。
- 没有 Agent principal 的 run ⇒ 403 `AGENT_PRINCIPAL_MISSING`；没有 default TO 的 Session 只落消息、不派发 run。
- principal-null Session：附件占位、导入的会话记录、user-direct MCP invocation 都不产生 Agent grant；
  记录这些事实后不得升级为 Agent Chat。
- 解绑只影响本 Workspace；既有 Session 保留，其他 Workspace binding 不受影响。
- 禁用主体后新 admission/Run 拒绝 `AGENT_PRINCIPAL_DISABLED`；enable 清 `disabled_at` 并恢复参与者行，不复活已停的 Run/token。
- workspace-less Session 没有 Agent tool face，lease cap 为空数组；不回退到其他 Workspace 或主体。

## 跨模块数据流

UI → `POST /api/v1/agent-principals`、`GET/PUT/DELETE /api/v1/workspaces/{id}/agents`、
`GET/POST/DELETE /api/v1/agent-principals/{id}/skills`、`POST /api/v1/sessions`。

Agent → CP logical MCP tool `spawn_agent`（MCPProxy gate 后 CP 本地执行）；
`POST /internal/v1/agents/spawn` 是 CP internal service surface，不是 Agent caller。

wire 字段、错误码与 schema 以 `spec/protocol/http/openapi.yaml` 与 `docs/api/inventory.md` 为准；
本文件不复制字段表。

## 验证映射

- 授权求交/链/独立性：`GrantAuthorizationServiceIntegrationTest`。
- 创建与可见性：`AgentPrincipalScopeContractTest`、`AgentPrincipalVisibilityContractTest`、`AgentPrincipalControllerContractTest`。
- 绑定与 cap：`WorkspaceAgentControllerContractTest`、`AgentPrincipalWorkspaceAuthorityMatrixTest`、`AgentPrincipalCapEntryPointTest`。
- Owner 与数据分区：`AgentOwnerResolverTest`、`AgentUserDataReadGuardPgTest`、`OwnerContentDisclosurePgTest`、`AgentActingUserContextResolverPgTest`。
- 守卫：`AgentPrincipalPresetGuardTest`、`DefaultAgentOwnerBoundaryIntegrationTest`。
- 技能绑定：`AgentPrincipalSkillBindingContractTest`、`SkillCatalogSourceServiceTest`、`SkillCatalogSnapshotServiceTest`、`SkillBindingServiceTest`。
- Session entrypoint：`ChatSubmissionServiceIntegrationTest`、`ChatIntegrationTest`、`SessionIntegrationTest`。
- Spawn route：`AgentSpawnPrincipalContractTest`。
- UI：`InstanceAgentSkillsDialog.spec.ts`（档位徽标 `instance-agent-skill-scope-{instance|workspace}`）。
- 真实浏览器：`workspace-agent-management.spec.ts`、`plan0680-skill-tier-snapshot.spec.ts`、
  `plan0680-skill-dual-axis.spec.ts`、`plan0680-skill-dual-axis-neg.spec.ts`。
