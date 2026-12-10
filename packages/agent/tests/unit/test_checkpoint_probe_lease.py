"""The E2E checkpoint probe is a CP dispatch hop and must carry a run Lease."""

from __future__ import annotations

from typing import Any
from uuid import uuid4

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient
from run_lease_support import make_run_lease

import xihe_agent.api.checkpoint_probe as probe_module

DEV_AUTH = {"Authorization": "Bearer xihe-agent-test-token"}
app = FastAPI()
app.include_router(probe_module.router)


def _body(session_id: str, workspace_id: str) -> dict[str, Any]:
    return {
        "operation": "round-trip",
        "sessionId": session_id,
        "userId": str(uuid4()),
        "workspaceId": workspace_id,
    }


@pytest.fixture
def probe_calls(monkeypatch: pytest.MonkeyPatch) -> list[dict[str, Any]]:
    calls: list[dict[str, Any]] = []

    async def fake_probe(**kwargs: Any) -> dict[str, Any]:
        calls.append(kwargs)
        return {"status": "ok"}

    monkeypatch.setattr(probe_module, "run_checkpoint_saver_probe", fake_probe)
    return calls


def test_probe_forwards_the_dispatch_lease(probe_calls: list[dict[str, Any]]) -> None:
    session_id = str(uuid4())
    workspace_id = str(uuid4())
    lease = make_run_lease(
        run_id=str(uuid4()),
        session_id=session_id,
        workspace_id=workspace_id,
    )

    response = TestClient(app).post(
        "/internal/v1/agent/checkpoint-probe",
        json=_body(session_id, workspace_id),
        headers={**DEV_AUTH, "X-Run-Token": lease},
    )

    assert response.status_code == 200
    assert probe_calls[0]["run_lease"] == lease


def test_probe_fails_closed_without_a_lease(probe_calls: list[dict[str, Any]]) -> None:
    response = TestClient(app).post(
        "/internal/v1/agent/checkpoint-probe",
        json=_body(str(uuid4()), str(uuid4())),
        headers=DEV_AUTH,
    )

    assert response.status_code == 401
    assert response.json()["detail"]["code"] == "RUN_LEASE_MISSING"
    assert probe_calls == []


def test_probe_rejects_an_expired_lease(probe_calls: list[dict[str, Any]]) -> None:
    session_id = str(uuid4())
    workspace_id = str(uuid4())
    lease = make_run_lease(
        run_id=str(uuid4()),
        session_id=session_id,
        workspace_id=workspace_id,
        expires_in=-60,
    )

    response = TestClient(app).post(
        "/internal/v1/agent/checkpoint-probe",
        json=_body(session_id, workspace_id),
        headers={**DEV_AUTH, "X-Run-Token": lease},
    )

    assert response.status_code == 401
    assert response.json()["detail"]["code"] == "RUN_LEASE_EXPIRED"
    assert probe_calls == []


def test_probe_rejects_a_lease_from_another_session(probe_calls: list[dict[str, Any]]) -> None:
    workspace_id = str(uuid4())
    lease = make_run_lease(
        run_id=str(uuid4()),
        session_id=str(uuid4()),
        workspace_id=workspace_id,
    )

    response = TestClient(app).post(
        "/internal/v1/agent/checkpoint-probe",
        json=_body(str(uuid4()), workspace_id),
        headers={**DEV_AUTH, "X-Run-Token": lease},
    )

    assert response.status_code == 403
    assert response.json()["detail"]["code"] == "RUN_LEASE_SCOPE_DENIED"
    assert probe_calls == []
