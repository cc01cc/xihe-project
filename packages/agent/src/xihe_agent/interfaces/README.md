# xihe Agent Interfaces

本目录是 `xihe-agent` 的抽象接口层：把 LangChain/LangGraph 特定实现隔离在接口之后，
让编排层只依赖协议、数据类与纯函数。

## 1. 接口清单

| 文件 | 接口 | 职责 |
| --- | --- | --- |
| `agent_runner.py` | `AgentRunner` / `RunnerConfig` / `AgentEvent` / `RunBudget` | 执行体抽象：`stream()` 产出事件流，`create_agent()` 建实例 |
| `tool.py` | `BaseAgentTool` / `ToolSpec` | 工具抽象：`execute()` 加 JSON Schema 声明，含 checkpoint 安全 schema 校验 |
| `event_adapter.py` | `EventAdapter` | 把框架原始事件翻译成 SSE `AgentEvent` |
| `llm.py` | `LLMProvider` / `LLMRequest` / `LLMToken` | LLM 后端抽象：`complete()` / `stream_complete()` / `with_model()` |
| `message.py` | `Message` / `TextMessage` / `ToolMessage` | 最小消息协议：`role` 加 `content`，含工具调用引用 |
| `event.py` | `Event` / `EventEnvelope` | 持久化域事件（不可变，带 sequence 与 event_id） |
| `event_store.py` | `EventStore` | 事件存储抽象：`append` / `append_many` / `read` / `get_latest_sequence` |
| `context.py` | `AgentContext` / `ContextProvider` | 事件重建后的上下文快照，以及按 run 分支加载快照的入口 |

辅助模块：

| 文件 | 内容 |
| --- | --- |
| `context_epoch.py` | `ContextEpoch` 序列化、工具结果解析与消息映射 |
| `context_apply.py` | 把 epoch 应用到上下文的 mixin |
| `chat_run_context.py` | 单次派发的 provider 中立上下文（`ChatRunContext`） |
| `sse_events.py` | SSE 各事件载荷的 Pydantic 模型 |
| `history_safety.py` | 历史消息与工具输出的脱敏/掩码 |
| `tool_entity_refs.py` | 工具结果里实体引用的归一化与合并 |
| `usage.py` | 运行用量统计 |

## 2. 设计原则

1. **零 LangChain 依赖**：`interfaces/` 下不 import `langchain*` 与 `langgraph*`。
2. **Protocol / ABC 加 dataclass**：接口用 `typing.Protocol` 或 ABC，数据用 `dataclass`。
3. **SSE 事件与域事件分离**：`AgentEvent` 是给 UI 的 SSE 流；`Event` 是给 CP Event Store 持久化的域事件。
4. **实现隔离**：所有 LangChain/LangGraph 调用收敛到 `agent_runner/` 与 `adapters/`。

## 3. 生命周期

- `AgentRunner.stream(messages, config)` 是异步生成器，调用方直接 `async for`，不要 `await`。
- `RunnerConfig.context` 由 `ContextProvider.load()` 提供；带 `run_id` 时快照按 Run 分支裁剪，
  返回的上下文就是 runner 唯一可消费的历史。
- `BaseAgentTool.execute(input, context)` 可读 `context.runtime_state`，并通过 `EventStore` 写事件。
- 工具结果的状态与拒绝码由 `tool.py` 的归一化函数产出，不要在调用点自造字面量。

## 4. 线程与并发

当前实现为单请求单线程异步；`EventStore` 同步写入 CP，未做并发 append 的乐观锁控制。
