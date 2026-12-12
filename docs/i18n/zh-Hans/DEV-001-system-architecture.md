---
title: DEV-001 - 羲和系统架构
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 1
created: 2026-05-28
updated: 2026-11-30
status: active
doc_type: architecture
---

# DEV-001: 羲和系统架构

> 定位：5 分钟建立全系统心智模型——四类模块角色、两条流、协议边界。
> 读者：第一次接触 xh 的开发、测试与审查者。
> 读法：§1 认角色，§2 看两流，§3–§5 查跨模块契约。

> 不负责：模块端点、字段、错误码与排障步骤；这些归 DEV-010/013/014/015/016/017。
> 主权威：跨模块契约在 `spec/architecture/`、`spec/protocol/` 与一致性夹具；冲突时以专篇与 `spec/` 为准。

> 语言与框架名称描述当前参考装配，不是架构强制要求；语言可替换不等于数据库可替换，本阶段持久化契约仍是 PostgreSQL + pgvector。

## 1. 四类模块角色详解

四类模块围绕 CP 组织：UI 与 Agent 只与 CP 对话，Runtime 承接 Agent 的本地执行面，CP 兼作协议与数据中枢。

```mermaid
%%{init: {'theme': 'neutral'}}%%
flowchart LR
    UI["UI<br/>(人类操作)"] --> CP["Control Plane<br/>(管理层)"]
    AG["Agent<br/>(Agent 操作)"] --> CP
    CP --> RT["Runtime<br/>(基础设施)"]
    CP --> PG[("PostgreSQL")]
    AG -.-> LLM["LLM Providers<br/>(经 CP 调度)"]
```

分层与调用主线见上图；结构图与 Mermaid 的选型口径见 DEV-030 §6.1。

### 1.1. UI 模块 — 参考实现：Vue/TypeScript

职责：人类交互入口。

| 方面 | 选型 |
|------|------|
| 框架 / 语言 | Vue 3 + TypeScript（Composition API） |
| 包管理 / 构建 | pnpm / Vite 8 |
| 路由 / 状态 | Vue Router / Pinia + persistedstate |
| 组件 / 样式 | reka-ui + Tailwind CSS v4 |
| 图标 / 富文本 | @lucide/vue / remark + rehype + Shiki + KaTeX |
| 测试 / 规范 | Vitest + @vue/test-utils / oxlint |

通信边界：

- 只与 CP 对话：`fetch POST` 加持久 `EventSource` SSE，不直接调用 Agent 或 Runtime。
- 零系统调用：只做展示与输入采集。

### 1.2. Agent 模块 — 参考实现：Python / LangChain

职责：LLM 调用、多 Agent 编排、工具选择与规划决策。

chat 请求由 `ApiChatModel` 按模板渲染请求体，`ApiSender` 以 httpx 单次转发到 CP 的 `/internal/v1/llm/dispatch`。
CP 持有 provider 凭据与 base URL，再转发到 provider；转发是 single-attempt，不做 SDK 重建或自动重试（见 DEV-013 §2）。
本服务不直接持有 provider 凭据。

| 方面 | 选型 |
|------|------|
| 语言 / 包管理 | Python + uv |
| 编排 / LLM | LangChain + httpx + `ApiChatModel` / `ApiSender`（按 apiType 渲染，经 CP 代发） |
| 部署 / 边界 | 长驻后端服务；不碰文件系统 / Shell，只做“思考” |

LLM 出口：

- chat 与摘要：由 Agent 渲染请求体，经 CP `/internal/v1/llm/dispatch` 代发；这两条路径上 Agent 不持有 provider 凭据与 base URL，CP 对转发 body 只读。
- RAG embedding：按请求级租约在 Agent 内请求，见 DEV-013 §3。
- 出口约束：只保留 CP 代发这一条路，不做 direct / proxy 双模；usage 由 CP 自扫；Responses 协议统一用 `openai-responses`。
- 模板约束：MVP 不开放用户自定义 apiType；模板只能改请求体（bodySource + 变量绑定），改不了响应与流式形状。
- 审计：按发送侧记录，CP 转发对 body 只读。

关键能力：

- 经 CP 获取工具清单并决策；Agent 间支持委派、并行与结果合并。
- Event Sourcing 上下文：只消费 CP Context projection 读模型（由事件重建）的 `AgentContext` 快照。
- MCP 集成经 CP 单一入口。
- `AgentRunner` / `BaseAgentTool` / `EventAdapter` / `LLMProvider` 接口隔离实现。

详见 DEV-013。

