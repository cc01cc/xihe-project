"""task-1840: harness history search/read faces and their run-scoped client."""

from __future__ import annotations

from typing import Any

import pytest

import xihe_agent.agent_runner.harness_history_client as client_module
from xihe_agent.adapters.harness_history_tools import (
    HARNESS_HISTORY_CLIENT_KEY,
    HarnessHistoryReadTool,
    HarnessHistorySearchTool,
)
from xihe_agent.agent_runner.conditional_faces import GRANT_SET
from xihe_agent.agent_runner.harness_history_client import (
    HarnessHistoryClientError,
    build_harness_history_client,
)
from xihe_agent.interfaces.context import AgentContext

SESSION_ID = "2d3f6f8e-7f1b-4f5a-9c3d-7f1b4f5a9c3d"


def _context(client: Any = None, run_id: str | None = "run-1") -> AgentContext:
    metadata = {"workspaceId": "workspace-1"}
    if run_id is not None:
        metadata["runId"] = run_id
    context = AgentContext(aggregate_id="session-1", metadata=metadata)
    if client is not None:
        context.metadata[HARNESS_HISTORY_CLIENT_KEY] = client
    return context


@pytest.mark.asyncio
async def test_faces_fail_closed_without_the_cp_client() -> None:
    search = await HarnessHistorySearchTool().execute({"query": "release"}, _context())
    read = await HarnessHistoryReadTool().execute({"sessionId": SESSION_ID}, _context())

    assert search["code"] == "HARNESS_HISTORY_CLIENT_UNAVAILABLE"
    assert read["code"] == "HARNESS_HISTORY_CLIENT_UNAVAILABLE"


@pytest.mark.asyncio
async def test_search_is_metadata_only_and_read_is_explicitly_injected() -> None:
    calls: list[tuple[str, dict[str, Any]]] = []

    async def client(tool: str, arguments: dict[str, Any]) -> dict[str, Any]:
        calls.append((tool, arguments))
        if tool == "harness_history_search":
            return {"contextEligible": False, "isInjected": False, "hits": []}
        return {
            "contextEligible": True,
            "isInjected": True,
            "detail": {"events": []},
        }

    context = _context(client)
    search = await HarnessHistorySearchTool().execute({"query": "release"}, context)
    read = await HarnessHistoryReadTool().execute({"sessionId": SESSION_ID}, context)

    assert search["status"] == "ok"
    assert search["contextEligible"] is False
    assert read["isInjected"] is True
    assert calls[0][0] == "harness_history_search"
    assert calls[1] == ("harness_history_read", {"sessionId": SESSION_ID})


@pytest.mark.asyncio
async def test_invalid_arguments_never_reach_cp() -> None:
    calls: list[str] = []

    async def client(tool: str, _arguments: dict[str, Any]) -> dict[str, Any]:
        calls.append(tool)
        return {"contextEligible": False, "hits": []}

    context = _context(client)
    empty = await HarnessHistorySearchTool().execute({"query": "  "}, context)
    bad_limit = await HarnessHistorySearchTool().execute({"query": "release", "limit": 51}, context)
    bad_uuid = await HarnessHistoryReadTool().execute({"sessionId": "nope"}, context)

    assert empty["code"] == "INVALID_ARGUMENT"
    assert bad_limit["code"] == "INVALID_ARGUMENT"
    assert bad_uuid["code"] == "INVALID_ARGUMENT"
    assert calls == []


def test_client_requires_cp_url_run_id_and_token(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(client_module, "_resolve_api_token", lambda: "service-token")
    assert build_harness_history_client(_context(), environ={}) is None
    assert build_harness_history_client(_context(run_id=None), environ={"XIHE_CP_URL": "http://cp:12631"}) is None
    assert build_harness_history_client(_context(), environ={"XIHE_CP_URL": "http://cp:12631"}) is not None


def test_grant_set_includes_harness_history_faces() -> None:
    labels = {entry[0] for entry in GRANT_SET}
    assert "harness_history" in labels


class _FakeResponse:
    def __init__(self, status_code: int, body: dict[str, Any]) -> None:
        self.status_code = status_code
        self._body = body

    def json(self) -> dict[str, Any]:
        return self._body


class _FakeHttp:
    calls: list[tuple[str, dict[str, Any], dict[str, Any]]] = []
    response = _FakeResponse(200, {"contextEligible": False, "hits": []})

    def __init__(self, **_kwargs: Any) -> None:
        pass

    async def __aenter__(self) -> _FakeHttp:
        return self

    async def __aexit__(self, *_args: Any) -> None:
        return None

    async def get(self, url: str, *, headers: dict[str, Any], params: dict[str, Any]) -> _FakeResponse:
        self.calls.append((url, headers, params))
        return self.response


@pytest.mark.asyncio
async def test_client_uses_the_run_scoped_internal_route(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    _FakeHttp.calls = []
    _FakeHttp.response = _FakeResponse(200, {"contextEligible": False, "hits": []})
    monkeypatch.setattr(client_module, "_resolve_api_token", lambda: "service-token")
    monkeypatch.setattr(client_module.httpx, "AsyncClient", _FakeHttp)
    client = build_harness_history_client(_context(), environ={"XIHE_CP_URL": "http://cp:12631/"})
    assert client is not None

    result = await client("harness_history_search", {"query": "release", "limit": 5})

    assert result["contextEligible"] is False
    url, headers, params = _FakeHttp.calls[0]
    assert url == "http://cp:12631/internal/v1/harness/runs/run-1/history/search"
    assert headers == {"Authorization": "Bearer service-token"}
    assert params == {"q": "release", "limit": 5}


@pytest.mark.asyncio
async def test_client_passes_cp_problem_code_and_rejects_uninjected_read(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    monkeypatch.setattr(client_module, "_resolve_api_token", lambda: "service-token")
    monkeypatch.setattr(
        client_module.httpx,
        "AsyncClient",
        lambda **_kwargs: _FakeHttp(),
    )
    client = build_harness_history_client(_context(), environ={"XIHE_CP_URL": "http://cp:12631"})
    assert client is not None

    _FakeHttp.response = _FakeResponse(403, {"code": "FORBIDDEN", "detail": "missing action:read"})
    with pytest.raises(HarnessHistoryClientError) as refused:
        await client("harness_history_search", {"query": "release"})
    assert refused.value.code == "FORBIDDEN"

    _FakeHttp.response = _FakeResponse(200, {"contextEligible": False, "isInjected": False, "detail": {}})
    with pytest.raises(HarnessHistoryClientError) as protocol:
        await client("harness_history_read", {"sessionId": SESSION_ID})
    assert protocol.value.code == "HARNESS_HISTORY_PROTOCOL"
