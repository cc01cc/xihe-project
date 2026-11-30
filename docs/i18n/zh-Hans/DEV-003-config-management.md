---
title: DEV-003 - 配置管理
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 3
status: active
created: 2026-05-28
updated: 2026-11-30
doc_type: architecture
---

# DEV-003: 配置管理

羲和里有两类“配置”，必须先分开理解：一类决定进程怎么启动，一类决定运行时行为。前者来自环境变量与 `.env` 链，后者由 `ConfigService` 按三层作用域保存和解析。把两者混在一起看，最容易出现“改了 `.env.local` 却不生效”或“明明给了 workspace 覆盖，实际仍读实例默认”的问题。

运行模式见 DEV-002，配置怎么被 Agent 消费见 DEV-013。

## 1. 三层所有权与解析顺序

运行时配置分三层，每层有明确的写者和作用范围：

| 层 | 谁写 | 作用范围 | 典型内容 |
|---|---|---|---|
| instance | ADMIN | 全实例 | Provider 默认、LLM profile、系统策略 |
| workspace | workspace owner | 单工作区 | 工作区覆盖、MCP、技能、上下文模板 |
| user | 本人 | 单用户 | 个人覆盖、个人连接 |

读取时按 `workspace → user → instance → built-in` 解析。注意：读面返回的是某一层的原始值，不等于合并后的 effective 结果；排查时先确认当前读的是哪一层。

`workspaceId` 的传递规则是路径形式优先，其次才看 `X-Workspace-Id`。两者冲突直接返回 400 `WORKSPACE_CONTEXT_CONFLICT`，不会先到先得。

## 2. 启动环境变量

启动阶段的 `.env` 链是 `.env` → `.env.$XIHE_ENV` → `.env.local`。OS 环境变量优先，并且永远不会被文件覆盖。

| 变量 | 用途 |
|---|---|
| `XIHE_ENV` | dev / staging / prod |
| `XIHE_STACK_ID` | 栈身份 |
| `XIHE_PG_PORT` / `XIHE_PG_DATABASE` | PostgreSQL |
| `XIHE_CP_DATASOURCE_*` | CP 数据源 |
| `XIHE_AGENT_API_TOKEN` / `XIHE_CP_API_TOKEN` | 服务间认证 |
| `XIHE_SEED_ADMIN` / `XIHE_DEV_ADMIN_PASSWORD` | 首跑建号 |
| `XIHE_SPRINGDOC_ENABLED` | 调试面 |
| `XIHE_CHECKPOINT_STORAGE` | git / dual / self |
| `XIHE_WORKSPACE_DOCKER_BACKEND` | 工作区 Docker 后端开关 |

密钥只从环境变量或 TTY 读取；不硬编码，不进 argv，不进日志。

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
| `llm-provider` | Provider profile 与默认身份 |
| `pricing` | 每 MTok 的输入、输出价格 |
| `approval-policy` | mode 与 askActionClasses |
| `agent-templates` | Agent 角色卡 |
| `context-templates` | 上下文模板修订 |
| `api-request-templates` | API 请求模板 |
| `embedding` | Embedding profile |
| `mcp` | MCP server 与工具别名 |
| `skills` | 技能定义与绑定 |
| `context-policy` | 压缩与摘要策略 |
| `agent-runtime` | run 并发与超时 |
| `sandbox` | 沙箱后端参数 |
| `ui` | UI 可配项 |
| `security` | 安全策略 |

### 3.2 特殊域

`api-request-templates` 没有 schema，由 service 整域承载。`ConfigService` 对该域整域转发，通用 schema 校验接不到它，因此修改时要靠 service 自身的校验与测试。

`agent-templates` 和 `context-templates` 是两个不同概念：前者是 Agent 角色卡，后者是上下文装配模板。路由和键名都必须区分，不能互相指代。

## 4. 配置锁

管理员可以锁定某层的某个键。锁住后，该层以下不能再覆盖。锁不是手写清单，而是由 `candidateKeys` 生成；锁定与解锁都要写审计。

界面上的锁死面不渲染档位控件，只显示当前生效值和来源层。这样用户不会看到“能改但改不动”的假交互。

## 5. Agent readiness 与模型目录

Provider 连接必须先 verify 到 `READY`，Agent 才会报 `llmReady`。未配置 LLM 时，聊天返回 503 `LLM_NOT_CONFIGURED`。

模型 catalog 的 `capability.tools` 是工具放行的唯一依据；没有证据时不得填 true。模型目录按 apiType 分组；模型级差异由 provider 返回 400 兜底。

readiness 细节与 CP 侧消费见 DEV-013、DEV-014。
