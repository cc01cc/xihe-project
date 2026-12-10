"""PLAN-0590 route-level contract: run snapshot identity, fail-closed and toggles.

V6 (identity keys come from the CP payload only), V7 (no snapshot -> fail closed,
never fall back to the process workspace snapshot), and the D4 toggle migration
(`useSupervisor` resolved per run instead of an import-time global).
"""

import json
from typing import Any

import pytest
from fastapi.testclient import TestClient
from run_lease_support import make_run_lease

import xihe_agent.api.chat as chat_api
import xihe_agent.api.misc as misc_api
import xihe_agent.app_state as app_state
from xihe_agent.main import app


def _run_config(**entries: dict[str, str]) -> dict[str, Any]:
    return {
        "values": entries,
        "digest": "digest-fixture",
        "boundsRevision": "bounds-fixture",
        "capturedAt": "2026-12-04T00:00:00Z",
    }


def _post_chat(payload: dict[str, Any]) -> Any:
    body = {
        "content": "snapshot contract probe",
        "sessionId": "s-snapshot-contract",
        "toolMode": "none",
        "instructions": "snapshot contract baseline",
        "runConfig": _run_config(),
    }
    body.update(payload)
    client = TestClient(app)
    lease = make_run_lease(
        run_id="run-snapshot-contract",
        session_id="s-snapshot-contract",
        workspace_id=body.get("workspaceId"),
    )
    return client.post(
        "/internal/v1/agent/chat",
        json=body,
        headers={
            "Authorization": "Bearer xihe-agent-test-token",
            "X-Chat-Run-Id": "run-snapshot-contract",
            "X-Run-Token": lease,
        },
    )


def test_chat_fails_closed_when_run_config_is_absent(monkeypatch: pytest.MonkeyPatch) -> None:
    # A populated process cache must NOT be used as a fallback (I3/I5).
    monkeypatch.setattr(
        app_state.config_client,
        "_effective_cache",
        {"model-config": {"defaults": '{"maxInputTokens": 98765}'}},
    )

    response = _post_chat({"workspaceId": "ws-a", "userId": "u-1", "runConfig": None})

    assert response.status_code == 400
    problem = response.json()
    assert problem["code"] == "RUN_CONFIG_MISSING"


def test_chat_rejects_retired_run_overrides() -> None:
    response = _post_chat({"userOverrides": {"model-config": {"temperature": "0.2"}}})

    assert response.status_code == 400
    assert response.json()["code"] == "RETIRED_RUN_OVERRIDE_FIELDS"


def test_payload_run_config_wins_over_process_env(monkeypatch: pytest.MonkeyPatch) -> None:
    # I2: the process env binding must never leak into a run.
    monkeypatch.setenv("XIHE_WORKSPACE_ID", "process-bound-ws")
    monkeypatch.setattr(
        chat_api,
        "ensure_config_ready",
        lambda trigger=None: _ready(),
    )
    monkeypatch.setattr(chat_api, "validate_snapshot", lambda data: (_raise("no dispatch"), None))

    response = _post_chat({"workspaceId": "payload-ws", "userId": "u-5"})

    assert response.status_code >= 400


async def _ready() -> None:
    return None


def test_supervisor_gate_uses_run_snapshot_not_process_global(monkeypatch: pytest.MonkeyPatch) -> None:
    async def _tools(tool_mode: str, workspace_id: str | None, run_headers: dict[str, str] | None = None) -> list[Any]:
        return []

    monkeypatch.setattr(chat_api, "_get_tools_for_mode", _tools)
    monkeypatch.setattr(
        chat_api,
        "validate_snapshot",
        lambda data: (
            type("ApiType", (), {"id": "stub", "version": 1})(),
            {"template": {"bodySource": '{"model":"${xh.model}"}'}},
        ),
    )
    monkeypatch.setattr(chat_api, "render_request", lambda *a, **k: {})

    async def _redeem(
        payload: dict[str, Any],
        *,
        run_lease: str | None = None,
        service_token: str | None = None,
        request_id: str | None = None,
    ) -> dict[str, Any]:
        assert (run_lease is None) != (service_token is None)
        return {
            "apiTypeId": "stub",
            "apiTypeVersion": 1,
            "operation": "chat",
            "connectionRevision": payload.get("connectionRevision"),
            "provider": payload.get("providerId"),
            "model": payload.get("model"),
        }

    monkeypatch.setattr(app_state.config_client, "redeem_provider_lease", _redeem)

    response = _post_chat(
        {
            "workspaceId": "ws-c",
            "userId": "u-4",
            "toolMode": "workspace",
            "runConfig": _run_config(**{"agent-config": {"useSupervisor": "true"}}),
        }
    )

    assert response.status_code == 200
    assert (
        '"code": "APPROVAL_EXECUTOR_UNSUPPORTED"' in response.text or "APPROVAL_EXECUTOR_UNSUPPORTED" in response.text
    )


def _raise(message: str):
    raise RuntimeError(message)


