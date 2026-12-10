---
title: DEV-003 - 配置管理
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 3
status: active
created: 2026-05-28
updated: 2026-12-11
doc_type: architecture
---

# DEV-003: 配置管理

羲和里有两类“配置”，必须先分开理解：一类决定进程怎么启动，一类决定运行时行为。
前者来自环境变量与 `.env` 链，后者由 `ConfigService` 按作用域保存和解析。
把两者混在一起看，最容易出现“改了 `.env.local` 却不生效”或“明明给了 workspace 覆盖，实际仍读实例默认”的问题。

运行模式见 DEV-002，配置怎么被 Agent 消费见 DEV-013。

## 1. 配置层所有权与解析顺序

运行时配置分四层，每层有明确的写者和作用范围：

| 层 | 谁写 | 作用范围 | 典型内容 |
|---|---|---|---|
| instance | ADMIN | 全实例 | Provider 默认、LLM profile、系统策略 |
| workspace-default | ADMIN | 全实例共享默认 | 无显式工作区覆盖时的行为域默认 |
| workspace | workspace owner | 单工作区 | 工作区覆盖、MCP、技能、上下文模板 |
| user | 本人 | 单用户 | 个人覆盖、个人连接 |

读取时按 `workspace → workspace-default → user → instance → built-in` 解析。
读面返回的是某一层的原始值，不等于合并后的 effective 结果；排查时先确认当前读的是哪一层。

配置键按继承语义分为五类：scalar、collection、whole-unit、guardrail、session-only。
scalar 与 collection 按键继承，whole-unit 只取首个已定义层的完整文档，不做字段合并。
guardrail 只存在于实例层，低层只能表达期望值，不能放宽实例硬边界。
session-only 进入 Session 快照；只有声明为 `session_overridable` 的键才可保存 Session 期望值。
Session 面是运行时子集，不是所有声明键：
`approval-policy.mode` 与 `askActionClasses` 属于上层审批策略，Session 最终模式只写 `sessions.approval_mode`（`POST /policy/mode`）。
`context-templates.*` 是创建/解析期绑定；`agent-config.defaultParticipants` 与 `defaultAgentPrincipalId` 是创建期 roster/默认值；
`model-config.templates`、`connectionDefaultTemplates`、`providerModelBindings` 是请求模板绑定；
`rag.*` 由 CP 检索侧从 `ConfigService` 读取。以上键均不进 Session 快照，也不可经会话配置面写入。
完整域矩阵与 `context-templates` 的 workspace-default 落点见
[`spec/configuration/layer-matrix.md`](../../../spec/configuration/layer-matrix.md)。

`ConfigKeyRegistry` 启动时执行矩阵一致性检查：
同一顶层单元的嵌套声明必须在层集合与 Session 标志上一致；
`session_overridable` 必须带 `session_surface`；
实例层 guardrail 不得可被 Session 覆盖。

### 1.1 会话配置编辑器只展示 Run 消费面

会话配置页不等于 `session_surface` 全集；UI 只渲染 `RunConfigPayload` 实际投影的键。

- `model-config` 只开放 `defaults`、`models`、`modelParams` 三个运行时单元。
- `agent-config` 只开放 Run 预算、循环阈值、provider 审计与指纹、supervisor 开关。
- `rag` 不在当前 Run 投影面内，因此不进入会话编辑器。
- `approval-policy.mode` 不进入会话编辑器；真源是 `POST /api/v1/policy/mode`。
- `context-templates.*`、`job-policy.*`、`mcp.*` 不进入会话编辑器。
- `agent-config.defaultParticipants` / `defaultAgentPrincipalId` 是创建期事实，不属于会话运行配置。
- `model-config.templates` / `connectionDefaultTemplates` / `providerModelBindings` 由模板解析链承接，不属于会话运行参数。
- `context-templates` 的 `tool_definitions` 组件已删除（task-2231）：它没有 producer、没有生产渲染调用，写回 schema 会被 400 拒绝。

### 1.2 工作区配置走工作区作用域路由

per-workspace 配置不再走全局 `/api/v1/config/...` 路由；它只挂在工作区资源下：

