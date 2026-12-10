"""Real CP acceptance for Agent -> CP run-Lease calls.

This test never mints a Lease (the signing key stays in CP). It consumes a
Lease that the test operator obtained from a live CP run dispatch:

    XIHE_RUN_LEASE       the xhlease.v1 token
    XIHE_RUN_ID          the run the Lease was minted for
    XIHE_RUN_SESSION_ID  the session the Lease was minted for
    XIHE_RUN_WORKSPACE_ID (optional) workspace the Lease was minted for

Run with:
    uv run pytest tests/integration/test_run_lease_real_cp.py -v

The assertions are the target contract: CP must read x-xh-run-lease, accept the
bound run/session/workspace, and reject a cross-run declaration. A failure here
is a CP-side blocker, not a mock success.
"""

from __future__ import annotations

import os
import uuid

import httpx
import pytest

pytestmark = [pytest.mark.integration]

CP_URL = os.environ.get("XIHE_CP_URL", "http://localhost:12631").rstrip("/")
RUN_LEASE = (os.environ.get("XIHE_RUN_LEASE") or "").strip()
RUN_ID = (os.environ.get("XIHE_RUN_ID") or "").strip()
SESSION_ID = (os.environ.get("XIHE_RUN_SESSION_ID") or "").strip()
WORKSPACE_ID = (os.environ.get("XIHE_RUN_WORKSPACE_ID") or "").strip()

pytestmark.append(
    pytest.mark.skipif(
        not (RUN_LEASE and RUN_ID and SESSION_ID),
        reason="requires a CP-issued XIHE_RUN_LEASE/XIHE_RUN_ID/XIHE_RUN_SESSION_ID",
    )
)


def _headers(**extra: str) -> dict[str, str]:
    headers = {"x-xh-run-lease": RUN_LEASE, **extra}
    if WORKSPACE_ID:
        headers.setdefault("X-Workspace-Id", WORKSPACE_ID)
    return headers


def test_cp_accepts_a_bound_lease_for_the_context_snapshot() -> None:
    response = httpx.get(
        f"{CP_URL}/internal/v1/context/{SESSION_ID}/snapshot",
        headers=_headers(),
        timeout=15,
    )

    assert response.status_code == 200, response.text
    assert response.json().get("aggregate_id") == SESSION_ID


def test_cp_rejects_a_cross_run_declaration() -> None:
    response = httpx.get(
        f"{CP_URL}/internal/v1/context/{SESSION_ID}/snapshot",
        headers=_headers(**{"X-Chat-Run-Id": str(uuid.uuid4())}),
        timeout=15,
    )

    assert response.status_code == 403, response.text
    assert response.json().get("code") == "RUN_LEASE_SCOPE_DENIED"


def test_cp_rejects_a_missing_lease() -> None:
    response = httpx.get(
        f"{CP_URL}/internal/v1/context/{SESSION_ID}/snapshot",
        headers={"X-Workspace-Id": WORKSPACE_ID} if WORKSPACE_ID else {},
        timeout=15,
    )

    assert response.status_code == 401, response.text
    assert response.json().get("code") == "RUN_LEASE_MISSING"