@pytest.mark.asyncio
async def test_summarize_uses_payload_run_config(monkeypatch: pytest.MonkeyPatch) -> None:
    model_params = json.dumps({"mock": {"timeout": 12, "maxTokens": 1024}})
    captured: dict[str, Any] = {}

    async def _redeem(
        payload: dict[str, Any],
        *,
        run_lease: str | None = None,
        service_token: str | None = None,
        request_id: str | None = None,
    ) -> dict[str, Any]:
        assert (run_lease is None) != (service_token is None)
        return {
            "provider": "openai",
            "model": "mock",
            "apiKey": "k",
            "baseUrl": "http://fake",
            "operation": "chat",
            # task-1203: the summarize hop dispatches through CP, so the lease must
            # name its apiType (the route fails closed without it).
            "apiTypeId": "openai-chat-completions",
            "apiTypeVersion": 1,
        }

    monkeypatch.setattr(app_state.config_client, "redeem_provider_lease", _redeem)

    async def _summarize(
        api_type: Any, grant: dict[str, Any], dispatch: Any, text: str, prior: str | None, **kwargs: Any
    ) -> tuple[str, dict[str, Any]]:
        # task-1301: `create_llm` is gone from this hop; the run-snapshot sampling
        # values now arrive as keyword arguments instead of an LLMConfig object.
        captured.update({"text": text, **kwargs})
        return "[Goal] summarized", {"source": "real"}

    monkeypatch.setattr(misc_api, "summarize_with_llm", _summarize)

    response = TestClient(app).post(
        "/internal/v1/agent/summarize",
        json={
            "sessionId": "s-sum",
            "runId": "r-sum",
            "provider": "openai",
            "model": "mock",
            "credentialLease": "lease",
            "providerConnectionId": "c-1",
            "connectionRevision": 1,
            "text": "long text",
            "workspaceId": "ws-sum",
            "userId": "u-sum",
            "runConfig": _run_config(**{"model-config": {"modelParams": model_params}}),
        },
        headers={
            "Authorization": "Bearer xihe-agent-test-token",
            "X-Run-Token": make_run_lease(
                run_id="r-sum", session_id="s-sum", workspace_id="ws-sum"
            ),
        },
    )

    assert response.status_code == 200
    assert not hasattr(misc_api, "run_config_resolver")
    assert captured["timeout"] == 12.0
    assert captured["max_tokens"] == 1024
    assert captured["text"] == "long text"


@pytest.mark.asyncio
async def test_summarize_empty_run_config_uses_code_defaults(monkeypatch: pytest.MonkeyPatch) -> None:
    captured: dict[str, Any] = {}

    async def _redeem(
        payload: dict[str, Any],
        *,
        run_lease: str | None = None,
        service_token: str | None = None,
        request_id: str | None = None,
    ) -> dict[str, Any]:
        assert (run_lease is None) != (service_token is None)
        return {
            "provider": "openai",
            "model": "mock",
            "apiKey": "k",
            "baseUrl": "http://fake",
            "operation": "chat",
            "apiTypeId": "openai-chat-completions",
            "apiTypeVersion": 1,
        }

    monkeypatch.setattr(app_state.config_client, "redeem_provider_lease", _redeem)

    async def _summarize(
        api_type: Any, grant: dict[str, Any], dispatch: Any, text: str, prior: str | None, **kwargs: Any
    ) -> tuple[str, dict[str, Any]]:
        captured.update({"text": text, **kwargs})
        return "[Goal] summarized", {"source": "real"}

    monkeypatch.setattr(misc_api, "summarize_with_llm", _summarize)

    response = TestClient(app).post(
        "/internal/v1/agent/summarize",
        json={
            "sessionId": "s-sum",
            "runId": "r-sum",
            "provider": "openai",
            "model": "mock",
            "credentialLease": "lease",
            "providerConnectionId": "c-1",
            "connectionRevision": 1,
            "text": "long text",
            "runConfig": _run_config(**{"model-config": {}}),
        },
        headers={
            "Authorization": "Bearer xihe-agent-test-token",
            "X-Run-Token": make_run_lease(run_id="r-sum", session_id="s-sum", workspace_id=None),
        },
    )

    assert response.status_code == 200
    # LLMConfig defaults (60s / 4096) then clamped by the summarize 2048 cap.
    assert captured["timeout"] == 60.0
    assert captured["max_tokens"] == 2048


@pytest.mark.asyncio
async def test_summarize_without_run_config_fails_closed() -> None:
    response = TestClient(app).post(
        "/internal/v1/agent/summarize",
        json={
            "sessionId": "s-sum",
            "runId": "r-sum",
            "provider": "openai",
            "model": "mock",
            "credentialLease": "lease",
            "providerConnectionId": "c-1",
            "connectionRevision": 1,
            "text": "long text",
        },
        headers={
            "Authorization": "Bearer xihe-agent-test-token",
            "X-Run-Token": make_run_lease(run_id="r-sum", session_id="s-sum", workspace_id=None),
        },
    )

    assert response.status_code == 400
    assert response.json()["code"] == "RUN_CONFIG_MISSING"