| 操作 | 路由 | 说明 |
|---|---|---|
| 读本工作区行集 | `GET /api/v1/workspaces/{workspaceId}/config/{domain}?layer=workspace` | 工作区身份来自 path |
| 读合并生效值 | `GET /api/v1/workspaces/{workspaceId}/config/{domain}` | 省略 layer；`layer=merged` 等价 |
| 读键元数据 | `GET /api/v1/workspaces/{workspaceId}/config/{domain}/meta` | 无值，只回 provenance |
| 写一层键 | `PUT /api/v1/workspaces/{workspaceId}/config/{domain}` | 只 upsert 请求体中的键 |
| 清一个键 | `DELETE /api/v1/workspaces/{workspaceId}/config/{domain}/{key}` | 清后回落到下一层 |

workspace id 只从 path 取，`X-Workspace-Id` 不参与该路由的行选择。
非成员保持 404/`WORKSPACE_NOT_FOUND` 语义；成员写权限按 `WRITE_WORKSPACE_CONTENT` 原子判定。
全局 `GET/PUT /api/v1/config/{domain}` 不再接受 `layer=workspace`；读会返回 400 `INVALID_LAYER`。

`workspaceId` 的传递规则是路径形式优先，其次才看 `X-Workspace-Id`。
两者冲突直接返回 400 `WORKSPACE_CONTEXT_CONFLICT`，不会先到先得。

## 2. 启动环境变量

启动阶段的 `.env` 链是 `.env` → `.env.$XIHE_ENV` → `.env.local`。OS 环境变量优先，并且永远不会被文件覆盖。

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
| `XIHE_CHECKPOINT_STORAGE` | git / dual / self |
| `XIHE_WORKSPACE_DOCKER_BACKEND` | 工作区 Docker 后端开关 |

密钥只从环境变量或 TTY 读取；不硬编码，不进 argv，不进日志。

### 2.1 运行时 env 注入不是配置来源

“环境变量”在羲和有五个互不相通的入口。把任意一个当成另一个，都会出现越权注入或“明明配了却不生效”。

| 概念 | 谁写 | 作用对象 | 关键约束 |
|---|---|---|---|
| 启动环境变量 | 部署者 | CP / Agent / Runtime 进程 | `.env` 链；OS 变量优先；与工作区无关 |
| 配置 env overlay | 部署者 | 配置键的解析值 | `source=env` 仅是配置来源 |
| 工作区运行时 env | 工作区 owner/admin | Job 与子进程 | `vars` 非敏感；`secretRefs` 只存引用 |
| Job env | Job 调用方 | 单次 Job | 只覆盖已声明的非敏感键 |
| stdio MCP / plugin env | MCP 配置 / 插件 spec | MCP server / 插件进程 | 独立生命周期；stdio MCP v1 拒绝 env |

`ConfigService` 的 `source=env` 永远不是“子进程会继承这个变量”的证据。
排查子进程缺变量时，先看工作区运行时 env 声明和 Job 覆盖，不要看 `.env`。
stdio MCP 与 plugin 的边界见 DEV-016 与 DEV-031。

### 2.2 运行时 env 的三层模型

| 层 | 能写什么 | 不能写什么 |
|---|---|---|
| instance | 允许键、默认值、保留键、上限 | 任何工作区值 |
| workspace | `vars` 非敏感键值、`secretRefs` | 实例未允许的键、secret 明文 |
| session（v1） | 只继承工作区声明 | 独立 env map |

工作区声明只有一个落点：`sandboxSpec.env`，结构为 `{vars, secretRefs}`。
声明变化必须同批更新 `sandboxSpecHash`；不允许再建第二套“运行时环境”字段。

#### 2.2.1 唯一结果

- 实例未允许或列为保留键 → 工作区写入返回 400 `RUNTIME_ENV_KEY_NOT_ALLOWED`，不存在会话层回退。
- 工作区声明了允许键 → 工作区值覆盖实例默认值。
- 只有实例默认值 → 注入该默认值，来源记为 `instance-default`。
- Job 请求覆盖 → 只接受已声明的非敏感键；未声明键返回 400 `RUNTIME_ENV_KEY_NOT_DECLARED`。
- secret 键不可被请求覆盖；请求 env 不能放大实例 allowlist。
- 键名按 Windows 规则大小写不敏感；仅大小写不同的重复键返回 400 `RUNTIME_ENV_DUPLICATE_KEY`。
- 会话 v1 不新增 env map；执行 Job 时按引用继承工作区声明。
- 未来若允许会话覆盖，只能取实例允许键的子集，并冻结进会话配置快照。

