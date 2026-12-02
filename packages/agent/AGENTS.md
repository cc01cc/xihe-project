# Package: xihe-agent

LLM 编排、工具调用、RAG 上下文消费 — Python Agent 服务。基于 FastAPI + LangChain + LangGraph。

## Tech Stack

- **Python** — 运行时版本以 `.python-version` 与 `mise.toml` 为准；`pyproject.toml` 的 `requires-python` 只是地板，ruff / mypy 目标以配置为准。
- **uv** — 包管理（非 pip / poetry）
- **FastAPI** — HTTP 服务框架
- **LangChain** / **LangGraph** — 编排框架
- **CP dispatch** — Provider 出网、凭证与模型目录由 CP 持有
- **pytest** — 测试框架
- **ruff + mypy** — lint 与类型检查

## Setup

```bash
cd packages/agent
uv sync          # 安装依赖（见 pyproject.toml）
```

## Commands

### File-Scoped

- Run single test: `uv run pytest tests/unit/test_file.py -k "test_name" -v`
- Lint single file: `uv run ruff check src/xihe_agent/path/to/file.py`

### Full Suite

- `uv run pytest`：默认跑单测与 env-free 用例；`pyproject.toml` 的 `addopts` 排除 `integration` marker，`tests/unit/test_integration_markers.py` 防漏标。
- host 车道注入 `XIHE_E2E_PG_*` 后显式 `uv run pytest -m integration` 跑真实 PG 集成；缺 env 的用例按设计硬失败，不 skip。
- `uv run ruff check src/` — lint
- `uv run mypy src/` — 类型检查（真实阻断门；不得恢复全局 / 整模块吞错）

## Package Entrypoints

- `src/xihe_agent/main.py`：FastAPI app composition root（logging 装配、`reload_runtime_config` 原子快照、lifespan、middleware / exception handlers、router 注册）；
  HTTP 路由与请求 schema 在 `src/xihe_agent/api/`（按域分组），进程级共享单例 / env 常量 / 纯 helper 在 `src/xihe_agent/app_state.py`。
- `src/xihe_agent/config_client.py`：CP business-configuration client。
- `src/xihe_agent/interfaces/` 与 `agent_runner/`：Agent 抽象与编排；架构见 DEV-013。

## Module Boundaries

- `api/` 按域分组承载 HTTP 路由、请求 schema 与路由级错误映射；`api/` 不得直接 import LangChain / LangGraph。
- `agent_runner/tool_adapter.py` 是 `LCToolAdapter` 的唯一归属（writer gate、bounded preview、append 失败台账等共享事件 helper）；`agent_runner/graph_builder.py` 是 `create_react_agent` 直调的唯一归属
  （runner 主图与 registry / supervisor 均经其建图）。
- `registry/` 保留 worker 配置 / 启停 / 文件持久化职责；`get_tools_for_worker` 为公开选择函数，supervisor / registry 不得引用其他模块私有符号（`_` 前缀）。
- `llm/` 是 LLM 供应商调用的唯一落点：错误分类唯一实现在`llm/error_classification.py`，其他模块不得自建分类分支。
- `agent/supervisor.py` 自持 supervisor 图：`StateGraph` + `graph_builder.build_react_graph`，路由靠 `transfer_to_<id>` 工具返回`Command(goto=…, graph=Command.PARENT)`；v1 不挂 checkpointer。
- 依赖方向与例外清单见根级 SPEC `../../spec/agent/agent-module-boundaries.md`。

## Key Conventions

- `snake_case` 命名。
- 启动 / 部署配置（端口、service token、日志参数）来自 dotenv / OS environment；业务 effective config 通过 ConfigClient 从 CP 获取。两者不得混为一谈。
- model 格式为 `provider/model`。
- Agent 启动和周期 refresh 使用 atomic runtime snapshot；`llmReady` 必须独立于 HTTP liveness， 并按 `missing_credentials` / `invalid_credentials` / `unreachable` /
  `model_unavailable` / `ready` fail-closed。
