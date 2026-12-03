from __future__ import annotations

from typing import Any

import pytest

from xihe_agent.adapters.scratchpad_tools import (
    SCRATCHPAD_CLIENT_KEY,
    ScratchpadReadTool,
    ScratchpadSearchTool,
    ScratchpadWriteTool,
)
from xihe_agent.agent_runner import scratchpad_client
from xihe_agent.interfaces.context import AgentContext


def _context(client: Any = None) -> AgentContext:
    context = AgentContext(aggregate_id="session-1", metadata={"workspaceId": "workspace-1"})
    if client is not None:
        context.metadata[SCRATCHPAD_CLIENT_KEY] = client
    return context


@pytest.mark.asyncio
async def test_three_tool_faces_dispatch_only_through_injected_cp_client() -> None:
    calls: list[tuple[str, dict[str, Any]]] = []

    async def client(tool: str, arguments: dict[str, Any]) -> dict[str, Any]:
        calls.append((tool, arguments))
        return {"status": "ok", "id": "note-1", "source": tool}

    context = _context(client)
    write = await ScratchpadWriteTool().execute(
        {"title": "draft", "body": "private body", "refs": []}, context
    )
    read = await ScratchpadReadTool().execute({"noteId": "note-1"}, context)
    search = await ScratchpadSearchTool().execute({"query": "draft"}, context)

    assert [call[0] for call in calls] == [
        "scratchpad_write",
        "scratchpad_read",
        "scratchpad_search",
    ]
    assert write["status"] == read["status"] == search["status"] == "ok"
    assert calls[0][1]["body"] == "private body"


@pytest.mark.asyncio
async def test_tools_fail_closed_when_cp_dispatch_is_not_wired() -> None:
    result = await ScratchpadReadTool().execute({"noteId": "note-1"}, _context())

    assert result["status"] == "error"
    assert result["code"] == "SCRATCHPAD_CLIENT_UNAVAILABLE"


@pytest.mark.asyncio
async def test_write_requires_revision_for_updates_and_body_for_creation() -> None:
    context = _context(lambda *_args: None)

    missing_body = await ScratchpadWriteTool().execute({"title": "draft"}, context)
    missing_revision = await ScratchpadWriteTool().execute(
        {"noteId": "note-1", "body": "update"}, context
    )

    assert missing_body["code"] == "INVALID_ARGUMENT"
    assert missing_revision["code"] == "INVALID_ARGUMENT"


@pytest.mark.asyncio
async def test_write_accepts_only_supported_ttl_days() -> None:
    calls: list[dict[str, Any]] = []

    async def client(_tool: str, arguments: dict[str, Any]) -> dict[str, Any]:
        calls.append(arguments)
        return {"status": "ok"}

    context = _context(client)
    invalid = await ScratchpadWriteTool().execute(
        {"title": "draft", "body": "body", "ttlDays": 5}, context
    )
    valid = await ScratchpadWriteTool().execute(
        {"title": "draft", "body": "body", "ttlDays": 14}, context
    )

    assert invalid["code"] == "INVALID_ARGUMENT"
    assert valid["status"] == "ok"
    assert calls == [{"title": "draft", "body": "body", "ttlDays": 14}]


@pytest.mark.asyncio
async def test_cp_client_uses_logical_mcp_and_returns_structured_note(monkeypatch: pytest.MonkeyPatch) -> None:
    recorded: dict[str, Any] = {}

    class FakeResult:
        is_error = False
        structured_content = {
            "id": "note-1",
            "body": "private body",
            "source": "scratchpad.read",
        }

    class FakeManager:
        def __init__(self, **kwargs: Any) -> None:
            recorded["manager"] = kwargs

        async def call_tool(self, tool: str, arguments: dict[str, Any], headers: dict[str, str]) -> FakeResult:
            recorded["call"] = (tool, arguments, headers)
            return FakeResult()

    monkeypatch.setattr(scratchpad_client, "MCPClientManager", FakeManager)
    monkeypatch.setattr(
        scratchpad_client,
        "_context_headers",
        lambda _context, tool, args: {"X-Tool-Call-Id": "call-1", "Tool": tool, **args},
    )
    monkeypatch.setattr(
        scratchpad_client,
        "_resolve_tool_wait",
        lambda *_args: type("Wait", (), {"seconds": 2, "tool_call_id": "call-1", "source": "test"})(),
    )

    context = _context()
    client = scratchpad_client.build_scratchpad_client(
        context,
        environ={"XIHE_CP_URL": "http://cp.example"},
        api_token="opaque-test-token",
    )
    assert client is not None
    result = await client("scratchpad_read", {"noteId": "note-1"})

    assert recorded["manager"]["cp_url"] == "http://cp.example/api/v1/mcp"
    assert recorded["manager"]["workspace_id"] == "workspace-1"
    assert recorded["call"][0] == "scratchpad_read"
    assert recorded["call"][1] == {"noteId": "note-1"}
    assert result["body"] == "private body"
    assert result["source"] == "scratchpad.read"


def test_tool_specs_have_fixed_names_and_no_owner_field() -> None:
    tools = [ScratchpadWriteTool(), ScratchpadReadTool(), ScratchpadSearchTool()]

    assert [tool.spec.name for tool in tools] == [
        "scratchpad_write",
        "scratchpad_read",
        "scratchpad_search",
    ]
    assert all("ownerPrincipalId" not in tool.spec.input_schema.get("properties", {}) for tool in tools)
    assert tools[0].spec.input_schema["properties"]["ttlDays"]["enum"] == [3, 7, 14]
