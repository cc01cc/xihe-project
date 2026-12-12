# xihe-agent

LangChain/LangGraph Agent service providing the AI Agent runtime for the xihe platform.
It is a FastAPI service that runs session graphs, executes tool calls, handles approvals,
and streams SSE events.

## Layout

| Path | Contents |
| --- | --- |
| `src/xihe_agent/main.py` | FastAPI composition root: logging, config snapshots, lifespan, middleware, exception handlers, routers |
| `src/xihe_agent/api/` | HTTP routers and request models grouped by domain (chat, approval, checkpoint probe) |
| `src/xihe_agent/agent_runner/` | LangGraph runner, checkpoint reads and writes, tool adapters, branch control |
| `src/xihe_agent/interfaces/` | Abstract interfaces that isolate the LangChain implementation; see that directory's README |
| `src/xihe_agent/adapters/` | MCP client, SSE adapter, approval and user-question protocols, cross-service tool bridges |
| `src/xihe_agent/tools/` | Built-in tools and their catalog |
| `src/xihe_agent/llm/` | LLM backends; the control plane owns provider egress and credentials |
| `src/xihe_agent/context/` | Context projection and summarization |
| `evaluation/` | Offline evaluation datasets, gate configs and fixtures; see `evaluation/README.md` |

Process-wide singletons, environment constants and pure helpers live in
`src/xihe_agent/app_state.py`.

## Development

```bash
cd packages/agent
uv sync
uv run pytest                 # unit and env-free cases (the integration marker is excluded)
uv run ruff check src/        # lint
uv run mypy src/              # type check (blocking)
```

Real-PostgreSQL integration cases run explicitly and fail hard when their environment is missing
instead of skipping:

```bash
uv run pytest -m integration
```

Start the service locally with the repository task `mise run dev:agent` (it waits for the control
plane to be ready first).

## Conventions

Package rules, command details and test layering live in [`AGENTS.md`](./AGENTS.md);
evaluation conventions live in [`evaluation/README.md`](./evaluation/README.md).
