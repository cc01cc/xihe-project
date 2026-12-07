# Agent 模板表（task-1914）

> 状态：已落地（A03 `develop`，V280）。本文只记表结构、三条创建路径与契约草稿；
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

- 编辑模板是原地改当前版本；`POST /api/v1/agent-templates/{id}/bump-version` 复制出新版本，
  旧版本转 `archived`。
- `POST /api/v1/agent-templates/{id}/archive` 是终态动作；没有硬删路由。
- 被 Agent 引用过的模板即使归档，Agent 的冻结快照仍可读、仍指回原模板 id。

## 4. 权限

- `instance`：`WRITE_INSTANCE_CONTENT` + `CREATE_TEMPLATE`。
- `workspace-default`：`MANAGE_WORKSPACE_DEFAULT_CONFIG`（与配置层同一个原子）。
- `workspace`：`MANAGE_WORKSPACE_AGENTS` + `CREATE_TEMPLATE`。
- `user`：仅本人，`CREATE_TEMPLATE`。
- `category='system'` 的守卫模板：额外要求 `WRITE_INSTANCE_CONTENT`，不论 `scope` 在哪一层。
- 模板声明的原子必须在写入者当前 grants 内，逐原子求值；不得借模板绕过角色绑定。

## 5. 契约草稿（给 task-2009 B3）

```
GET    /api/v1/agent-templates?layer=&workspaceId=
GET    /api/v1/agent-templates/{templateId}
POST   /api/v1/agent-templates
PATCH  /api/v1/agent-templates/{templateId}
POST   /api/v1/agent-templates/{templateId}/bump-version
POST   /api/v1/agent-templates/{templateId}/archive
POST   /api/v1/agent-principals/{principalId}/clone
POST   /api/v1/agent-principals/{principalId}/save-as-template
```

`GET /agent-templates?layer=` 的返回仍为 `{layer, workspaceId, templates[]}`；
行字段以 `AgentTemplateView` 为准：除 `id/name/description/systemPrompt/toolMode/presetId`
之外还携带 `scope/scopeId/category/template_kind/version/status/createdFrom/sourcePrincipalId/createdBy/createdAt/updatedAt`，
以及可空配置文档 `modelIntent/allowedTools/allowedSkills/hooks/contextPolicy/delegationPolicy/defaultGrants`。
