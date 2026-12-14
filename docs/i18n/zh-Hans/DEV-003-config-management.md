---
title: DEV-003 - 配置管理
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 3
status: active
created: 2026-05-28
updated: 2026-12-13
doc_type: architecture
---

# DEV-003: 配置管理

羲和的配置分两条互不兜底的通道：启动环境变量决定进程怎么起来，`ConfigService` 决定运行时行为。
混用两条通道，就会出现「改了 `.env.local` 却不生效」或「工作区覆盖了却仍读实例默认」。

运行模式见 DEV-002，Agent 如何消费配置见 DEV-001 §3.3。

## 1. 层顺序与键类

运行时配置按数据库层解析，层外还有两个更高优先级的覆盖。
有效值顺序是 `env > admin-lock > workspace > workspace-default > user > instance > 声明默认值`。

| 层 | 谁写 | 作用范围 |
|---|---|---|
| instance | 实例管理员 | 全实例 |
| workspace-default | 实例管理员（`MANAGE_WORKSPACE_DEFAULT_CONFIG`） | 全实例共享默认 |
| workspace | 工作区 owner/editor（`WRITE_WORKSPACE_CONTENT`） | 单工作区 |
| user | 本人 | 单用户 |

读面返回某一层的原始值，不等于合并后的 effective 结果；排查先确认当前读的是哪一层，再看层外覆盖有没有命中。

配置键按继承语义分五类：

- scalar：首个已定义层的标量值胜出。
- collection：首个已定义层的数组胜出，元素不跨层合并。
- whole-unit：首个已定义层的完整文档胜出，字段不跨层合并；空写入清该层并恢复继承。
- guardrail：`layers` 恰好为 `instance` 的硬边界；低层只能表达期望值，不能放宽。
- session-only：`session_surface=true` 且 `session_overridable=false`；进入 Session 快照但只读。

完整域矩阵与 `context-templates` 的 workspace-default 落点见
[`spec/configuration/layer-matrix.md`](../../../spec/configuration/layer-matrix.md)。

`ConfigKeyRegistry` 启动时执行矩阵一致性检查，失败中止启动。
同一顶层单元的嵌套声明必须在层集合、`session_surface` 与 `session_overridable` 上一致；
`session_overridable` 必须同时声明 `session_surface`；仅 `instance` 层的 guardrail 不得 `session_overridable`。

## 2. Session 面排除项

Session 面是运行时子集，不是所有声明键。以下键 `session_surface=false`，不能经 `/api/v1/sessions/{id}/config` 写入：

- `approval-policy.mode` 与 `askActionClasses` 属上层审批策略；最终模式只写 `sessions.approval_mode`，入口 `POST /api/v1/policy/mode`。
- `context-templates.*` 是创建/解析期绑定，写通用配置面返回 410 `CONTEXT_TEMPLATE_CONFIG_RETIRED`。
- `agent-config.defaultParticipants` 与 `defaultAgentPrincipalId` 是创建期 roster/默认值；三个模板绑定键由模板解析链承接。
- `rag.*` 由 CP 检索侧从 `ConfigService` 读取，不进 Session 快照。

## 3. 工作区路由

per-workspace 配置只挂在工作区资源下，全局 config 路由不接受工作区层：

| 操作 | 路由 |
|---|---|
| 读本工作区行集 | `GET /api/v1/workspaces/{workspaceId}/config/{domain}?layer=workspace` |
| 读合并生效值 | `GET /api/v1/workspaces/{workspaceId}/config/{domain}` |
| 读键元数据 | `GET /api/v1/workspaces/{workspaceId}/config/{domain}/meta` |
| 写一层键 | `PUT /api/v1/workspaces/{workspaceId}/config/{domain}` |
| 清一个键 | `DELETE /api/v1/workspaces/{workspaceId}/config/{domain}/{key}` |