### 1.3. Runtime 模块 — 参考实现：Rust

职责：Agent 的本地执行面，覆盖文件系统、Shell、命令、后台 Job、stdio MCP 会话、checkpoint 与远程 MCP 出网。参考实现为 Rust + cargo。

执行后端：Workspace 操作按 `ExecutionSpec.executionMode` 分三种后端。

- `docker`：容器内 `xihe-container-runtime --oneshot` 的 per-request exec。
- `windows-mxc`：宿主侧 MXC 受限沙盒，`wxc-exec` 加 policy 的 `readwritePaths` 和 `readonlyPaths`。
- `windows-host`：宿主直连，仅路径守卫，`canIsolateFilesystem=false`。

三者共用 `WorkspaceExecutionRouter` 与 `SandboxBackend` 接缝，消费方按能力声明分支；缺失能力显式返回 `UNSUPPORTED`，不静默回退（见 DEV-031）。

`docker` 后端当前不可用：CP 侧 `XIHE_WORKSPACE_DOCKER_BACKEND` 默认 disabled，以 `409/503 BACKEND_DISABLED` fail-closed（见 DEV-031 §7）。
Strict、Coding、Isolated 三 profile 只作用于 docker 路径；`sandbox.rs` 的 `SecurityProfile` 由 docker 容器创建消费（见 DEV-015）。

跨后端约束：

| 约束 | 说明 |
|------|------|
| 无静默回退 | 后端不可用或未知 workspace 显式失败（`UNSUPPORTED` / `BACKEND_DISABLED`），不自动降级到宿主 |
| 无旁路通道 | 无 HTTP container-runtime 通道、instance token 或长驻 worker |
| 隔离按后端分级 | 按后端声明的能力执行，见下 |

隔离按后端分级：`docker` 用 namespace / cgroup / seccomp 加 `network_mode` none/bridge，不发布端口；
`windows-mxc` 用 `wxc-exec` policy 的路径白名单；`windows-host` 为 `canIsolateFilesystem=false`，只做路径守卫。
容器内 `exec attach` 本身是认证边界。

四个 binary：

| Binary | 角色 |
|--------|------|
| `xihe-runtime` | Gateway 主进程 + MCP server |
| `xihe-container-runtime` | 容器内执行器（`--oneshot` 单帧 EOF） |
| `xihe-stdio-fixture` | 测试用 stdio 回显进程（非产品 binary） |
| `xihe-plugin-fixture` | 插件工艺样本，只给 `tests/plugin_runner_test.rs` 用（不是产品插件） |

stdio MCP 由 Runtime 以宿主子进程运行；`docker` 模式不启动 stdio MCP（见 DEV-016 §7）。

CP → Runtime REST 端点由 Axum 注册；业务路由前缀 `/internal/v1/runtime/`。完整路由表见 `packages/runtime/src/main.rs` 的 `build_app_router`。

| 用途 | 方法 | 路径 |
|------|------|------|
| 创建 / 删除 workspace | POST | `workspaces` / `workspaces/delete` |
| workspace 状态 / 物化 / 释放 / 导入 | GET / POST | `workspaces/{ws_id}/{status,materialize,release,imports}` |
| MCP 调用 | any / POST | `workspaces/{ws_id}/mcp`、`workspaces/{ws_id}/mcp/stdio/{server_id}`、`remote-mcp/{workspace_id}/{server_id}/call` |
| MCP 会话管理 | GET / DELETE | `workspaces/{ws_id}/mcp/servers`、`workspaces/{ws_id}/mcp/servers/{server_id}` |
| 文件操作 | POST（body 传参） | `files/{read,list,delete,mkdir,stat,search}` |
| 文件写入 | POST（二进制，路径参数） | `files/write/{*path}` |
| checkpoint / git / jobs | POST / GET | `checkpoints/*`、`git-status` / `git-diff` / `git-log` / `git-facts`、`jobs/{start,status,output,cancel,cleanup,capabilities}` |
| 能力探针 / 诊断 | POST / GET | `capabilities/direct-attach/probe`、`diagnostics` |
| 健康 | GET | `/health`、`/ready` |

- MCP 调用分三类：系统工具走 `workspaces/{ws_id}/mcp`，stdio 会话走 `workspaces/{ws_id}/mcp/stdio/{server_id}`，host 出网走 `remote-mcp/{workspace_id}/{server_id}/call`。
- MCP 会话管理：`workspaces/{ws_id}/mcp/servers` 返回会话快照，`workspaces/{ws_id}/mcp/servers/{server_id}` 停单个会话。

