# Agent 模板表（task-1914 / task-1926）

> 状态：已落地（A03 `develop`，V280 建表、V282 版本不变量）。本文只记表结构、创建路径、
> 版本/引用/同步语义与契约草稿；
> OpenAPI 由 `task-2009` B3 窗口合并，本文不复制 schema。

## 1. 存储

- `agent_template_presets`：一行一个权限原子集，`(scope, scope_id, preset_id)` 唯一。
- `agent_templates`：一行一个模板；`scope` 取 `instance | workspace-default | user | workspace`，
  `scope_id` 在 `user` 时为用户、`workspace` 时为工作区、部署级两层为 `NULL`。
- 模板只承载配置；Agent 上的 `template_snapshot` 仍是冻结副本，模板升级不回溯改已建 Agent。
- `agent_principals.cloned_from_principal_id` / `clone_root_principal_id` 记克隆来源链，
  **不是** Owner 关系（Owner 仍是 `agent_owner_user_id`，D-2002）。
- 旧 `agent-config.presets` / `agent-config.templates` 两个文档键在 V280 一次性移除；
  无别名、无双读、无兼容层。

## 2. 三条创建路径

| 路径 | 作用 | 不复制 |
|---|---|---|
| `POST /api/v1/agent-principals` 带 `templateId` | 从模板建 Agent | — |
| `POST /api/v1/agent-principals/{id}/clone`，`mode=runtime` | 建同配置兄弟 Agent，记来源链 | 记忆、日历、便签、token、run、会话、审计、凭据 |
| `POST /api/v1/agent-principals/{id}/save-as-template` | 从 Agent 抽模板，不建 Agent | 同上 |

`mode=template` 等价于 `save-as-template`，不建 Agent。

## 3. 版本与删除

- `version` 在同一 `(scope, scope_id, name)` 内单调递增，一条模板身份只有一个 `active` 版本。
- `PATCH /api/v1/agent-templates/{id}` 的语义变更发布新版本行，旧行转 `archived`；
  不再原地覆盖当前版本。只提交与存量相同的字段时不产生新版本。
- `POST /api/v1/agent-templates/{id}/bump-version` 显式复制当前版本，同样归档旧行。
- `archived` 版本只读：再 `PATCH` 返回 `409 AGENT_TEMPLATE_ARCHIVED`。
- `POST /api/v1/agent-templates/{id}/archive` 是终态动作；没有硬删路由。
- `GET /api/v1/agent-templates?layer=` 默认只返回 `active`；
  `includeArchived=true` 才返回归档版本。
- 归档版本不能再用于创建新 Agent，返回 `409 AGENT_TEMPLATE_ARCHIVED`。
- 被 Agent 引用过的模板即使归档，Agent 的冻结快照仍可读、仍指回原模板 id。
- 系统守卫模板同样只能归档/禁用，不能硬删。

## 4. 引用

- `GET /api/v1/agent-templates/{id}/references` 返回该**版本行**的真实引用：
  `{templateId, count, principalIds}`；计数直接读 `agent_principals.template_id`。
- 引用保护不禁止归档；归档只影响新建选择器，不影响已建 Agent 的冻结快照。
- 引用数/引用列表是 CP 读面，UI 不自拼。

## 5. 同步到 Agent

- `GET /api/v1/agent-templates/{id}/sync-diff?principalId=` 只读预览，返回字段级
  before/after、受影响字段、`touchesPermissions/touchesTools/touchesSkills/touchesModel`、
  被拦截字段和 `confirmToken`。
- `POST /api/v1/agent-templates/{id}/sync` 必须带 `principalId` 与预览返回的
  `confirmToken`；缺失返回 `400 AGENT_TEMPLATE_SYNC_CONFIRMATION_REQUIRED`，
  预览后行已变化返回 `409 AGENT_TEMPLATE_SYNC_STALE`。
- 同步不是自动同步；没有预览令牌不写入。
- 同步只写配置字段：模板 id/版本/名称、description、persona、systemPrompt、toolMode、
  modelIntent、hooks、contextPolicy、delegationPolicy、allowedTools、allowedSkills。
- `permissions` 从模板复制到 Agent 的快照权限**永不改写**；Agent 冻结快照仍是权限唯一源。
- 模板权限超出 Agent 快照、toolMode 从 `none` 扩到 `workspace`、tool/skill 集合扩大、
  模型不在 `allowedModels` 内，均返回 `409 AGENT_TEMPLATE_SYNC_PRIVILEGE_ESCALATION`。
- 同步只更新 `agent_principals.template_snapshot` / 配置列；不改任何
  `chat_runs.context_template_snapshot`，运行中 run 继续使用准入时快照。
- 系统守卫模板不提供用户同步；`SYSTEM_PRESET` 主体也不可同步。

## 6. 权限

- `instance`：`WRITE_INSTANCE_CONTENT` + `CREATE_TEMPLATE`。
- `workspace-default`：`MANAGE_WORKSPACE_DEFAULT_CONFIG`（与配置层同一个原子）。
- `workspace`：`MANAGE_WORKSPACE_AGENTS` + `CREATE_TEMPLATE`。
- `user`：仅本人，`CREATE_TEMPLATE`。
- `category='system'` 的守卫模板：额外要求 `WRITE_INSTANCE_CONTENT`，不论 `scope` 在哪一层。
- 模板声明的原子必须在写入者当前 grants 内，逐原子求值；不得借模板绕过角色绑定。

## 7. 契约草稿（给 task-2009 B3）

```
GET    /api/v1/agent-templates?layer=&workspaceId=
GET    /api/v1/agent-templates/{templateId}
GET    /api/v1/agent-templates/{templateId}/versions
GET    /api/v1/agent-templates/{templateId}/references
GET    /api/v1/agent-templates/{templateId}/sync-diff?principalId=
POST   /api/v1/agent-templates
PATCH  /api/v1/agent-templates/{templateId}
POST   /api/v1/agent-templates/{templateId}/bump-version
POST   /api/v1/agent-templates/{templateId}/archive
POST   /api/v1/agent-templates/{templateId}/sync
POST   /api/v1/agent-principals/{principalId}/clone
POST   /api/v1/agent-principals/{principalId}/save-as-template
```

`GET /agent-templates?layer=` 的返回仍为 `{layer, workspaceId, templates[]}`；
行字段以 `AgentTemplateView` 为准：除 `id/name/description/systemPrompt/toolMode/presetId`
之外还携带 `scope/scopeId/category/template_kind/version/status/createdFrom/sourcePrincipalId/createdBy/createdAt/updatedAt`，
以及可空配置文档 `modelIntent/allowedTools/allowedSkills/hooks/contextPolicy/delegationPolicy/defaultGrants`。