- workspace id 只从 path 取；`X-Workspace-Id` 不参与该路由的行选择。
- 工作区路由只接受 `layer=workspace` 或 `layer=merged`，其他值返回 400 `INVALID_LAYER`。
- 全局读不接受工作区层；全局写按层拆开：`PUT /api/v1/config/{instance|user|workspace-default}/{domain}`。
- 非成员返回 404 `WORKSPACE_NOT_FOUND`；成员写权限按 `WRITE_WORKSPACE_CONTENT` 原子判定。

## 4. 启动环境变量

启动环境变量只服务进程启动：端口、数据库、密钥、模式开关。业务域键不进这条链。

`.env` 链是 `.env` → `.env.$XIHE_ENV` → `.env.local`；后加载的文件覆盖先加载的文件，进程已有 env 不被任何文件覆盖。
完整优先级是 `CLI --set > 进程已有 env > 文件链 > 代码默认`；`--set` 白名单只有三个 bootstrap 端口：`XIHE_CP_PORT`、`XIHE_AGENT_PORT`、`XIHE_RUNTIME_PORT`，由 launcher 校验后注入目标子进程。

常改的启动项：

- `XIHE_ENV` 取 dev / staging / prod；显式 prod 时危险默认键会拒绝启动并列出键与修复指引。
- `XIHE_PG_PORT`、`XIHE_PG_DATABASE` 与 `XIHE_CP_DATASOURCE_*`：PostgreSQL 与 CP 数据源。
- `XIHE_RUNTIME_INBOUND_TOKEN`、`XIHE_RUNTIME_SERVICE_TOKEN`、`XIHE_AGENT_API_TOKEN`：服务间认证。
- `XIHE_SEED_ADMIN` / `XIHE_DEV_ADMIN_PASSWORD`：首跑建号；`XIHE_CHECKPOINT_STORAGE`：Runtime checkpoint 存储模式（`self` / `git`，默认 `self`；`git` 是显式回滚/排查模式，不打开 store）。

清单见 [`spec/config-env-target.md`](../../../spec/config-env-target.md) §6。
密钥只从环境变量或 TTY 读取；不硬编码，不进 argv，不进日志。

## 5. 运行时 env 注入

「环境变量」在羲和有多个互不相通的入口：启动变量作用于进程；配置 env overlay 只是配置键的解析来源；工作区运行时 env 作用于 Job 与子进程；Job env 只覆盖已声明的非敏感键。

`EnvOverlayRegistry` 当前登记三个映射：`embedding.model`、`job-policy.defaultTimeoutSecs`、`job-policy.maxTimeoutSecs`。
`source=env` 只说明该键的解析来源，不是子进程会继承这个变量的证据；排查子进程缺变量时先看工作区运行时 env 与 Job 覆盖，不要看 `.env`。

运行时 env 分三层：

| 层 | 能写什么 | 不能写什么 |
|---|---|---|
| instance | 允许键、默认值、保留键、上限 | 任何工作区值 |
| workspace | `vars` 非敏感键值、`secretRefs` | 实例未允许的键、secret 明文 |
| session（v1） | 只继承工作区声明 | 独立 env map |

工作区声明只有一个落点：`sandboxSpec.env`，结构为 `{vars, secretRefs}`；声明变化必须同批更新 `sandboxSpecHash`，不允许再建第二套「运行时环境」字段。

唯一结果：

- 实例未允许或列为保留键 → 工作区写入 400 `RUNTIME_ENV_KEY_NOT_ALLOWED`，不存在会话层回退。
- 工作区声明了允许键 → 工作区值覆盖实例默认；只有实例默认时来源记 `instance-default`。
- Job 请求覆盖只接受已声明非敏感键；未声明键 400 `RUNTIME_ENV_KEY_NOT_DECLARED`，secret 键不可被覆盖。
- 请求 env 不能放大实例 allowlist；键名按 Windows 规则大小写不敏感，仅大小写不同的重复键 400 `RUNTIME_ENV_DUPLICATE_KEY`。
- 会话 v1 不新增 env map；执行 Job 时按引用继承工作区声明。

读面与 `secretRefs`：

