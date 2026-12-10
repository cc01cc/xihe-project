"""PLAN-0354 spec §8: Agent summarize prompt, usage extraction and route contract."""

import asyncio
import base64
import json
from typing import Any

import pytest
from fastapi.testclient import TestClient
from langchain_core.messages import AIMessage
from run_lease_support import make_run_lease

import xihe_agent.app_state as main_module
from xihe_agent.llm.summarize import (
    SUMMARIZE_SECTIONS,
    SUMMARIZE_SYSTEM_PROMPT,
    build_summarize_messages,
    extract_usage,
    summarize_with_llm,
)
from xihe_agent.main import app as agent_app

# task-1203: summarize is CP-mediated now. It renders the chat body and posts it
# to `/internal/v1/llm/dispatch` as base64; the provider SDK path (an
# `llm.ainvoke(messages)` call against a provider connection) is gone (D-1953).

DEV_TOKEN = {"Authorization": "Bearer xihe-agent-test-token"}


def _lease_headers(session_id: str = "s-1") -> dict[str, str]:
    return {
        **DEV_TOKEN,
        "X-Run-Token": make_run_lease(
            run_id="run-sum", session_id=session_id, workspace_id=None
        ),
    }


# ── prompt and usage ─────────────────────────────────────────────────────────


def test_system_prompt_carries_all_six_sections_without_constraints_data():
    for section in SUMMARIZE_SECTIONS:
        assert section in SUMMARIZE_SYSTEM_PROMPT
    assert "[Constraints]" not in SUMMARIZE_SECTIONS


def test_build_messages_includes_prior_summary_and_excerpt():
    messages = build_summarize_messages("human: hi", "[Goal] keep this")
    assert messages[0].content == SUMMARIZE_SYSTEM_PROMPT
    human = messages[1].content
    assert "[Goal] keep this" in human
    assert "human: hi" in human


def test_extract_usage_prefers_provider_metadata():
    result = AIMessage(
        content="[Goal] g",
        usage_metadata={"input_tokens": 120, "output_tokens": 30, "total_tokens": 150},
    )
    usage = extract_usage(result, "some prompt text")
    assert usage["inputTokens"] == 120
    assert usage["outputTokens"] == 30
    assert usage["totalTokens"] == 150
    assert usage["source"] == "real"


def test_extract_usage_falls_back_to_local_estimate():
    result = AIMessage(content="[Goal] g")
    usage = extract_usage(result, "some longer prompt text for estimation")
    assert usage["source"] == "estimated"
    assert usage["inputTokens"] > 0


class _FakeLLM:
    """Legacy provider-SDK double. Kept only to prove it is no longer used."""

    def __init__(self, message: AIMessage):
        self._message = message

    async def ainvoke(self, messages: Any) -> AIMessage:
        assert messages
        return self._message


def _dispatch_grant() -> dict[str, Any]:
    return {
        "provider": "deepseek",
        "apiTypeId": "openai-chat-completions",
        "apiTypeVersion": 1,
        "operation": "chat",
        "toolsSupported": False,
        "visionSupported": False,
    }


def _openai_summary_response() -> dict[str, Any]:
    return {
        "id": "chatcmpl-summary",
        "object": "chat.completion",
        "created": 1,
        "model": "m1",
        "choices": [
            {
                "index": 0,
                "message": {"role": "assistant", "content": "[Goal] g\n[Work State] Active: T1"},
                "finish_reason": "stop",
            }
        ],
        "usage": {"prompt_tokens": 10, "completion_tokens": 4, "total_tokens": 14},
    }


async def _run_against_fake_cp(responder) -> tuple[str, dict[str, Any], list[dict[str, Any]]]:
    """Run `summarize_with_llm` against a loopback fake CP dispatch endpoint."""
    envelopes: list[dict[str, Any]] = []

    async def handle(reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        try:
            head = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), timeout=10)
            headers = {}
            for line in head.decode("latin-1").split("\r\n")[1:]:
                if ":" in line:
                    key, value = line.split(":", 1)
                    headers[key.strip().lower()] = value.strip()
            length = int(headers.get("content-length", "0"))
            raw = await asyncio.wait_for(reader.readexactly(length), timeout=10) if length else b""
            envelope = json.loads(raw)
            envelopes.append(envelope)
            # CP forwards the decoded bytes verbatim; the fake provider replies.
            body_bytes = base64.b64decode(envelope["bodyBase64"])
            reply = responder(json.loads(body_bytes))
            payload = json.dumps(reply).encode("utf-8")
            writer.write(
                b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                + f"Content-Length: {len(payload)}\r\nConnection: close\r\n\r\n".encode("latin-1")
                + payload
            )
            await writer.drain()
        finally:
            writer.close()
            await writer.wait_closed()

    server = await asyncio.start_server(handle, "127.0.0.1", 0)
    try:
        port = server.sockets[0].getsockname()[1]
        from xihe_agent.llm.api_request import chat_type
        from xihe_agent.llm.api_sender import CpDispatch

        summary, usage = await summarize_with_llm(
            chat_type("openai-chat-completions", 1),
            _dispatch_grant(),
            CpDispatch(
                cp_url=f"http://127.0.0.1:{port}",
                run_lease=make_run_lease(
                    run_id="run-sum", session_id="s-1", workspace_id=None
                ),
                run_id="run-sum",
                connection_revision=1,
            ),
            "human: do the thing",
            None,
            request_id="req-sum",
            timeout=10,
            model="m1",
            max_tokens=1024,
            temperature=0.3,
        )
        return summary, usage, envelopes
    finally:
        server.close()
        await server.wait_closed()


