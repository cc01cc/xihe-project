---
title: DEV-003 - 配置管理
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 3
status: active
created: 2026-05-28
updated: 2026-12-12
doc_type: architecture
---

# DEV-003: 配置管理

羲和的配置分两条互不兜底的通道：启动环境变量决定进程怎么起来，`ConfigService` 决定运行时行为。
把两者混在一起，就会出现「改了 `.env.local` 却不生效」或「工作区覆盖了却仍读实例默认」。

读这篇先回答三个问题：这个值属于哪条通道、读的是哪一层、写入口是哪一个。
运行模式见 DEV-002，配置怎么被 Agent 消费见 DEV-013。

## 1. 配置层所有权与解析顺序

运行时配置按数据库层解析，层外还有两个更高优先级的覆盖。
有效值顺序是 `env > admin-lock > workspace > workspace-default > user > instance > 声明默认值`。

| 层 | 谁写 | 作用范围 | 典型内容 |
|---|---|---|---|
| instance | 实例管理员 | 全实例 | Provider 默认、LLM profile、系统策略 |
| workspace-default | 实例管理员（`MANAGE_WORKSPACE_DEFAULT_CONFIG`） | 全实例共享默认 | 无显式工作区覆盖时的行为域默认 |
| workspace | 工作区 owner/editor（`WRITE_WORKSPACE_CONTENT`） | 单工作区 | 工作区覆盖、上下文模板、模板键 |
| user | 本人 | 单用户 | 个人覆盖、个人连接 |

读面返回某一层的原始值，不等于合并后的 effective 结果。
排查时先确认当前读的是哪一层，再看层外覆盖有没有命中。

配置键按继承语义分五类。声明表没有 class 列；`ConfigMatrix` 在启动时按层集合、Session 标志与类型推导并校验一致性。

- scalar：首个已定义层的标量值胜出。
- collection：首个已定义层的数组胜出，元素不跨层合并。
- whole-unit：首个已定义层的完整文档胜出，字段不跨层合并；空写入清该层并恢复继承。
- guardrail：`layers` 恰好为 `instance` 的硬边界；低层只能表达期望值，不能放宽。
- session-only：`session_surface=true` 且 `session_overridable=false`；进入 Session 快照但只读。

其余 session-surface 键按 scalar/collection/whole-unit 继承；只有 `session_overridable` 的键可保存 Session 期望值。
`agent-config` 的 12 个实例级键（run/loop 上限、并发上限、指令等）属于 guardrail。
`context-templates` 与 `model-config` 的三个模板键是 whole-unit。

Session 面是运行时子集，不是所有声明键。以下键的 `session_surface` 为 false，不能经 `/api/v1/sessions/{id}/config` 写入：

- `approval-policy.mode` 与 `askActionClasses` 属于上层审批策略；Session 最终模式只写 `sessions.approval_mode`，入口是 `POST /api/v1/policy/mode`。
- `context-templates.*` 是创建/解析期绑定。
- `agent-config.defaultParticipants` 与 `defaultAgentPrincipalId` 是创建期 roster/默认值。
- `model-config.templates`、`connectionDefaultTemplates`、`providerModelBindings` 是请求模板绑定。
- `rag.*` 由 CP 检索侧从 `ConfigService` 读取。

完整域矩阵与 `context-templates` 的 workspace-default 落点见
[`spec/configuration/layer-matrix.md`](../../../spec/configuration/layer-matrix.md)。

`ConfigKeyRegistry` 启动时执行矩阵一致性检查，失败会中止启动：

- 同一顶层单元的嵌套声明必须在层集合、`session_surface` 与 `session_overridable` 上一致。
- `session_overridable` 必须同时声明 `session_surface`。
- 层集合仅为 `instance` 的 guardrail 不得 `session_overridable`。

### 1.1 会话配置编辑器只展示 Run 消费面

会话配置页不等于 `session_surface` 全集。UI 只渲染会被 Run 消费的键，避免把「能写但没人读」的键摆给用户。

- `model-config` 只开放 `defaults`、`models`、`modelParams` 三个运行时单元。
- `agent-config` 只开放 Run 预算、循环阈值、provider 审计与指纹、supervisor 开关。
- `rag.*` 的 `session_surface=false`，不进入 Session 快照，也不进入编辑器。
- `job-policy` 与 `mcp.toolAllowlist` 可能出现在 Session 快照里，但不进入编辑器。
- `approval-policy.mode` 不进入会话编辑器；真源是 `POST /api/v1/policy/mode`。
- `context-templates.*`、`agent-config.defaultParticipants` 与 `defaultAgentPrincipalId` 是创建/解析期事实。
- `model-config.templates`、`connectionDefaultTemplates`、`providerModelBindings` 由模板解析链承接。

