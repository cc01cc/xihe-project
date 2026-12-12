"""Agent HTTP API modules.

Each module owns one domain and builds an `APIRouter`; `main.py` includes them
all. Request parsing and route-level error mapping live here, while runtime
singletons and shared helpers come from `xihe_agent.app_state`. Module layout:
``spec/agent/agent-module-boundaries.md``.
"""