@pytest.mark.asyncio
async def test_summarize_returns_content_and_usage_via_cp_dispatch():
    """task-1301: the old double took an `llm` object and called `ainvoke`.

    That surface is gone; summarize renders the body itself and posts the base64
    envelope. Asserting on the envelope proves both the content and the fact that
    the provider credential never leaves CP.
    """
    summary, usage, envelopes = await _run_against_fake_cp(lambda _body: _openai_summary_response())

    assert summary.startswith("[Goal] g")
    assert usage["source"] == "real"
    assert usage["inputTokens"] == 10
    assert len(envelopes) == 1
    envelope = envelopes[0]
    assert envelope["apiTypeId"] == "openai-chat-completions"
    assert envelope["runId"] == "run-sum"
    assert "apiKey" not in envelope and "baseUrl" not in envelope
    forwarded = json.loads(base64.b64decode(envelope["bodyBase64"]))
    assert forwarded["model"] == "m1"
    assert forwarded["messages"][0]["role"] == "system"
    assert "human: do the thing" in forwarded["messages"][-1]["content"]


# ── route contract ──────────────────────────────────────────────────────────


def _install_lease(monkeypatch, error: Exception | None = None) -> None:
    async def fake_redeem(
        _payload: dict[str, Any],
        *,
        run_lease: str | None = None,
        service_token: str | None = None,
    ) -> dict[str, Any]:
        assert (run_lease is None) != (service_token is None)
        if error is not None:
            raise error
        return {
            "provider": "deepseek",
            "routeProvider": "deepseek",
            "apiKey": "sk-test",
            "baseUrl": "http://localhost:1",
            "model": "m1",
            "connectionRevision": 1,
            # task-1203: the summarize hop now dispatches through CP, so the lease
            # must name the apiType it is bound to (the route fails closed without it).
            "apiTypeId": "openai-chat-completions",
            "apiTypeVersion": 1,
            "operation": "chat",
        }

    monkeypatch.setattr(main_module.config_client, "redeem_provider_lease", fake_redeem)


def _run_config() -> dict[str, Any]:
    return {
        "values": {"model-config": {}},
        "digest": "digest-fixture",
        "boundsRevision": "bounds-fixture",
        "capturedAt": "2026-12-08T00:00:00Z",
    }


def test_summarize_endpoint_returns_summary_and_usage(monkeypatch):
    """task-1203: the route no longer builds an `llm` object (`create_llm` is not
    called on this hop). It dispatches through CP, so the double is a CP endpoint
    and the assertion moved onto the envelope the Agent would post."""
    _install_lease(monkeypatch)
    captured: dict[str, Any] = {}

    async def fake_summarize(api_type, grant, dispatch, text, prior_summary, **kwargs):
        captured.update({"api_type": api_type, "grant": grant, "dispatch": dispatch, "text": text, **kwargs})
        return "[Goal] ship it\n[Recent] r", {
            "source": "real",
            "inputTokens": 20,
            "outputTokens": 5,
            "totalTokens": 25,
        }

    monkeypatch.setattr("xihe_agent.api.misc.summarize_with_llm", fake_summarize)
    client = TestClient(agent_app)

    resp = client.post(
        "/internal/v1/agent/summarize",
        json={
            "sessionId": "s-1",
            "runId": "",
            "provider": "deepseek",
            "model": "m1",
            "credentialLease": "pl_test",
            "providerConnectionId": "conn-1",
            "connectionRevision": 1,
            "text": "human: hello",
            "runConfig": _run_config(),
        },
        headers=_lease_headers(),
    )

    assert resp.status_code == 200
    body = resp.json()
    assert body["summary"].startswith("[Goal] ship it")
    assert body["usage"]["inputTokens"] == 20
    assert body["usage"]["model"] == "deepseek/m1"
    assert body["usage"]["source"] == "real"
    # CP owns the credential; the Agent passes a dispatch target, not a provider key.
    assert captured["text"] == "human: hello"
    # The redeemed lease may still carry `apiKey` (CP redeems it), but the dispatch
    # target — and only it — decides the endpoint, and the envelope built from it
    # never includes the key (asserted in the CP-dispatch test). This request omits
    # `runId`, so only the endpoint is asserted here.
    assert captured["dispatch"].cp_url


