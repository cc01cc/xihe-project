"""Judge and template-probe have no run; they use the service-token whitelist."""

from __future__ import annotations

from typing import Any

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

import xihe_agent.api.judge as judge_module
import xihe_agent.api.template_probe as probe_module
from xihe_agent.llm.api_sender import CpDispatch

DEV_AUTH = {"Authorization": "Bearer xihe-agent-test-token"}

app = FastAPI()
app.include_router(judge_module.router)
app.include_router(probe_module.router)


@pytest.mark.asyncio
async def test_judge_hop_builds_a_connection_scoped_service_token_dispatch(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    captured: dict[str, Any] = {}

    async def fake_run_judge(*_args: Any, **kwargs: Any) -> dict[str, Any]:
        captured["dispatch"] = kwargs["dispatch"]
        return {
            "verdictText": "ok",
            "latencyMs": 1,
            "promptTokens": 0,
            "completionTokens": 0,
        }

    monkeypatch.setattr(judge_module, "_run_judge", fake_run_judge)
    response = TestClient(app).post(
        "/internal/v1/agent/judge/decide",
        json={
            "modelName": "m1",
            "prompt": "decide",
            "judgeCredentialLease": "pl_test",
            "apiTypeId": "openai-chat-completions",
            "apiTypeVersion": 1,
        },
        headers={**DEV_AUTH, "X-Request-Id": "req-judge"},
    )

    assert response.status_code == 200, response.text
    dispatch = captured["dispatch"]
    assert isinstance(dispatch, CpDispatch)
    assert dispatch.service_token == "xihe-agent-test-token"
    assert dispatch.run_lease is None
    assert dispatch.run_id is None


@pytest.mark.asyncio
async def test_template_probe_builds_a_connection_scoped_service_token_dispatch(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    captured: dict[str, Any] = {}

    async def fake_run_probe(*_args: Any, **kwargs: Any) -> dict[str, Any]:
        captured["dispatch"] = kwargs["dispatch"]
        return {"httpStatus": 200, "first200": "ok", "elapsedMs": 1}

    monkeypatch.setattr(probe_module, "_run_probe", fake_run_probe)
    response = TestClient(app).post(
        "/internal/v1/agent/template-probe",
        json={
            "apiTypeId": "openai-chat-completions",
            "apiTypeVersion": 1,
            "bodySource": '{"model":"${xh.model}","messages":[]}',
            "model": "m1",
            "connectionRevision": 3,
            "credentialLease": "pl_test",
        },
        headers={**DEV_AUTH, "X-Request-Id": "req-probe"},
    )

    assert response.status_code == 200, response.text
    dispatch = captured["dispatch"]
    assert isinstance(dispatch, CpDispatch)
    assert dispatch.service_token == "xihe-agent-test-token"
    assert dispatch.run_lease is None
    assert dispatch.run_id is None