`context-templates` 的组件属于请求模板修订；向通用配置面写回返回 410 `CONTEXT_TEMPLATE_CONFIG_RETIRED`。
Agent 收到的 Run 配置只投影 `model-config` 与 `agent-config` 的 session-surface 值（`RunConfigPayload`）；其他域不会下发。

### 1.2 工作区配置走工作区作用域路由

per-workspace 配置只挂在工作区资源下，全局 config 路由不接受工作区层：

| 操作 | 路由 | 说明 |
|---|---|---|
| 读本工作区行集 | `GET /api/v1/workspaces/{workspaceId}/config/{domain}?layer=workspace` | 工作区身份来自 path |
| 读合并生效值 | `GET /api/v1/workspaces/{workspaceId}/config/{domain}` | 省略 layer；`layer=merged` 等价 |
| 读键元数据 | `GET /api/v1/workspaces/{workspaceId}/config/{domain}/meta` | 无值，只回 provenance |
| 写一层键 | `PUT /api/v1/workspaces/{workspaceId}/config/{domain}` | 只 upsert 请求体中的键 |
| 清一个键 | `DELETE /api/v1/workspaces/{workspaceId}/config/{domain}/{key}` | 清后回落到下一层 |

- workspace id 只从 path 取；`X-Workspace-Id` 不参与该路由的行选择。
- 非成员返回 404 `WORKSPACE_NOT_FOUND`；成员写权限按 `WRITE_WORKSPACE_CONTENT` 原子判定。
- 工作区路由只接受 `layer=workspace` 或 `layer=merged`；其他值返回 400 `INVALID_LAYER`。
- 全局读 `GET /api/v1/config/{domain}?layer=workspace` 返回 400 `INVALID_LAYER`。
- 全局写入口按层拆开：`PUT /api/v1/config/{instance|user|workspace-default}/{domain}`。
- 缺少工作区上下文返回 409 `WORKSPACE_CONTEXT_REQUIRED`；显式 workspace id 与租户上下文不一致返回 403 `WORKSPACE_FORBIDDEN`。

## 2. 启动环境变量

启动环境变量只服务进程启动：端口、数据库、密钥、模式开关。业务域键不进这条链。

`.env` 链是 `.env` → `.env.$XIHE_ENV` → `.env.local`；后加载的文件覆盖先加载的文件，进程已有 env 不被任何文件覆盖。

完整优先级是 `CLI --set > 进程已有 env > 文件链 > 代码默认`。
`--set` 的白名单目前只有三个 bootstrap 端口（`XIHE_CP_PORT` / `XIHE_AGENT_PORT` / `XIHE_RUNTIME_PORT`），由 launcher 校验后注入目标子进程。

| 变量 | 用途 |
|---|---|
| `XIHE_ENV` | dev / staging / prod |
| `XIHE_STACK_ID` | 栈身份 |
| `XIHE_PG_PORT` / `XIHE_PG_DATABASE` | PostgreSQL |
| `XIHE_CP_DATASOURCE_*` | CP 数据源 |
| `XIHE_RUNTIME_INBOUND_TOKEN` / `XIHE_RUNTIME_SERVICE_TOKEN` | CP↔Runtime 服务认证 |
| `XIHE_AGENT_API_TOKEN` | CP↔Agent 服务认证 |
| `XIHE_OPERATOR_TOKEN` | credential rotation |
| `XIHE_SEED_ADMIN` / `XIHE_DEV_ADMIN_PASSWORD` | 首跑建号 |
| `XIHE_SPRINGDOC_ENABLED` | 调试面 |
| `XIHE_CHECKPOINT_STORAGE` | git / dual / self（Runtime） |
| `XIHE_WORKSPACE_DOCKER_BACKEND` | 工作区 Docker 后端开关 |

显式 `XIHE_ENV=prod` 时，危险默认键会拒绝启动并列出键与修复指引；完整清单见
[`spec/config-env-target.md`](../../../spec/config-env-target.md) §6。

密钥只从环境变量或 TTY 读取；不硬编码，不进 argv，不进日志。

### 2.1 运行时 env 注入不是配置来源

