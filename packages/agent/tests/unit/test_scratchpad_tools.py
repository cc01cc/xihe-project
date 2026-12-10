"""task-2205: seven notebook faces, one CP client, no client-chosen owner."""

from __future__ import annotations

from typing import Any

import pytest
from run_lease_support import make_run_lease

from xihe_agent.adapters.scratchpad_tools import (
    SCRATCHPAD_CLIENT_KEY,
    ScratchpadAppendTool,
    ScratchpadClearTool,
    ScratchpadCreateTool,
    ScratchpadImportTool,
    ScratchpadOverviewTool,
    ScratchpadReadTool,
    ScratchpadReplaceRangeTool,
)
from xihe_agent.agent_runner import scratchpad_client
from xihe_agent.interfaces.context import AgentContext


def _context(client: Any = None) -> AgentContext:
    context = AgentContext(aggregate_id="session-1", metadata={"workspaceId": "workspace-1"})
    if client is not None:
        context.metadata[SCRATCHPAD_CLIENT_KEY] = client
    return context


def _tool_faces() -> list[Any]:
    return [
        ScratchpadCreateTool(),
        ScratchpadAppendTool(),
        ScratchpadImportTool(),
        ScratchpadReplaceRangeTool(),
        ScratchpadClearTool(),
        ScratchpadReadTool(),
        ScratchpadOverviewTool(),
    ]


@pytest.mark.asyncio
async def test_seven_tool_faces_dispatch_only_through_injected_cp_client() -> None:
    calls: list[tuple[str, dict[str, Any]]] = []

    async def client(tool: str, arguments: dict[str, Any]) -> dict[str, Any]:
        calls.append((tool, arguments))
        return {"status": "ok", "revision": 1}

    context = _context(client)
    append = await ScratchpadAppendTool().execute(
        {"notebookId": "n-1", "revision": 0, "operationKey": "append-1",
         "body": "private body"}, context
    )
    read = await ScratchpadReadTool().execute({"notebookId": "n-1", "mode": "lines"}, context)
    created = await ScratchpadCreateTool().execute(
        {"title": "new", "operationKey": "create-1"}, context
    )
    overview = await ScratchpadOverviewTool().execute({}, context)
    clear = await ScratchpadClearTool().execute(
        {"notebookId": "n-1", "revision": 1, "operationKey": "clear-1"}, context
    )

    assert [call[0] for call in calls] == [
        "scratchpad_append",
        "scratchpad_read",
        "scratchpad_create",
        "scratchpad_overview",
        "scratchpad_clear",
    ]
    assert append["status"] == read["status"] == created["status"] == overview["status"] == clear["status"] == "ok"
    assert calls[0][1]["body"] == "private body"


@pytest.mark.asyncio
async def test_tools_fail_closed_when_cp_dispatch_is_not_wired() -> None:
    result = await ScratchpadReadTool().execute(
        {"notebookId": "n-1", "mode": "lines"}, _context()
    )

    assert result["status"] == "error"
    assert result["code"] == "SCRATCHPAD_CLIENT_UNAVAILABLE"


@pytest.mark.asyncio
async def test_every_write_requires_the_read_revision_and_an_operation_key() -> None:
    context = _context(lambda *_args: None)

    append = await ScratchpadAppendTool().execute({"notebookId": "n-1", "body": "x"}, context)
    replace = await ScratchpadReplaceRangeTool().execute(
        {"notebookId": "n-1", "revision": 0, "operationKey": "r-1",
         "startLine": 1, "body": "x"}, context
    )
    clear = await ScratchpadClearTool().execute({"notebookId": "n-1", "revision": 0}, context)
    as_bool = await ScratchpadAppendTool().execute(
        {"notebookId": "n-1", "revision": True, "operationKey": "b-1", "body": "x"}, context
    )

    assert append["code"] == "INVALID_ARGUMENT"
    assert replace["code"] == "INVALID_ARGUMENT"
    assert clear["code"] == "INVALID_ARGUMENT"
    assert as_bool["code"] == "INVALID_ARGUMENT"


