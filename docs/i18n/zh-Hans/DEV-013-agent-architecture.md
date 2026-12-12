---
title: DEV-013 - Agent 架构
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 13
status: active
created: 2026-08-20
updated: 2026-12-12
doc_type: architecture
---

# DEV-013: Agent 架构

> 定位：Agent 服务的接口、上下文、工具适配与恢复边界。
> CP 如何调用 Agent 见 DEV-014；MCP 端到端见 DEV-016。

## 1. 职责

Agent 是 Python 3.12 加 LangChain/LangGraph 服务。它负责“怎么思考”，不负责“怎么出网”。

- 接收 CP 发来的 chat 请求，装配上下文。
- 按 apiType 渲染 LLM 请求。
- 执行工具调用循环。
- 把 token、工具事件与终态回传 CP。

Agent 不持有 Provider 凭据，也不直连 Provider。它把渲染好的 body 发到 CP 的 `/internal/v1/llm/dispatch`，由 CP 代发。

凭据、endpoint 与出网审计因此都留在 CP 一侧。

## 2. 接口

Agent 只面向服务间调用，不直接面对 UI。下表既有 Agent 提供的路由，也有它调用的 CP 路由。

| 接口 | 调用者 | 用途 |
|---|---|---|
| `POST /internal/v1/agent/chat` | CP | 主聊天入口，SSE 回流 |
| `POST /internal/v1/llm/dispatch` | Agent | 由 CP 转发 LLM 请求 |
| `GET /internal/v1/agent/health` | CP | readiness 与版本 |
| `POST /internal/v1/agent/user-question/respond` | CP | 回送用户问答 |

表中 `/internal/v1/llm/dispatch` 由 CP 提供、Agent 调用；其余三条由 Agent 提供。

所有服务间调用使用 Bearer。自有 JSON 用 camelCase，错误统一用 Problem Details。

## 3. 上下文

### 3.1 组成

上下文按固定槽位拼装，每个槽有明确来源。

| 槽 | 来源 | 作用 |
|---|---|---|
| `system` | API Request 模板 + 模板快照 | 固定指令与组件 |
| `conversation_history` | Session 可见消息 | 结构化 splice |
| `tools` | 插件目录 run 快照 | 工具声明 |
| `rag_context` | RAG 检索 | 文档片段 |
| `skill_catalog` | 技能快照 | 技能清单 |
| `agent_memory` | 主体记忆 | 长期事实 |
| `env` | Runtime 事实 | 仓库与环境状态 |

合并规则有三条：

- 组件类型取并集。
- 同一类型以模板优先。
- 输出顺序稳定。

### 3.2 上下文事件

Agent 把上下文变化写成事件，CP 读模型再投影成快照。恢复时从 durable 事件重建，不依赖进程内内存。

- 事件按 session 加 sequence 追加。
- projection 按 `session + branch + type` 唯一。
- 压缩摘要只写进 SUM（`epoch.system_messages`）；prune 用 placeholder 替换正文。
- keep-recent 窗口首条不得是 tool 消息；同 call id 重投 first-wins。

### 3.3 Source 刷新

上下文源不是每次都从零抓取。CP 的 `RuntimeContextSourceClient.readAgents` 读已声明 root 下的 `AGENTS.md`（L1 规则层），返回三态：

- `CONTENT`：读到内容；空串是合法空文件。
- `ABSENT`：合法缺失，记 `missing`。
- `ERROR`：读失败。

失败再按 HTTP 形状分两类：

- 传输失败或 5xx 记 `unavailable`。
- 4xx 或畸形 200 记 `failed`。

重试最多一次，且只对传输失败与 5xx 重试。

`unavailable` 或 `failed` 时，本轮不注入 L1；`missing` 是合法空。L1 没有 last-known-good。

env 事实每 run 刷新。`unavailable` 时保留 last-known-good 内容，但把状态翻成不可用。

## 4. 工具与编排

### 4.1 工具面

工具调用不是“Agent 想调就调”，工具面由 CP 决定。

- 工具到 actionClass 的映射由 CP 的 `ToolFaceRegistry` 决定，Agent 不自造词表。
- 插件目录在 run admission 时冻结；run 中 attach 或 detach 不影响本轮。
- 外部 MCP server 作为通道资源追加 `mcp:<serverId>`，与对象资源同时求值。

### 4.2 主体与派发

Agent 不信任请求自带的主体。主体链从 durable session、run、invocation 派生；缺环或成环都 fail-closed。

- `spawn_agent` 是 CP 侧的逻辑工具，Agent 不直调 internal spawn route。
- 会话身份由 `session_participants` 承载。
- 工具、Skill 与凭据由 `session_grants` 按 Agent 授予。
- Run admission 把授权冻结到 `chat_run_grants`，越界返回专用 403。
- 运行时只读冻结文档，不再读 Session 的当前授权。

### 4.3 审批与拒绝

授权拒绝发生在派发前：不建 invocation，不起 attempt，也不建 approval。

pre-dispatch 拒绝仍返回 HTTP 200，正文是工具结果信封：`isError` 为 `true`，错误码在 `structuredContent.code`。

码表是已知码集合，不是白名单。形状合规的未知码必须原样显示。

## 5. 恢复与诊断

Run 的最终裁判权在 CP，不在 Agent。多个组件都能报状态，但只有 CP 写终态。

- 崩溃恢复把遗留非终态收敛为 `cancelled` 或 `ambiguous`。
- Runtime 不可达时，dispatch attempt 落 `unknown`，保留追偿。
- 诊断只输出白名单状态字段，不打印原始日志或凭据。

## 6. 文件地图

| 路径 | 内容 |
|---|---|
| `src/xihe_agent/interfaces/` | HTTP 与内部接口 |
| `src/xihe_agent/agent_runner/` | run 生命周期 |
| `src/xihe_agent/context/` | 上下文装配与投影 |
| `src/xihe_agent/tools/` | 工具适配 |
| `src/xihe_agent/llm/` | LLM 请求渲染与回退 |
| `src/xihe_agent/rag/` | 检索适配 |
| `src/xihe_agent/registry/` | 能力与目录 |