#### 2.2.2 读面与 secretRefs

`GET /api/v1/workspaces/{id}` 默认只回键名、来源与凭证引用标识。
只有 workspace owner/admin 显式传 `includeRuntimeEnvValues=true`，才返回非敏感 `vars` 值。
secret 值在任何角色、任何参数下都不回显。

`secretRefs` 只保存 `credentialId` 与 `field`，不保存值。解析在 Job 启动前由 CP 完成：

- 只允许引用本工作区的 `WORKSPACE` 凭证或 `INSTANCE` 凭证；`USER` 凭证返回 400 `RUNTIME_ENV_CREDENTIAL_OWNER_UNSUPPORTED`。
- 调用主体必须通过既有 `credential_use@credential:<id>` 判定；凭证必须为 `active`。
- 任一引用不可解析时，Job 在 spawn 前 fail-closed，不回退宿主环境，也不部分注入。
- 明文值不得进入数据库、`sandboxSpec`、API JSON、日志、异常文本或卡面。
- 审计只记键名、来源层与值指纹或长度。

## 3. ConfigService

合法域集合的唯一权威是 `ConfigService.DOMAINS`，schema 只是可选的校验件。理解时抓住五点：

- 域配置按层存储，读面返回该层原始值，effective 由解析顺序派生。
- 非 ADMIN 读 instance 层返回 403。
- 候选键由 schema 或域 service 推导，用于配置锁。
- 写入审计记录变更前后摘要，不落密钥。
- 导入接受纯 JSON；JSONC 必须先剥注释。

### 3.1 主要域

| 域 | 内容 |
|---|---|
| `model-config` | Provider profile、默认身份、模型参数与模板绑定（task-1411 合并域） |
| `pricing` | 每 MTok 的输入、输出价格 |
| `approval-policy` | mode 与 askActionClasses |
| `agent-config` | run 并发、超时、工具输出上限与指令（task-1411 合并域） |
| `agent-profile` | 用户显示的 Agent 名称 |
| `context-templates` | 上下文模板修订 |
| `embedding` | Embedding profile |
| `rag` | 切块与检索参数 |
| `user-preference` | 记忆注入、主题与语言 |
| `logging` | 日志级别与遥测开关 |
| `job-policy` | Job 默认与最长超时 |
| `multiuser-policy` | 实例级多用户配额 |

### 3.2 特殊域

域表以 `ConfigPolicy.DOMAINS` 为准（12 个）。schema 是可选校验件，缺失的域由 service 自身校验与测试兜底。

`agent-templates` **不是**配置域：模板已迁到独立 API `/api/v1/agent-templates`。
对 `agent-config` 写已退役的模板键，CP 返回 `410 AGENT_TEMPLATE_CONFIG_RETIRED`。
`context-templates` 仍是配置域，负责上下文装配模板；两者路由与键名都必须区分。
模板契约见 [`spec/agent/agent-templates.md`](../../../spec/agent/agent-templates.md)。

`mcp` 域尚未存在；`mcp.toolAllowlist` 目前只是声明键（`ConfigKeyRegistry` 的 `DECLARED_ONLY_KEYS`）。
`skills` 也不是配置域：技能定义与绑定走 `/api/v1/skills`。

## 4. 配置锁

管理员可以锁定某层的某个键。锁住后，该层以下不能再覆盖。锁不是手写清单，而是由 `candidateKeys` 生成；锁定与解锁都要写审计。

界面上的锁死面不渲染档位控件，只显示当前生效值和来源层。这样用户不会看到“能改但改不动”的假交互。

## 5. Agent readiness 与模型目录

Provider 连接必须先 verify 到 `READY`，Agent 才会报 `llmReady`。未配置 LLM 时，聊天返回 503 `LLM_NOT_CONFIGURED`。

模型 catalog 的 `capability.tools` 是工具放行的唯一依据；没有证据时不得填 true。模型目录按 apiType 分组；模型级差异由 provider 返回 400 兜底。

readiness 细节与 CP 侧消费见 DEV-013、DEV-014。