@pytest.mark.asyncio
async def test_replace_range_requires_the_full_range_and_a_string_body() -> None:
    context = _context(lambda *_args: None)

    inverted = await ScratchpadReplaceRangeTool().execute(
        {"notebookId": "n-1", "revision": 0, "operationKey": "r-1",
         "startLine": 3, "endLine": 2, "body": "x"},
        context,
    )
    zero = await ScratchpadReplaceRangeTool().execute(
        {"notebookId": "n-1", "revision": 0, "operationKey": "r-2",
         "startLine": 0, "endLine": 1, "body": "x"},
        context,
    )
    no_body = await ScratchpadReplaceRangeTool().execute(
        {"notebookId": "n-1", "revision": 0, "operationKey": "r-3",
         "startLine": 1, "endLine": 1}, context
    )

    assert inverted["code"] == "INVALID_ARGUMENT"
    assert zero["code"] == "INVALID_ARGUMENT"
    assert no_body["code"] == "INVALID_ARGUMENT"


@pytest.mark.asyncio
async def test_read_validates_mode_search_and_sampling_before_dispatch() -> None:
    context = _context(lambda *_args: None)

    bad_mode = await ScratchpadReadTool().execute(
        {"notebookId": "n-1", "mode": "everything"}, context
    )
    no_query = await ScratchpadReadTool().execute(
        {"notebookId": "n-1", "mode": "search"}, context
    )
    bad_step = await ScratchpadReadTool().execute(
        {"notebookId": "n-1", "mode": "sampled", "everyN": 1}, context
    )
    both_cursors = await ScratchpadReadTool().execute(
        {"notebookId": "n-1", "mode": "lines", "cursorLine": 1,
         "cursorParagraph": 1}, context
    )

    assert bad_mode["code"] == "INVALID_ARGUMENT"
    assert no_query["code"] == "INVALID_ARGUMENT"
    assert bad_step["code"] == "INVALID_ARGUMENT"
    assert both_cursors["code"] == "INVALID_ARGUMENT"


@pytest.mark.asyncio
async def test_append_accepts_only_supported_ttl_days() -> None:
    calls: list[dict[str, Any]] = []

    async def client(_tool: str, arguments: dict[str, Any]) -> dict[str, Any]:
        calls.append(arguments)
        return {"status": "ok", "revision": 1}

    context = _context(client)
    invalid = await ScratchpadAppendTool().execute(
        {"notebookId": "n-1", "revision": 0, "operationKey": "a-1",
         "body": "x", "ttlDays": 5}, context
    )
    valid = await ScratchpadAppendTool().execute(
        {"notebookId": "n-1", "revision": 0, "operationKey": "a-2",
         "body": "x", "ttlDays": 14}, context
    )

    assert invalid["code"] == "INVALID_ARGUMENT"
    assert valid["status"] == "ok"
    assert calls == [{"notebookId": "n-1", "revision": 0, "operationKey": "a-2",
                      "body": "x", "ttlDays": 14}]


@pytest.mark.asyncio
async def test_cp_client_uses_logical_mcp_and_returns_the_notebook_metadata(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    recorded: dict[str, Any] = {}

    class FakeResult:
        is_error = False
        structured_content = {
            "id": "11111111-1111-1111-1111-111111111111",
            "revision": 2,
            "text": "1\tline one",
            "source": "notebook.read",
        }

    class FakeManager:
        def __init__(self, **kwargs: Any) -> None:
            recorded["manager"] = kwargs

        async def call_tool(
            self, tool: str, arguments: dict[str, Any], headers: dict[str, str]
        ) -> FakeResult:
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
        lambda *_args: type(
            "Wait", (), {"seconds": 2, "tool_call_id": "call-1", "source": "test"}
        )(),
    )

    context = _context()
    client = scratchpad_client.build_scratchpad_client(
        context,
        environ={"XIHE_CP_URL": "http://cp.example"},
    )
    assert client is not None
    result = await client("scratchpad_read", {"notebookId": "n-1", "mode": "lines"})

    assert recorded["manager"]["cp_url"] == "http://cp.example/api/v1/mcp"
    assert recorded["manager"]["workspace_id"] == "workspace-1"
    assert recorded["call"][0] == "scratchpad_read"
    assert result["text"] == "1\tline one"
    assert result["source"] == "notebook.read"


