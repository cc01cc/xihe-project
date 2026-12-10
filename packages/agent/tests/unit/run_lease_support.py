"""Unsigned run-Lease fixtures for Agent-side tests.

The Agent intentionally does not hold the HMAC key, so its local checks only
decode the envelope. A fixed signature is therefore enough for unit tests;
real-CP integration tests must use a Lease minted by CP.
"""

from __future__ import annotations

import base64
import json
from datetime import UTC, datetime, timedelta


def _b64(payload: bytes) -> str:
    return base64.urlsafe_b64encode(payload).decode("ascii").rstrip("=")


def make_run_lease(
    *,
    run_id: str = "run-fixture",
    session_id: str = "session-fixture",
    workspace_id: str | None = "workspace-fixture",
    expires_in: int = 3600,
    audience: str = "xihe-run-bound",
    version: int = 1,
) -> str:
    now = datetime.now(UTC)
    payload = {
        "v": version,
        "jti": "00000000-0000-4000-8000-000000000001",
        "runId": run_id,
        "sessionId": session_id,
        "workspaceId": workspace_id,
        "aud": audience,
        "ops": 2047,
        "iat": now.isoformat().replace("+00:00", "Z"),
        "exp": (now + timedelta(seconds=expires_in)).isoformat().replace("+00:00", "Z"),
    }
    head = "xhlease.v1." + _b64(json.dumps(payload, separators=(",", ":")).encode())
    return head + ".fixture-signature"