「环境变量」在羲和有五个互不相通的入口。把任意一个当成另一个，都会出现越权注入或「明明配了却不生效」。

| 概念 | 谁写 | 作用对象 | 关键约束 |
|---|---|---|---|
| 启动环境变量 | 部署者 | CP / Agent / Runtime 进程 | `--set`/OS 变量优先于文件链；与工作区无关 |
| 配置 env overlay | 部署者 | 配置键的解析值 | `source=env` 仅是配置来源 |
| 工作区运行时 env | 工作区 owner/admin | Job 与子进程 | `vars` 非敏感；`secretRefs` 只存引用 |
| Job env | Job 调用方 | 单次 Job | 只覆盖已声明的非敏感键 |
| stdio MCP / plugin env | MCP 配置 / 插件 spec | MCP server / 插件进程 | 独立生命周期；stdio MCP v1 拒绝 env |

`EnvOverlayRegistry` 当前登记三个映射：`embedding.model`、`job-policy.defaultTimeoutSecs`、`job-policy.maxTimeoutSecs`。
`ConfigService` 消费后两个；`EmbeddingProfileService` 消费 `embedding.model`。

`source=env` 只说明该键的解析来源，不是「子进程会继承这个变量」的证据。

排查子进程缺变量时，先看工作区运行时 env 声明和 Job 覆盖，不要看 `.env`。
stdio MCP 与 plugin 的边界见 DEV-016 与 DEV-031。

### 2.2 运行时 env 的三层模型

| 层 | 能写什么 | 不能写什么 |
|---|---|---|
| instance | 允许键、默认值、保留键、上限 | 任何工作区值 |
| workspace | `vars` 非敏感键值、`secretRefs` | 实例未允许的键、secret 明文 |
| session（v1） | 只继承工作区声明 | 独立 env map |

工作区声明只有一个落点：`sandboxSpec.env`，结构为 `{vars, secretRefs}`。
声明变化必须同批更新 `sandboxSpecHash`；不允许再建第二套「运行时环境」字段。

#### 2.2.1 唯一结果

- 实例未允许或列为保留键 → 工作区写入返回 400 `RUNTIME_ENV_KEY_NOT_ALLOWED`，不存在会话层回退。
- 工作区声明了允许键 → 工作区值覆盖实例默认值。
- 只有实例默认值 → 注入该默认值，来源记为 `instance-default`。
- Job 请求覆盖 → 只接受已声明的非敏感键；未声明键返回 400 `RUNTIME_ENV_KEY_NOT_DECLARED`。
- secret 键不可被请求覆盖；请求 env 不能放大实例 allowlist。
- 键名按 Windows 规则大小写不敏感；仅大小写不同的重复键返回 400 `RUNTIME_ENV_DUPLICATE_KEY`。
- 会话 v1 不新增 env map；执行 Job 时按引用继承工作区声明。

#### 2.2.2 读面与 secretRefs

`GET /api/v1/workspaces/{id}` 默认只回键名、来源与凭证引用标识。
只有 workspace owner/admin 显式传 `includeRuntimeEnvValues=true`，才返回非敏感 `vars` 值。
secret 值在任何角色、任何参数下都不回显。

`secretRefs` 只保存 `credentialId` 与 `field`，不保存值。解析在 Job 启动前由 CP 完成：

- 只允许引用本工作区的 `WORKSPACE` 凭证或 `INSTANCE` 凭证；`USER` 凭证返回 400 `RUNTIME_ENV_CREDENTIAL_OWNER_UNSUPPORTED`。
- 调用主体必须通过既有 `credential_use@credential:<id>` 判定；凭证必须为 `active`。
- 任一引用不可解析时，Job 在 spawn 前 fail-closed，不回退宿主环境，也不部分注入。
- 明文值不得进入数据库、`sandboxSpec`、API JSON、日志或异常文本。
- 审计只记键名、来源层与值指纹或长度。

## 3. ConfigService

`ConfigService` 的合法域集合是 `ConfigService.DOMAINS`（镜像 `ConfigPolicy.DOMAINS`）。
键的声明、类型、约束、默认值、层集合与可锁性只有一张表：`config_keys`，启动时由 `ConfigKeyRegistry` 加载。
`config-schemas/*.json` 只服务 UI codegen 与结构展示，不是写路径的第二套校验器。

理解 `ConfigService` 抓住五点：

