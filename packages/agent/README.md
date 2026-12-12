# xihe-agent

LangChain/LangGraph Agent 服务，为 xihe 平台提供 AI Agent 运行时。
对外是 FastAPI 服务，负责会话图执行、工具调用、审批与 SSE 事件流。

## 目录

| 路径 | 内容 |
| --- | --- |
| `src/xihe_agent/main.py` | FastAPI 组合根：日志、配置快照、lifespan、中间件、异常处理、路由注册 |
| `src/xihe_agent/api/` | HTTP 路由与请求模型，按域分组（chat / approval / checkpoint probe 等） |
| `src/xihe_agent/agent_runner/` | LangGraph 执行体、checkpoint 读写、工具适配与分支控制 |
| `src/xihe_agent/interfaces/` | 抽象接口层，隔离 LangChain 实现，见该目录 README |
| `src/xihe_agent/adapters/` | MCP 客户端、SSE 适配、审批与用户提问协议、跨服务工具桥 |
| `src/xihe_agent/tools/` | 内置工具实现与目录 |
| `src/xihe_agent/llm/` | LLM 后端接入；Provider 出网与凭证由控制平面持有 |
| `src/xihe_agent/context/` | 上下文投影与摘要 |
| `evaluation/` | 离线评测数据集、gate 配置与夹具，见 `evaluation/README.md` |

`src/xihe_agent/app_state.py` 放进程级共享单例、env 常量与纯 helper。

## 开发

```bash
cd packages/agent
uv sync
uv run pytest                 # 单测与 env-free 用例（integration marker 默认排除）
uv run ruff check src/        # lint
uv run mypy src/              # 类型检查（阻断门）
```

真实 PostgreSQL 集成用例要显式跑，缺 env 的用例硬失败而不是 skip：

```bash
uv run pytest -m integration
```

本地起服务用仓库任务 `mise run dev:agent`（会等 CP 就绪后启动）。

## 约定

包级规则、命令细节与测试分层见 [`AGENTS.md`](./AGENTS.md)；
评测口径见 [`evaluation/README.md`](./evaluation/README.md)。
