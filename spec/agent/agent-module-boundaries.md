# Agent 模块结构规范

> 契约状态：`active`
> 实现状态：`implemented`。模块拆分、依赖方向与运行行为均已落地。
> Owner：Agent owner
> 消费者：Agent 包内实现者、审查者
> 更新日期：2026-12-12

## 1 范围

本文定义 `packages/agent` 包内的模块职责、目录归属、依赖方向与运行行为不变量，作为新增或调整 Agent 代码的结构依据。

本文细化 [`architecture/module-boundaries.md`](../architecture/module-boundaries.md) 的跨模块边界与 [`execution.md`](execution.md) 的执行模型，不重复定义跨模块通信、HTTP schema 或事件 payload。

## 2 模块职责与目录

| 职责 | 目录 |
|---|---|
| App composition root | `src/xihe_agent/main.py` |
| HTTP 路由、请求 schema、路由级错误映射 | `src/xihe_agent/api/`，按域分文件 |
| 进程内模型 catalog resolver | `src/xihe_agent/llm/` |
| Application-facing 编排接口 | `src/xihe_agent/interfaces/agent_runner.py` |
| LangGraph 执行编排 | `src/xihe_agent/agent_runner/langgraph_runner.py` |
| LangChain 工具适配 | `src/xihe_agent/agent_runner/tool_adapter.py` |
| LangGraph 建图 | `src/xihe_agent/agent_runner/graph_builder.py` |
| Worker 配置、启停与持久化 | `src/xihe_agent/registry/registry.py` |
| Supervisor 编排 | `src/xihe_agent/agent/supervisor.py` |
| CP durable 事件与上下文客户端 | `src/xihe_agent/context/` |
| 框架事件投影与 SSE 适配 | `src/xihe_agent/adapters/` |

`main.py` 负责 lifespan、配置 refresh、CrashRecovery、Registry、watcher 编排与 app 装配，不注册 HTTP 路由，也不承载请求 schema 或路由级错误映射。

## 3 依赖方向

```text
api/          → interfaces/
agent_runner/ → interfaces/
registry/     → agent_runner/graph_builder + agent_runner/tool_adapter + interfaces/
agent/        → agent_runner/graph_builder + agent_runner/tool_adapter + interfaces/
main.py       → api/ + 各模块 public 入口
interfaces/   → 零 LangChain/LangGraph 依赖
api/          → 零 LangGraph 依赖
```

- 禁止跨层引用他人私有符号（前缀 `_`）。
- `create_react_agent` 只允许出现在 `agent_runner/graph_builder.py`；其他模块必须经 `graph_builder` 建图。
- `interfaces/` 不依赖 LangChain 或 LangGraph；`api/` 不依赖 LangGraph。

## 4 运行行为不变量

Runner 事件写入顺序：

1. `prompt.admitted` 在建图前写入。
2. `context.prune` 在 prune 触发时写入，并带 tombstone。
3. `tool.called` / `tool.result` 在工具路径写入；必需 append 失败时 Run 必须失败。
4. `assistant.responded` 在非取消且有响应时写入。
5. usage 与 error 在对应终态前发出。

其他约束：

- branch 不匹配时 fail-closed。
- `/chat` supervisor 分支不可达时，`ApprovalExecutorUnsupportedError` 先于 builder 调用。
- lifespan 启动/停机顺序、配置 refresh 原子替换、请求级 workspace/MCP 作用域与共享运行时状态不得被模块拆分改变。
- Agent→CP append 使用 `POST /internal/v1/context/{sessionId}/events`；SSE `event:`/`data:` 与 chat 请求头透传保持不变。
- 非 null `correlation_id` 必须解析到 durable Run，否则返回 404 `RUN_NOT_FOUND`；session-global append 使用 null。

## 5 验证映射

| 规范条款 | 验证 |
|---|---|
| 目录与依赖方向 | `ruff check src/` 与全包 import 扫描 |
| 运行行为不变量 | 受影响单测与 host E2E |
| `create_react_agent` 唯一归属 | 全包符号扫描 |
