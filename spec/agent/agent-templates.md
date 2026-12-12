# Agent 模板表

> 状态：已落地（A03 `develop`）。
> 本文只记表结构、创建路径、版本/引用/同步语义与权限边界；OpenAPI schema 以 `spec/protocol/http` 为准，本文不复制。

## 1 存储

- `agent_template_presets`：一行一个权限原子集，`(scope, scope_id, preset_id)` 唯一，`permissions` 为 JSON 数组。
- `agent_templates`：一行一个模板版本；`(scope, scope_id, name, version)` 唯一，`(scope, scope_id, name)` 只允许一个 `active`。
- `scope` 取 `instance | workspace-default | user | workspace`。
- `scope_id` 在 `user` 时为用户、`workspace` 时为工作区；部署级两层为 `NULL`。
- `status` 只有 `active` 与 `archived`。
- `preset_id` 必须指向同 scope 的 preset 行，缺失返回 `409 AGENT_TEMPLATE_CONFIG_INVALID`。
- `category` 与 `template_kind` 只由系统种子写入；普通模板两列为 `NULL`，模板 API 不可写。
- `tool_mode` 列不在模板 API 的读写面内。
- 模板的权限原子集来自同 scope 的 `preset_id`；创建 Agent 时 `permissions` 快照取自该 preset。
- `default_grants` 是模板自身声明的原子集，写入时必须在写入者当前 grants 内。
- 模板只承载配置；Agent 的 `template_snapshot` 是冻结副本，模板升级不回溯改已建 Agent。
- `agent_principals.cloned_from_principal_id` 与 `clone_root_principal_id` 记录克隆来源链，不是 Owner 关系；Owner 仍是 `agent_owner_user_id`。

## 2 创建路径

| 路径 | 作用 | 不复制 |
|---|---|---|
| `POST /api/v1/agent-principals` 带 `templateId` | 从模板建 Agent | — |
| `POST /api/v1/agent-principals/{id}/clone`，`mode=runtime` | 建同配置兄弟 Agent，记来源链 | 记忆、日历、便签、token、run、会话、审计、凭据 |
| `POST /api/v1/agent-principals/{id}/save-as-template` | 从 Agent 抽模板，不建 Agent | 同上 |

`mode=template` 与 `save-as-template` 等价，不建 Agent；`mode` 缺失或非法返回 `400 INVALID_CLONE_MODE`。

省略 `templateId` 时使用 CP 默认 baseline 快照；指定时解析调用者可读的 `workspace-default`、`user` 层，以及持有 `READ_INSTANCE_CONTENT` 时的 `instance` 层。

模板解析失败语义：

- 同一模板 id 命中多个可读层：`409 AGENT_TEMPLATE_ID_AMBIGUOUS`。
- 未命中：`404 AGENT_TEMPLATE_NOT_FOUND`。
- 只命中归档版本：`409 AGENT_TEMPLATE_ARCHIVED`。

`save-as-template` 只取配置字段，`name` 缺省为 Agent 名；公开路由只使用 `name`，scope 固定为调用者的 `user` 层。

源 Agent 没有冻结快照时返回 `409 AGENT_TEMPLATE_SNAPSHOT_MISSING`；克隆已禁用 Agent 返回 `409 AGENT_PRINCIPAL_DISABLED`。

两种 clone 都不复制记忆、日历、便签、凭据、token、run、会话与审计行。

## 3 版本与归档

- `POST /api/v1/agent-templates` 创建一条新模板，`version` 取该身份最大版本加一。
- `name`、`systemPrompt`、`presetId` 缺失返回 `400 INVALID_TEMPLATE`；`scope` 缺失返回 `400 INVALID_REQUEST`。
- `scopeId` 与 `scope` 不匹配返回 `400 INVALID_REQUEST`。
- 同 scope 下已有同名 `active` 模板时，创建返回 `409 AGENT_TEMPLATE_NAME_EXISTS`。
- `version` 在同一 `(scope, scope_id, name)` 内单调递增；一条模板身份只有一个 `active` 版本。
- `PATCH /api/v1/agent-templates/{id}` 的语义变更发布新版本行，旧行转 `archived`；只提交与存量相同的字段时不产生新版本。
- `PATCH` 不改 `scope` 与 `presetId`，二者在模板生命周期内不可变。
- `POST /api/v1/agent-templates/{id}/bump-version` 显式复制当前版本，同样归档旧行。
- `archived` 版本只读：再 `PATCH` 返回 `409 AGENT_TEMPLATE_ARCHIVED`。
- `POST /api/v1/agent-templates/{id}/archive` 是终态动作；系统守卫模板也只能归档，模板表没有硬删路由。
- `GET /api/v1/agent-templates?layer=` 默认只返回 `active`；`includeArchived=true` 才返回归档版本。
- 归档版本不能再用于创建新 Agent，返回 `409 AGENT_TEMPLATE_ARCHIVED`。
- 被 Agent 引用过的模板即使归档，Agent 的冻结快照仍可读、仍指回原模板 id。

## 4 引用

- `GET /api/v1/agent-templates/{id}/references` 返回该版本行的真实引用：`{templateId, count, principalIds}`。
- 计数直接读 `agent_principals.template_id`，不聚合冻结快照。
- 引用保护不禁止归档；归档只影响新建选择器，不影响已建 Agent 的冻结快照。
- `GET /api/v1/agent-templates/{id}/versions` 返回同 scope 同名的全部版本，最新在前。
- 引用数与版本历史是 CP 读面，UI 不自拼。