@pytest.mark.asyncio
async def test_the_client_refuses_a_response_without_a_revision(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    class FakeResult:
        is_error = False
        structured_content = {"id": "11111111-1111-1111-1111-111111111111"}

    class FakeManager:
        def __init__(self, **_kwargs: Any) -> None:
            pass

        async def call_tool(
            self, _tool: str, _arguments: dict[str, Any], _headers: dict[str, str]
        ) -> FakeResult:
            return FakeResult()

    monkeypatch.setattr(scratchpad_client, "MCPClientManager", FakeManager)
    monkeypatch.setattr(
        scratchpad_client, "_context_headers", lambda _context, _tool, _args: {}
    )
    monkeypatch.setattr(
        scratchpad_client,
        "_resolve_tool_wait",
        lambda *_args: type("Wait", (), {"seconds": 2, "tool_call_id": None, "source": "test"})(),
    )

    client = scratchpad_client.build_scratchpad_client(
        _context(), environ={"XIHE_CP_URL": "http://cp.example"}
    )
    assert client is not None
    with pytest.raises(scratchpad_client.ScratchpadMcpError) as failure:
        await client("scratchpad_overview", {})

    assert failure.value.code == "SCRATCHPAD_PROTOCOL"


@pytest.mark.asyncio
async def test_the_client_forwards_the_run_lease_and_never_a_bearer_token(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    recorded: dict[str, Any] = {}

    class FakeResult:
        is_error = False
        structured_content = {"notebooks": []}

    class FakeManager:
        def __init__(self, **_kwargs: Any) -> None:
            pass

        async def call_tool(
            self, tool: str, arguments: dict[str, Any], headers: dict[str, str]
        ) -> FakeResult:
            recorded["call"] = (tool, arguments, headers)
            return FakeResult()

    monkeypatch.setattr(scratchpad_client, "MCPClientManager", FakeManager)
    monkeypatch.setattr(
        scratchpad_client,
        "_resolve_tool_wait",
        lambda *_args: type(
            "Wait", (), {"seconds": 2, "tool_call_id": None, "source": "test"}
        )(),
    )
    context = _context()
    lease = make_run_lease(
        run_id="run-1", session_id="session-1", workspace_id="workspace-1"
    )
    context.metadata.update(
        {"runId": "run-1", "sessionId": "session-1", "runLease": lease}
    )
    client = scratchpad_client.build_scratchpad_client(
        context, environ={"XIHE_CP_URL": "http://cp.example"}
    )
    assert client is not None

    await client("scratchpad_overview", {})

    headers = recorded["call"][2]
    assert headers["x-xh-run-lease"] == lease
    assert "Authorization" not in headers


def test_tool_specs_have_fixed_names_and_no_owner_field() -> None:
    tools = _tool_faces()

    assert [tool.spec.name for tool in tools] == [
        "scratchpad_create",
        "scratchpad_append",
        "scratchpad_import",
        "scratchpad_replace_range",
        "scratchpad_clear",
        "scratchpad_read",
        "scratchpad_overview",
    ]
    for tool in tools:
        properties = tool.spec.input_schema.get("properties", {})
        assert "ownerPrincipalId" not in properties
        assert "noteId" not in properties
        if tool.spec.name != "scratchpad_create":
            assert "title" not in properties
    assert tools[0].spec.input_schema["properties"]["ttlDays"]["enum"] == [3, 7, 14]
    for tool in tools[1:]:
        if tool.spec.name != "scratchpad_overview":
            assert "notebookId" in tool.spec.input_schema["properties"]