MCP 工具（rmcp `#[tool]`，`main.rs` 共 23 个）：

| 组 | 工具 |
|----|------|
| 文件 | read_file、read_file_range、write_file、list_directory、get_file_info、mkdir、delete_file、delete_directory、move_file、copy_file、edit_file、apply_patch |
| 检索 | glob、grep、extract_pdf_text、web_fetch |
| 命令 | execute_command、read_command_output、watch_directory |
| 后台 | start_background_process、list_background_processes、get_background_process、cancel_background_process |

### 1.4. Control Plane 模块 — 系统核心（参考实现）

职责：路由、权限控制、数据加工、状态广播、会话管理与统一配置管理。

Control Plane 契约与语言无关，正文位于 `spec/`。
Java + Spring Boot 是主线，也是安装器使用的参考实现。

Go 与 MoonBit 实现消费同一套 HTTP、认证、事件与持久化夹具，属于部分研究轨，尚未达到生产等价替代。
下表的选型描述当前参考装配，不是架构强制的语言要求。

| 方面 | 选型 |
|------|------|
| 参考实现 | Java 25 + Spring Boot（主线）；GraalVM native 为实验产物 |
| 构建 | Maven |
| 能力 | 聊天中转 + MCP 反向代理 + 权限裁决 + 审计 |
| 协议 | HTTP/SSE + MCP Streamable HTTP 三通道 |
| 配置 | ConfigService 三层作用域 instance / workspace / user（见 DEV-003） |
| 约束 | **不做模块专属业务逻辑** |

CP 三通道：

| 通道 | 契约 |
|------|------|
| 聊天 | `POST /api/v1/chat` 加持久 `GET /api/v1/events?sessionId=` |
| MCP 反向代理 | `POST /api/v1/mcp` |
| 状态分发 | Runtime notification → UI SSE / Agent 透传 |

- 聊天：单会话单活 emitter 加 generation；`done` 只结束 run；`heartbeat` 每 15 秒；并发上限满才返回 `409 CHAT_IN_PROGRESS`。
- MCP 反向代理：认证 + tool-name 路由 + 三层转发。
- 状态分发：Runtime notification 经 CP 分发到 UI SSE，或透传给 Agent。

详见 DEV-014。

### 1.5. 通信协议总结

| 协议 | 用途 | 链路 | 关键契约 |
|------|------|------|----------|
| 持久 SSE + `POST /api/v1/chat` | 聊天 | UI ↔ CP ↔ Agent | 单活 emitter + generation |
| MCP Streamable HTTP | Agent 工具调用 | Agent → CP → Runtime / 外部 | tool-name 路由 |
| MCP notification | 状态同步 | Runtime → CP → UI / Agent | 无响应 |
| HTTP (REST) | 文件操作、上传与管理 | UI → CP → Runtime | 二进制直传 |

- 聊天：`GET /api/v1/events?sessionId=` 建会话长连接；`token` 增量推送，`done` 结束当前 run 但保留 SSE；同会话并发上限 `maxConcurrentRunsPerSession`（默认 2）。
- MCP：JSON-RPC over HTTP，经 CP 反代，Agent 只认 CP 一个入口。
- 通知：Runtime 发出，经 CP 分发到 UI 或 Agent，无响应预期。
- REST：`/internal/v1/runtime/...`，二进制直传。

MVP 不引入消息队列或 WS 网关等额外基础设施；集群扩展再按需加消息中间件。

### 1.6. 设计备注

- **统一 MCP 反向代理**：Agent 的全部 MCP 调用指向 CP 单一入口，CP 按工具名前缀路由后端；Agent 不感知后端分布。
- **工具名命名空间**：`ToolNameRewriter` 给冲突的新工具加 `serverId__` 前缀（`read_file` ↔ `serverId__read_file`）；系统工具保留原名，无冲突零改名；映射落盘后永不晋升（见 DEV-016）。
- **工具自发现**：Runtime 经标准 `tools/list` 暴露 Schema，Agent 经 CP 自动发现，零手动同步。
- **零 MCP SDK 依赖（CP 侧）**：CP 是纯 HTTP 反代，直接解析 JSON-RPC 做权限检查与改写。

## 2. 两流模型

1. **指令流**：RPC 模式，request → execute → response；响应可以一次性，也可以流式（逐 token / 实时 stdout）。
2. **状态流**：异步广播，无响应预期，一对多经 CP 分发。

