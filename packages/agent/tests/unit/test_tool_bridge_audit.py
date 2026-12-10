"""task-2235: the tool bridge reports bounded facts without ever breaking the call."""

from __future__ import annotations

from types import SimpleNamespace

import pytest
from run_lease_support import make_run_lease

import xihe_agent.adapters.tool_bridge_audit as reporter


class _FakeResponse:
    def __init__(self, status_code: int):
        self.status_code = status_code


class _FakeClient:
    def __init__(self, requests: list[dict], response: _FakeResponse):
        self.requests = requests
        self.response = response

    async def __aenter__(self):
        return self

    async def __aexit__(self, *_args):
        return None

    async def post(self, url, headers, json):
        self.requests.append({"url": url, "headers": headers, "json": json})
        return self.response


def _context(run_id: str | None = "run-1", session_id: str | None = "session-1"):
    metadata = {"runId": run_id, "sessionId": session_id}
    if run_id and session_id:
        metadata["runLease"] = make_run_lease(
            run_id=run_id, session_id=session_id, workspace_id=None
        )
    return SimpleNamespace(metadata=metadata)


def test_query_digest_is_stable_and_does_not_echo_the_text():
    digest = reporter.query_digest("create issue")
    assert digest == reporter.query_digest("create issue")
    assert "create issue" not in digest
    assert len(digest) == 32


@pytest.mark.asyncio
async def test_report_posts_a_bounded_summary(monkeypatch):
    requests: list[dict] = []
    monkeypatch.setenv("XIHE_CP_URL", "http://cp.test")
    monkeypatch.setattr(reporter.httpx, "AsyncClient",
                        lambda **_kwargs: _FakeClient(requests, _FakeResponse(200)))

    await reporter.report(
        _context(),
        event="tool_search",
        result="ok",
        query_hash=reporter.query_digest("create issue"),
        query_length=len("create issue"),
        match_count=1,
        candidate_count=40,
    )

    assert len(requests) == 1
    request = requests[0]
    assert request["url"] == "http://cp.test/internal/v1/agent/tool-audit"
    assert request["headers"]["X-Chat-Run-Id"] == "run-1"
    assert request["headers"]["X-Session-Id"] == "session-1"
    assert request["headers"]["x-xh-run-lease"].startswith("xhlease.v1.")
    assert "Authorization" not in request["headers"]
    assert "query" not in request["json"]
    assert request["json"]["queryLength"] == len("create issue")


@pytest.mark.asyncio
async def test_a_transport_failure_is_logged_not_raised(monkeypatch):
    monkeypatch.setenv("XIHE_CP_URL", "http://cp.test")

    def broken(**_kwargs):
        raise RuntimeError("boom")

    monkeypatch.setattr(reporter.httpx, "AsyncClient", broken)
    await reporter.report(_context(), event="tool_call", result="rejected",
                          tool_name="vendor_lookup", reason="bad fingerprint")


@pytest.mark.asyncio
async def test_a_context_without_run_identity_does_not_hop(monkeypatch):
    requests: list[dict] = []
    monkeypatch.setattr(reporter.httpx, "AsyncClient",
                        lambda **_kwargs: _FakeClient(requests, _FakeResponse(200)))
    await reporter.report(_context(run_id=None), event="tool_search", result="ok")
    assert requests == []