- `GET /api/v1/workspaces/{id}` 默认只回键名、来源与凭证引用标识；只有 owner/admin 显式传 `includeRuntimeEnvValues=true`，才返回非敏感 `vars` 值。
- `secretRefs` 只保存 `credentialId` 与 `field`，不保存值；解析在 Job 启动前由 CP 完成。
- 只允许引用本工作区的 `WORKSPACE` 凭证或 `INSTANCE` 凭证；`USER` 凭证返回 400 `RUNTIME_ENV_CREDENTIAL_OWNER_UNSUPPORTED`。
- 调用主体必须通过 `credential_use@credential:<id>` 判定，凭证必须为 `active`。
- 任一引用不可解析时，Job 在 spawn 前 fail-closed，不回退宿主环境，也不部分注入。
- 明文值不得进入数据库、`sandboxSpec`、API JSON、日志或异常文本；审计只记键名、来源层与值指纹或长度。

secret 值在任何角色、任何参数下都不回显；stdio MCP 与 plugin 的 env 边界见 DEV-001 §2.5 与 DEV-031。

## 6. ConfigService 与域

`ConfigService` 的合法域集合是 `ConfigPolicy.DOMAINS`（13 个，镜像为 `ConfigService.DOMAINS`）。
键的声明、类型、约束、默认值、层集合与可锁性只有一张表：`config_keys`，启动时由 `ConfigKeyRegistry` 加载。
`config-schemas/*.json` 只服务 UI codegen 与结构展示，不是写路径的第二套校验器。
导入接受 JSONC：服务端先剥注释再按 JSON 解析，也接受纯 JSON。

`ConfigService` 的要点：非 ADMIN 不能读 instance 层，`model-config` 对非 ADMIN 只投影三个模板键；写入审计记变更前后摘要、不落密钥。

主要域为 `model-config`、`agent-config`、`approval-policy`、`embedding`、`rag`、`job-policy`、`provider-egress`；完整 13 个域以 `ConfigPolicy.DOMAINS` 为准。

`context-templates` 是声明域但通用配置面只读；`pricing` 与 `multiuser-policy` 是 service-only。
`agent-templates`、`skills`、`mcp` 都不是配置域：模板与技能走各自 API，`mcp.toolAllowlist` 目前只是声明键；向 `agent-config` 写 `presets` 或 `templates` 返回 410 `AGENT_TEMPLATE_CONFIG_RETIRED`。

## 7. 配置锁

管理员可以锁定某个键。锁把该键锚定到实例层：effective 优先取实例层的锁定值，低层写入返回 409 `CONFIG_KEY_LOCKED`。

锁清单按 `config_keys` 顶层键与 `lockability` 过滤；不可锁原因包括 `NO_SCHEMA`、`SECRET_KEY`、`ENV_LOCKED`、`WHOLE_UNIT`、`INSTANCE_ONLY`、`NOT_OVERRIDABLE`。

锁定与解锁都写审计；界面只显示当前生效值与来源层，不渲染档位控件。
env 覆盖优先于锁；被 env 映射的键不可锁。

## 8. readiness 与排查顺序

Provider 连接 `READY` 且模型具备 chat 能力时，Agent 才报 `llmReady=ready`；否则降级为 `missing_credentials`、`unreachable` 或 `model_unavailable`。
CP 无可用模型时聊天提交返回 409 `LLM_NOT_CONFIGURED`；`capability.tools` 是工具放行唯一依据。

配置不生效时按下面顺序查：

- 看来源与 env 锁定：`GET /api/v1/config/{domain}?includeMeta=true` 返回 `envOverridden`；env 命中时改 DB 不会生效。
- 看锁：`GET /api/v1/config-locks?domain={domain}`；写入被锁返回 409 `CONFIG_KEY_LOCKED`。
- 确认层：工作区路由用 `layer=workspace` 读本层；省略 layer 读合并生效值。
- 确认写入口：工作区键走工作区路由，其他层走 `PUT /api/v1/config/{layer}/{domain}`。
- 子进程缺变量时查 `sandboxSpec.env` 与 Job env，不查 `.env`。