- 域配置按层存储；读面返回该层原始值，effective 由解析顺序派生。
- 非 ADMIN 不能读 instance 层；`model-config` 对非 ADMIN 只投影三个模板键。
- 候选键来自 `config_keys` 的顶层键，配置锁页面据此生成清单。
- 写入审计记录变更前后摘要，不落密钥。
- 导入接受 JSONC：服务端先剥注释再按 JSON 解析，也接受纯 JSON。

### 3.1 主要域

| 域 | 内容 |
|---|---|
| `model-config` | Provider profile、默认 provider/model、模型参数与模板绑定 |
| `pricing` | 每 MTok 的输入、输出价格 |
| `approval-policy` | mode 与 askActionClasses |
| `agent-config` | run 并发、超时、工具输出上限与指令 |
| `agent-profile` | 用户显示的 Agent 名称 |
| `context-templates` | 上下文模板层声明（只读） |
| `embedding` | Embedding profile |
| `rag` | 切块与检索参数 |
| `user-preference` | 记忆注入、主题与语言 |
| `logging` | 日志级别与遥测开关 |
| `job-policy` | Job 默认与最长超时 |
| `multiuser-policy` | 实例级多用户配额 |
| `provider-egress` | Provider 出站白名单、回环与私网开关 |

### 3.2 特殊域

`ConfigPolicy.DOMAINS` 共 13 个；`UI_DOMAINS` 取其中 10 个，`agent-profile` 不在设置区。
其余 3 个（`context-templates`、`pricing`、`multiuser-policy`）是 service-only。

`agent-templates` **不是**配置域：模板 API 是 `/api/v1/agent-templates`。
向 `agent-config` 写 `presets` 或 `templates`，CP 返回 410 `AGENT_TEMPLATE_CONFIG_RETIRED`。

`context-templates` 是声明域，但通用配置面只读：写或清返回 410 `CONTEXT_TEMPLATE_CONFIG_RETIRED`。
模板契约见 [`spec/agent/agent-templates.md`](../../../spec/agent/agent-templates.md)。

`mcp` 域尚未存在；`mcp.toolAllowlist` 目前只是声明键（`ConfigKeyRegistry` 的 `DECLARED_ONLY_KEYS`）。
`skills` 也不是配置域：技能定义与绑定走 `/api/v1/skills`。

## 4. 配置锁

管理员可以锁定某个键。锁把该键锚定到实例层：effective 优先取实例层的锁定值，低层写入返回 409 `CONFIG_KEY_LOCKED`。

锁清单由 `config_keys` 的顶层键生成，再按 `lockability` 过滤。不可锁原因包括：

- `NO_SCHEMA`：键未在声明表登记。
- `SECRET_KEY`：密钥类键。
- `ENV_LOCKED`：键被 env overlay 映射。
- `WHOLE_UNIT`：整单元键，不能按叶锁。
- `INSTANCE_ONLY`：实例级键。
- `NOT_OVERRIDABLE`：声明为不可覆盖。

锁定与解锁都写审计。界面上的锁定面不渲染档位控件，只显示当前生效值与来源层，避免「能改但改不动」的假交互。
env 覆盖优先于锁；被 env 映射的键不可锁。

## 5. Agent readiness 与模型目录

Provider 连接 verify 到 `READY`、模型在目录中且具备 chat 能力，Agent 才会报 `llmReady=ready`；否则给出 `missing_credentials`、`unreachable` 或 `model_unavailable` 等降级值。
CP 解析不到可用模型时，聊天提交返回 409 `LLM_NOT_CONFIGURED`。

模型 catalog 的 `capability.tools` 是工具放行的唯一依据；没有证据时不得填 true。
模型目录按 apiType 分组；模型级差异由 provider 返回 400 兜底。

readiness 细节与 CP 侧消费见 DEV-013、DEV-014。

## 6. 排查顺序

配置不生效时按下面顺序查，避免在错误的通道里改值：

- 看来源与 env 锁定：`GET /api/v1/config/{domain}?includeMeta=true` 返回 `envOverridden`；env 命中时改 DB 不会生效。
- 看锁：`GET /api/v1/config-locks?domain={domain}`；写入被锁返回 409 `CONFIG_KEY_LOCKED`。
- 确认层：工作区路由用 `layer=workspace` 读本层；省略 layer 读合并生效值。
- 确认写入口：工作区键走 `/api/v1/workspaces/{workspaceId}/config/{domain}`；其他层走 `/api/v1/config/{layer}/{domain}`。
- 子进程缺变量时查 `sandboxSpec.env` 与 Job env，不查 `.env`。