## 5 同步到 Agent

- `GET /api/v1/agent-templates/{id}/sync-diff?principalId=` 是只读预览，返回字段级 `before`/`after`、`changed`/`applies`、`blockedFields` 与 `confirmToken`。
- 预览同时给出 `touchesPermissions`、`touchesTools`、`touchesSkills`、`touchesModel` 四个变更标记。
- `POST /api/v1/agent-templates/{id}/sync` 必须带 `principalId` 与预览返回的 `confirmToken`。
- 缺 `confirmToken` 返回 `400 AGENT_TEMPLATE_SYNC_CONFIRMATION_REQUIRED`；预览后模板或 Agent 快照已变化返回 `409 AGENT_TEMPLATE_SYNC_STALE`。
- 同步不是自动同步；没有预览令牌不写入。
- 可同步字段分四组：
  - 模板标识：`templateId`、`templateVersion`、`templateName`。
  - 文本配置：`description`、`persona`、`systemPrompt`。
  - 模型与策略：`modelProvider`、`modelName`、`hooks`、`contextPolicy`、`delegationPolicy`。
  - 能力集合：`allowedTools`、`allowedSkills`。
- `permissions` 永远出现在预览里且 `applies=false`；Agent 冻结快照仍是权限唯一源，同步不改写权限。
- 以下情况返回 `409 AGENT_TEMPLATE_SYNC_PRIVILEGE_ESCALATION`：
  - 模板权限超出 Agent 快照；
  - 模型不在 `allowedModels` 内；
  - tool 集合超出当前快照；
  - skill 集合超出当前快照。
- `canApply=false` 表示 `blockedFields` 非空；此时 sync 返回 `409 AGENT_TEMPLATE_SYNC_PRIVILEGE_ESCALATION`。
- 同步只更新 `agent_principals` 的配置列与 `template_snapshot`，不改任何 `chat_runs.context_template_snapshot`；运行中的 run 继续使用准入时快照。
- `systemPrompt` 变更会追加一条 `personaRevisions` 记录。
- 系统守卫模板返回 `409 AGENT_TEMPLATE_SYNC_SYSTEM_TEMPLATE`。
- `SYSTEM_PRESET` 主体返回 `409 AGENT_TEMPLATE_SYNC_GUARD_IMMUTABLE`。
- 已禁用 Agent 返回 `409 AGENT_PRINCIPAL_DISABLED`。
- 同步权限为 Agent Owner、`MANAGE_AGENT_PRINCIPALS` 持有者，或该 Agent 所绑定工作区的 `MANAGE_WORKSPACE_AGENTS` 持有者；否则 `403 AGENT_PRINCIPAL_MANAGE_FORBIDDEN`。

## 6 权限原子

- `instance`：`WRITE_INSTANCE_CONTENT` + `CREATE_TEMPLATE`。
- `workspace-default`：`MANAGE_WORKSPACE_DEFAULT_CONFIG`。
- `workspace`：成员资格 + `MANAGE_WORKSPACE_AGENTS` + `CREATE_TEMPLATE`。
- `user`：仅本人 + `CREATE_TEMPLATE`。
- `category='system'` 的守卫模板：不论 `scope` 在哪一层，额外要求 `WRITE_INSTANCE_CONTENT`。
- 模板声明的原子必须在写入者当前 grants 内，逐原子求值；不得借模板绕过角色绑定。
- credential 原子最多 64 个，resource 必须是 `credential:*` 或 `credential:<uuid>`。
- 具体 credential id 必须属于写入者本人；workspace 层模板还可引用目标工作区的 credential。

读面权限：

- `instance` 层需要 `READ_INSTANCE_CONTENT`。
- `user` 层只读调用者本人。
- `workspace-default` 层任意已认证调用者可读。
- `workspace` 层列表读要求成员资格；单行、版本与引用读以租户工作区上下文判定。

## 7 契约入口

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

`GET /agent-templates?layer=` 的返回为 `{layer, workspaceId, templates[]}`。

`layer` 必填，取 `instance | user | workspace | workspace-default`。
`workspace` 层可带 `workspaceId`，缺省用租户工作区；无租户工作区时返回 `400 INVALID_REQUEST`。

列表行以 `AgentTemplateListRow` 为准，必有字段：

- `id`、`name`、`description`、`systemPrompt`
- `presetId`、`scope`、`version`、`status`

可选字段：`category`、`template_kind`、`provider`、`model`、`hooks`、`enabled`、`default_grants`、`trigger_subscriptions`。其中 `category`、`template_kind` 与后三项只出现在 system 行。

单行与写面返回 `AgentTemplateView`。标识与作用域字段：

- `id`、`scope`、`scopeId`
- `category`、`templateKind`
- `presetId`、`version`、`status`

正文与模型字段：`name`、`description`、`persona`、`systemPrompt`、`modelIntent`。

能力与策略字段：`allowedTools`、`allowedSkills`、`hooks`、`contextPolicy`、`delegationPolicy`、`defaultGrants`。

来源字段：`createdFrom`、`sourcePrincipalId`、`createdBy`、`createdAt`、`updatedAt`。