```mermaid
%%{init: {'theme': 'neutral'}}%%
sequenceDiagram
  participant Human
  participant UI as UI (Vue)
  participant CP as Control Plane
  participant Agent as Agent (Python)
  participant RT as Runtime (Rust)

  Note over Human,RT: 场景 A: 聊天消息流 — 持久会话 SSE
  UI->>CP: GET /api/v1/events?sessionId=xxx (会话级持久 SSE, heartbeat 15s)
  Human->>UI: 输入消息 #1
  UI->>CP: POST /api/v1/chat {sessionId, branchId, content} (202 + runId)
  CP->>Agent: POST /internal/v1/agent/chat {stream:true, X-Request-Id, X-Chat-Run-Id}
  Agent-->>CP: SSE stream (多个 token chunk, streaming=True)
  CP-->>UI: SSE event: token (×n) → done (仅结束 run, SSE 保留)
  Human->>UI: 输入消息 #2 (同一连接复用, 无需重建 SSE)

  Note over Human,RT: 场景 B: 工具调用 (Agent → CP → RT, MCP 反向代理)
  Agent->>CP: MCP tools/call (JSON-RPC over HTTP)
  CP->>CP: 提取工具名 → 权限检查 → 请求改写
  CP->>RT: 转发改写后请求（按 executionMode：docker per-request exec / windows-mxc / windows-host）
  RT->>CP: MCP 响应
  CP->>Agent: MCP 响应

  Note over Human,RT: 场景 C: 文件操作 (UI → CP → Runtime via REST)
  Human->>UI: 打开/上传文件
  UI->>CP: REST POST /api/v1/...
  CP->>RT: REST POST /internal/v1/runtime/workspaces/{ws_id}/files/...
  RT->>CP: REST 响应
  CP->>UI: REST 响应
```

状态流的链路是：Runtime 或 Workspace storage watcher → CP 的
`POST /internal/v1/runtime/workspaces/{workspaceId}/events` → UI 的 Workspace SSE
`GET /api/v1/workspaces/{workspaceId}/events`。

ChatRun 独立走 Session SSE `GET /api/v1/events?sessionId=`；文件正文与目录树走 HTTP 或 MCP，不进入事件流。

## 3. 统一 Session 与附件（摘要，详见 DEV-017）

chat 与 workspace 可以在同一工作界面协作，但 Workspace 是独立资源，Session 只是可选绑定与上下文层。

- Chat 用 `/chat/:sessionId`，Workspace 用 `/workspace/:workspaceId`。
- Workspace 可以没有 Session；需要聊天时再选择或创建绑定该 Workspace 的 Session。
- `useSessionStore` 承载服务端 Session 数据的 UI 本地视图；`useChatStore` / `useWorkspaceStore` 是视图层状态。
- 附件持久化到后端 Session 专属空间（`{base}/{sessionId}/{fileId}`），刷新后仍可渲染。

## 4. 远程 MCP 与 OAuth 边界（摘要，详见 DEV-016/DEV-014）

- UI 发起 Authorization Code + PKCE。
- CP 保存加密 refresh token，按 user / workspace / server 发短期 access token。
- Agent 只连 CP logical MCP endpoint；Runtime host-side connector 负责远程 MCP 出网；workspace sandbox 不直接出网。
- Fake OAuth / Fake MCP 只作真实 integration / E2E fixture。

## 5. ChatRun 与工具边界（摘要，详见 DEV-013/DEV-014）

- `POST /api/v1/chat` 是唯一聊天提交入口。
- `GET /api/v1/events?sessionId=` 是会话级持久 SSE；`done` 只结束当前 run。
- CP 在 gate 通过后持久化 `ChatRun` 与 user `Message`，以 `(userId, sessionId, Idempotency-Key)` 幂等。
- request hash 含所选 `branchId`，由 Run 与 Message 固化；`Message.runId` 关联 durable terminal outcome。
- `success`、`error`、`partial`、`ambiguous` 是不同终态。
- 连接断开且无法证明 provider 未执行时为 `ambiguous`，禁止自动 retry；人工确认后使用新 idempotency key。
- UI 只在首个 token / reasoning / artifact 后创建 assistant bubble；空失败不会留下 ghost row。
- 错误同时有 inline 状态和 Toast。
- CP 按会话所在工作区推导 `toolMode`：无工作区会话为 `none`，工作区会话恒为 `workspace`；Run 冻结该值。
- 外部 MCP / Skill 授予为空只表示零个外部工具，不关闭内置文件 / 命令工具面。
- Agent MCP client 不跨 workspace 复用；无法隔离时 fail-fast。
