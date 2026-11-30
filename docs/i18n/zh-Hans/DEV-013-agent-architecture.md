---
title: DEV-013 - Agent 架构
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 13
status: active
created: 2026-08-20
updated: 2026-11-30
doc_type: architecture
---

# DEV-013: Agent 架构

> 定位：Agent 服务的接口、上下文、工具适配与恢复边界。
> CP 如何调用 Agent 见 DEV-014；MCP 端到端见 DEV-016。

## 1. 职责

Agent 是 Python 3.12 + LangChain/LangGraph 服务：

- 接收 CP 发来的 chat 请求；
- 装配上下文并按 apiType 渲染 LLM 请求；
- 执行工具调用循环；
- 把 token、工具事件与终态回传给 CP。

Agent 不直接持 Provider 凭据。LLM 出网由 CP 代发：
Agent 只把渲染好的 body 发到 `/internal/v1/llm/dispatch`。

## 2. 接口

| 接口 | 调用者 | 用途 |
|---|---|---|
| `POST /internal/v1/agent/chat` | CP | 主聊天入口，SSE 回流 |
| `POST /internal/v1/llm/dispatch` | Agent | 由 CP 转发 LLM 请求 |
| `GET /internal/v1/agent/health` | CP | readiness 与版本 |
| `POST /internal/v1/agent/user-question/respond` | CP | 回送用户问答 |

所有服务间调用使用 Bearer；自有 JSON 用 camelCase + Problem Details。

## 3. 上下文

### 3.1 组成

| 槽 | 来源 | 作用 |
|---|---|---|
| `system` | API Request 模板 + 模板快照 | 固定指令与组件 |
| `conversation_history` | Session 可见消息 | 结构化 splice |
| `tools` | 插件目录 run 快照 | 工具声明 |
| `rag_context` | RAG 检索 | 文档片段 |
| `skill_catalog` | 技能快照 | 技能清单 |
| `agent_memory` | 主体记忆 | 长期事实 |
| `env` | Runtime 事实 | 仓库与环境状态 |

合并规则：组件类型取并集；同一类型模板优先；顺序稳定。

### 3.2 上下文事件

Agent 把上下文变化写成事件，CP 读模型投影成快照。

- 事件按 session + sequence 追加。
- projection 按 `session + branch + type` 唯一。
- 压缩只写 SUM；prune 用 placeholder 替换正文。
- keep-recent 窗口首条不得是 tool 消息；同 call id 重投 first-wins。

### 3.3 Source 刷新

`RuntimeContextSourceClient.readAgents` 返回三态：
`CONTENT` / `ABSENT` / `ERROR`。

- 传输失败或 5xx 记 `unavailable`；
- 4xx 或畸形 200 记 `failed`；
- 重试最多一次，仅传输失败与 5xx。

`unavailable/failed` 本轮不注入旧 L1；`missing` 是合法空。
L1 没有 last-known-good。

env 事实每 run 刷新；`unavailable` 保留 last-known-good 但翻状态。

## 4. 工具与编排

### 4.1 工具面

- 工具到 actionClass 的映射由 CP 的 ToolFaceRegistry 决定，Agent 不自造词表。
- 插件目录在 run admission 时冻结；run 中 attach/detach 不影响本轮。
- 外部 MCP server 作为通道资源追加 `mcp:<serverId>`，与对象资源同时求值。

### 4.2 主体与派发

- Agent 不信任请求自带主体；主体链从 durable session/run/invocation 派生。
- `spawn_agent` 的逻辑工具在 CP；Agent 不直调 internal spawn route。
- 会话权限快照在建会话时冻结；之后改 workspace cap 只影响新会话。

### 4.3 审批与拒绝

- 授权拒绝在派发前发生；不建 invocation、不起 attempt。
- pre-dispatch 拒绝走工具结果信封：HTTP 200、`isError:true`、`structuredContent.code`。
- 码表是已知码集合，不是白名单；形状合规的未知码必须原样显示。

## 5. 恢复与诊断

- Run 终态由 CP 收敛；Agent 不持有最终裁判权。
- 崩溃恢复把遗留非终态收敛为 cancelled 或 ambiguous。
- Runtime 不可达时 dispatch attempt 落 unknown，保留追偿。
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