def test_manual_compaction_without_a_run_uses_the_service_token_whitelist(
    monkeypatch,
):
    """Manual compaction has no run subject; it is the connection-scoped hop."""
    _install_lease(monkeypatch)
    captured: dict[str, Any] = {}

    async def fake_summarize(api_type, grant, dispatch, text, prior_summary, **kwargs):
        captured["dispatch"] = dispatch
        return "[Goal] manual", {
            "source": "real",
            "inputTokens": 1,
            "outputTokens": 1,
            "totalTokens": 2,
        }

    monkeypatch.setattr("xihe_agent.api.misc.summarize_with_llm", fake_summarize)
    response = TestClient(agent_app).post(
        "/internal/v1/agent/summarize",
        json={
            "sessionId": "s-1",
            "provider": "deepseek",
            "model": "m1",
            "credentialLease": "pl_test",
            "connectionRevision": 1,
            "text": "human: hello",
            "runConfig": _run_config(),
        },
        headers=DEV_TOKEN,
    )

    assert response.status_code == 200, response.text
    dispatch = captured["dispatch"]
    assert dispatch.service_token == "xihe-agent-test-token"
    assert dispatch.run_lease is None
    assert dispatch.run_id is None


def test_summarize_endpoint_does_not_build_a_provider_llm(monkeypatch):
    """D-1953: there is no provider-SDK branch left to fall back to."""

    def _create_llm(*_args: Any, **_kwargs: Any) -> Any:
        raise AssertionError("summarize must not construct a provider LLM")

    monkeypatch.setattr(main_module, "create_llm", _create_llm)
    _install_lease(monkeypatch)

    async def fake_summarize(*_args: Any, **_kwargs: Any):
        return "[Goal] ok", {"source": "real", "inputTokens": 1, "outputTokens": 1, "totalTokens": 2}

    monkeypatch.setattr("xihe_agent.api.misc.summarize_with_llm", fake_summarize)
    resp = TestClient(agent_app).post(
        "/internal/v1/agent/summarize",
        json={
            "sessionId": "s-1",
            "provider": "deepseek",
            "model": "m1",
            "credentialLease": "pl_test",
            "connectionRevision": 1,
            "text": "human: hello",
            "runConfig": _run_config(),
        },
        headers=_lease_headers(),
    )
    assert resp.status_code == 200


def test_summarize_endpoint_requires_credential_lease():
    client = TestClient(agent_app)

    resp = client.post(
        "/internal/v1/agent/summarize",
        json={"sessionId": "s-1", "text": "human: hello"},
        headers=_lease_headers(),
    )

    assert resp.status_code == 400
    assert resp.json()["code"] == "INVALID_REQUEST"


def test_summarize_endpoint_maps_lease_failure_to_503(monkeypatch):
    _install_lease(monkeypatch, error=RuntimeError("lease unavailable"))
    client = TestClient(agent_app)

    resp = client.post(
        "/internal/v1/agent/summarize",
        json={
            "sessionId": "s-1",
            "text": "human: hello",
            "credentialLease": "pl_dead",
            "runConfig": _run_config(),
        },
        headers=_lease_headers(),
    )

    assert resp.status_code == 503
    assert resp.json()["code"] == "PROVIDER_CONNECTION_UNAVAILABLE"


def test_summarize_endpoint_fails_closed_without_run_config(monkeypatch):
    _install_lease(monkeypatch)

    resp = TestClient(agent_app).post(
        "/internal/v1/agent/summarize",
        json={
            "sessionId": "s-1",
            "provider": "deepseek",
            "model": "m1",
            "credentialLease": "pl_test",
            "connectionRevision": 1,
            "text": "human: hello",
        },
        headers=_lease_headers(),
    )

    assert resp.status_code == 400
    assert resp.json()["code"] == "RUN_CONFIG_MISSING"


def test_summarize_endpoint_fails_closed_with_corrupt_run_config(monkeypatch):
    _install_lease(monkeypatch)

    resp = TestClient(agent_app).post(
        "/internal/v1/agent/summarize",
        json={
            "sessionId": "s-1",
            "provider": "deepseek",
            "model": "m1",
            "credentialLease": "pl_test",
            "connectionRevision": 1,
            "text": "human: hello",
            "runConfig": {"values": "not-an-object", "digest": "d", "boundsRevision": "b"},
        },
        headers=_lease_headers(),
    )

    assert resp.status_code == 400
    assert resp.json()["code"] == "RUN_CONFIG_INVALID"
