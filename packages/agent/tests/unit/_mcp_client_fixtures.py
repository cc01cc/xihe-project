"""Shared MCP tool/manager stubs and approval-gate helpers for mcp_client tests."""

import asyncio
from datetime import UTC, datetime, timedelta
from types import SimpleNamespace
from unittest.mock import AsyncMock, MagicMock

from mcp.shared.exceptions import MCPError
from mcp.types import TextContent
from run_lease_support import make_run_lease

from xihe_agent.adapters.approval_tool import ApprovalAgentTool
from xihe_agent.interfaces.context import AgentContext


def _stub_tool(name: str, description: str = "", args_schema=None):
    return SimpleNamespace(name=name, description=description, args_schema=args_schema)


def _tool_result(text: str = "ok", is_error: bool = False):
    return SimpleNamespace(
        content=[TextContent(type="text", text=text)],
        structured_content=None,
        is_error=is_error,
    )


def _fake_manager(approval_tool=None, result=None, side_effect=None):
    manager = MagicMock()
    manager.approval_tool = approval_tool
    if side_effect is not None:
        manager.call_tool = AsyncMock(side_effect=side_effect)
    else:
        manager.call_tool = AsyncMock(return_value=result if result is not None else _tool_result())
    return manager


# ---------------------------------------------------------------------------
# post-gate protocol: CP MCP gate 409 APPROVAL_REQUIRED
# ---------------------------------------------------------------------------


def _future_iso(seconds: float = 30.0) -> str:
    return (datetime.now(UTC) + timedelta(seconds=seconds)).isoformat().replace("+00:00", "Z")


def _gate_problem(tool: str, **overrides) -> dict:
    problem = {
        "type": "https://xihe.dev/problems/approval_required",
        "title": "Request failed",
        "status": 409,
        "code": "APPROVAL_REQUIRED",
        "detail": "Tool execution requires approval before dispatch",
        "requestId": "cp-request-1",
        "approvalRequestId": "apr-00000001",
        "tool": tool,
        "expiresAt": _future_iso(),
        "retryHeader": "X-Xihe-Approval-Request-Id",
        "statusUrl": "/api/v1/approvals/apr-00000001",
        "policy": {
            "effect": "ask",
            "sourceLayer": "builtin",
            "matchedRule": "{ write, *, ask }",
            "reason": "mutation requires approval",
            "mode": "default",
            "actionClass": "write",
            "shape": "A",
        },
    }
    problem.update(overrides)
    return problem


def _gate_error(tool: str, **overrides) -> MCPError:
    # Frozen CP frame: code -32003, message APPROVAL_REQUIRED,
    # unwrapped problem extensions under JSON-RPC error.data.
    return MCPError(-32003, "APPROVAL_REQUIRED", data=_gate_problem(tool, **overrides))


async def _await_pending(
    approval_tool: ApprovalAgentTool, exclude: set[str] | None = None, attempts: int = 1000
) -> str:
    excluded = exclude or set()
    for _ in range(attempts):
        pending = [rid for rid in approval_tool.coordinator.pending_requests if rid not in excluded]
        if pending:
            return pending[0]
        await asyncio.sleep(0)
    raise AssertionError("CP gate approval waiter was never registered")


def _publishing_context(session_id: str = "session-gate") -> tuple[AgentContext, list[dict]]:
    context = AgentContext.empty(session_id)
    context.metadata.update(
        {
            "sessionId": session_id,
            "workspaceId": "workspace-1",
            "runId": "run-1",
        }
    )
    context.metadata["runLease"] = make_run_lease(
        run_id="run-1", session_id=session_id, workspace_id="workspace-1"
    )
    published: list[dict] = []

    async def publish(payload):
        published.append(payload)

    context.metadata["_approval_event_sink"] = publish
    return context, published