- `/internal/v1/agent/chat` 显式接收 `provider`、`model` 和 `toolMode`； `toolMode=none` 不初始化 MCP，`workspace` 模式必须绑定 workspace 且不得复用其他 workspace 的 MCP context。
- type-specific sender：Chat 按连接 `apiTypeId/version` 渲染 CP 快照的用户请求体（`${xh.*}` 单遍替换、`$${...}` 字面量、结构化历史 splice 仅在约定槽位）；
  渲染结果只经 CP `/internal/v1/llm/dispatch` 发送；Agent 不持有 provider key/baseUrl，不从本地环境读取 provider credential。
- RAG ownership：CP 是 RAG 数据面唯一 owner，负责检索、embedding、存储与审计；Agent 不暴露 RAG、embedding 或 model-discovery 内部路由。
- Chat RAG：CP 在 Run 启动前检索并冻结 `rag_context`；Agent 只在原 API-native 模板未转义 `xh.rag_context` 数据槽时消费该结果；
  RAG 不进入 instructions / ContextEpoch；检索日志不得记录原始异常 traceback。
- 每个 catch 必须有日志 + stacktrace。
- `interfaces/` 目录下禁止直接 import `langchain*`；LangChain 特定代码收敛到`agent_runner/langgraph_runner.py` 和 `adapters/`。
- Agent 编排通过 `AgentRunner` 接口，不直接调用 LangGraph。
- Context 通过 `ContextProvider.load()` 获取 CP Context projection 读模型（由事件重建）的 `AgentContext` 快照；事件持久化由 `EventStore` 写入 CP。
- 分支上下文：`CPContextServiceClient` 的 snapshot 请求携 `runId` / `branchId`，`AgentContext.branch_id` 只能来自 CP（Agent 从不自填）；
  选择器解析失败 fail-closed（404 / 409），禁止回退整 Session history；run-scoped 写点带 `correlation_id=runId`，必需 append 失败使 Run 收敛失败。
- Agent 执行、role/scope 绑定传播和 Context/Tool 边界的 proposed SPEC 见 `../../spec/agent/`；通用授权正文归 `../../spec/security/`。
- **Agent principal / spawn caller**：Agent 不本地推导 principal；`spawn_agent` 是 CP-owned tool， 只能经 CP logical MCP endpoint 发现 / 调用；`LCToolAdapter` 使用 LangChain callback
  `run_manager.run_id` 作为 EventStore / AgentEvent / MCP context 的唯一 tool-call correlation id；LLM provider ToolMessage ID 仅用于 LangGraph 内部；
  `POST /internal/v1/agents/spawn` 是非-Agent service surface，不得由 Agent 直调。
- **Diagnostics security**：诊断内容是不可信输入；模型可见诊断必须在不可信信封内，结构化 artifact 不得进入 model wire（见 DEV-013 §3.5）。
- **Streaming and logs**：流式 token 不得因 end-event fallback 重复；日志必须脱敏 `Authorization`，不得记录 token 内容。
- **Approval/grant**：CP gate 后仅可对同一 request id 等待并重试一次；grant 必须绑定同一工具及 canonical arguments SHA-256；
  错配、过期、复用、重复 gate 或传输失败均 fail-closed。不可用截断 preview 授权。
- **Workspace binding**：`toolMode=none` 不初始化 MCP；workspace 模式必须按请求 Workspace 加载，发现结果不得跨 Workspace 复用。
- **Tool visibility and tests**：`apply_patch` 是 Gateway-public mutation，必须走正常 approval；legacy snapshot 工具已移除。 Agent 变更至少运行下列测试，并按影响范围补跑 `uv run ruff check src/`
  与 `uv run mypy src/`：

```bash
uv run pytest -q \
  tests/unit/test_approval_tool.py \
  tests/unit/test_mcp_client.py \
  tests/unit/test_gate_owned_approval_contract.py \
  tests/unit/test_tool_registry_contract.py \
  tests/unit/test_mcp_timeout_override.py
```

## Logging

- 本包用 loguru 风格 logger，占位符是 `{}` 而非 `%s`（`logger.warning("x={}", v)`）；写 `%s` 不会插值，日志只剩格式串。
- 诊断性日志（如 checkpoint 请求失败带 `method/path/status`）务必用 `{}`。

## Permissions

### Allowed

- 修改 `src/`、`tests/`、`pyproject.toml`

### Require Approval

- 新增外部依赖
- 修改 ConfigClient API 路径

## Parent Project

详见 `../../AGENTS.md`。
