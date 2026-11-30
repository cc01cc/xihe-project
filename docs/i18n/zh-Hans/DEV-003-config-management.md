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

> 定位：环境变量、运行时配置、配置层级与写入规则。
> 运行模式见 DEV-002；配置如何被 Agent 消费见 DEV-013。

## 1. 三层所有权

| 层 | 谁写 | 作用范围 | 典型内容 |
|---|---|---|---|
| instance | ADMIN | 全实例 | Provider 默认、LLM profile、系统策略 |
| workspace | workspace owner | 单工作区 | 工作区覆盖、MCP、技能、上下文模板 |
| user | 本人 | 单用户 | 个人覆盖、个人连接 |

读取按 `workspace → user → instance → built-in` 顺序解析；
显式层不等于合并后的 effective 读面。

`workspaceId` 的传递规则：路径形式优先，其次 `X-Workspace-Id`；
两者冲突返回 400 `WORKSPACE_CONTEXT_CONFLICT`，不做先到先得。

## 2. 启动环境变量

`.env` 链：`.env` → `.env.$XIHE_ENV` → `.env.local`。
OS 环境变量优先且永不被文件覆盖。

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
| `XIHE_WORKSPACE_DOCKER_BACKEND` | 工作区 docker 后端开关 |

密钥只从环境变量或 TTY 读取；不硬编码、不进 argv、不进日志。

## 3. ConfigService

合法域集合的权威是 `ConfigService.DOMAINS`；schema 只是可选校验件。

- 域配置按层存储，读面返回该层原始值；effective 由解析顺序派生。
- 非 ADMIN 读 instance 层 403。
- 候选键由 schema 或域 service 推导，用于配置锁。
- 写入审计记录变更前后摘要，不落密钥。
- 导入接受纯 JSON；JSONC 需先剥注释。

### 3.1 主要域

| 域 | 内容 |
|---|---|
| `llm-provider` | Provider profile 与默认身份 |
| `pricing` | 每 MTok 的输入/输出价格 |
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

`api-request-templates` 没有 schema，由 service 整域承载；
`ConfigService` 对该域整域转发，通用 schema 校验接不到。

`agent-templates` 与 `context-templates` 是不同概念：
前者是 Agent 角色卡，后者是上下文装配模板。路由与键名必须区分。

## 4. 配置锁

管理员可锁定某层某个键，锁住后该层以下不能再覆盖。

- 锁由 `candidateKeys` 生成，不靠手写清单。
- 锁定与解锁写审计。
- 锁死面不渲染档位控件；前端只显示当前生效值与来源层。

## 5. Agent readiness 与模型目录

- Provider 连接必须先 verify 到 `READY`，Agent 才报 `llmReady`。
- 未配置 LLM 时，聊天返回 503 `LLM_NOT_CONFIGURED`。
- catalog 的 `capability.tools` 是工具放行唯一依据；缺证据不填 true。
- 模型目录按 apiType 分组；模型级差异走 provider 400 兜底。

readiness 细节与 CP 消费见 DEV-013、DEV-014。
