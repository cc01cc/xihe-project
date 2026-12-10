"""Run-bound Lease handling for Agent -> CP calls.

CP hands the lease to the Agent through ``X-Run-Token`` at dispatch time.
The Agent must never forward that credential as a static service token: every
run-scoped CP/Runtime request carries it in ``x-xh-run-lease`` instead.

The Agent cannot verify the HMAC signature (the signing key stays in CP and
Runtime). It still decodes the signed envelope to fail closed on the two
conditions the process can check locally without the key:

* the lease is already expired; and
* the run / session / workspace declared by the lease contradicts the Run
  context the Agent is about to use.

CP and Runtime remain the signature and revocation authorities.
"""

from __future__ import annotations

import base64
import json
from collections.abc import Mapping
from dataclasses import dataclass
from datetime import UTC, datetime
from typing import Any

RUN_LEASE_HEADER = "x-xh-run-lease"
DISPATCH_LEASE_HEADER = "X-Run-Token"
LEASE_PREFIX = "xhlease.v1"
LEASE_AUDIENCE = "xihe-run-bound"


class RunLeaseError(RuntimeError):
    """A run-scoped call cannot be authenticated under the current context."""

    def __init__(self, code: str, detail: str = "") -> None:
        self.code = code
        self.detail = detail
        super().__init__(detail or code)


@dataclass(frozen=True)
class RunLease:
    token: str
    run_id: str
    session_id: str
    workspace_id: str | None
    expires_at: datetime


def _decode_payload(token: str) -> dict[str, Any]:
    parts = token.split(".")
    if len(parts) != 4 or parts[0] != "xhlease" or parts[1] != "v1" or not parts[2]:
        raise RunLeaseError("RUN_LEASE_INVALID", "run lease is not an xhlease.v1 token")
    payload_b64 = parts[2]
    padding = "=" * (-len(payload_b64) % 4)
    try:
        raw = base64.urlsafe_b64decode(payload_b64 + padding)
        payload = json.loads(raw.decode("utf-8"))
    except (ValueError, UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise RunLeaseError("RUN_LEASE_INVALID", "run lease payload is not decodable") from exc
    if not isinstance(payload, dict):
        raise RunLeaseError("RUN_LEASE_INVALID", "run lease payload is not an object")
    return payload


def _parse_expiry(raw_exp: Any) -> datetime:
    if not isinstance(raw_exp, str):
        raise RunLeaseError("RUN_LEASE_INVALID", "run lease has no expiry")
    try:
        expires_at = datetime.fromisoformat(raw_exp.replace("Z", "+00:00"))
    except ValueError as exc:
        raise RunLeaseError("RUN_LEASE_INVALID", "run lease expiry is not an instant") from exc
    return expires_at if expires_at.tzinfo is not None else expires_at.replace(tzinfo=UTC)


def _claims(value: str) -> RunLease:
    payload = _decode_payload(value)
    version = payload.get("v")
    if version != 1:
        raise RunLeaseError("RUN_LEASE_INVALID", "run lease version is unsupported")
    if payload.get("aud") != LEASE_AUDIENCE:
        raise RunLeaseError("RUN_LEASE_INVALID", "run lease audience is not xihe-run-bound")
    run_id = payload.get("runId")
    session_id = payload.get("sessionId")
    workspace_id = payload.get("workspaceId")
    if not isinstance(run_id, str) or not run_id.strip():
        raise RunLeaseError("RUN_LEASE_INVALID", "run lease has no runId")
    if not isinstance(session_id, str) or not session_id.strip():
        raise RunLeaseError("RUN_LEASE_INVALID", "run lease has no sessionId")
    if workspace_id is not None and (not isinstance(workspace_id, str) or not workspace_id.strip()):
        raise RunLeaseError("RUN_LEASE_INVALID", "run lease workspaceId is invalid")
    return RunLease(
        token=value,
        run_id=run_id,
        session_id=session_id,
        workspace_id=workspace_id,
        expires_at=_parse_expiry(payload.get("exp")),
    )


def parse_run_lease(token: str, *, now: datetime | None = None) -> RunLease:
    """Decode the lease envelope and fail closed on shape or expiry."""
    value = (token or "").strip()
    if not value:
        raise RunLeaseError("RUN_LEASE_MISSING", "run lease is required")
    lease = _claims(value)
    if lease.expires_at <= (now or datetime.now(UTC)):
        raise RunLeaseError("RUN_LEASE_EXPIRED", "run lease is expired")
    return lease


def validate_run_scope(
    lease: RunLease,
    *,
    run_id: str | None = None,
    session_id: str | None = None,
    workspace_id: str | None = None,
) -> RunLease:
    """Reject a lease whose signed scope contradicts the Run context."""
    if run_id and str(run_id) != lease.run_id:
        raise RunLeaseError("RUN_LEASE_SCOPE_DENIED", "run lease does not cover this run")
    if session_id and str(session_id) != lease.session_id:
        raise RunLeaseError("RUN_LEASE_SCOPE_DENIED", "run lease does not cover this session")
    if workspace_id and (lease.workspace_id is None or str(workspace_id) != lease.workspace_id):
        raise RunLeaseError("RUN_LEASE_SCOPE_DENIED", "run lease does not cover this workspace")
    return lease


def read_dispatch_lease(
    headers: Mapping[str, str],
    *,
    run_id: str | None = None,
    session_id: str | None = None,
    workspace_id: str | None = None,
    now: datetime | None = None,
) -> RunLease:
    """Read the lease CP supplied on dispatch.

    ``X-Run-Token`` is CP's dispatch alias. ``x-xh-run-lease`` is accepted on
    the same boundary so a direct internal caller can use the canonical name.
    """
    raw = (
        headers.get(DISPATCH_LEASE_HEADER)
        or headers.get(DISPATCH_LEASE_HEADER.lower())
        or headers.get(RUN_LEASE_HEADER)
        or headers.get("X-XH-Run-Lease")
        or ""
    ).strip()
    lease = parse_run_lease(raw, now=now)
    return validate_run_scope(
        lease, run_id=run_id, session_id=session_id, workspace_id=workspace_id
    )


def lease_headers(lease: str | RunLease) -> dict[str, str]:
    token = lease.token if isinstance(lease, RunLease) else (lease or "").strip()
    if not token:
        raise RunLeaseError("RUN_LEASE_MISSING", "run lease is required")
    return {RUN_LEASE_HEADER: token}


def require_context_lease(
    context: Any,
    *,
    run_id: str | None = None,
    session_id: str | None = None,
    workspace_id: str | None = None,
    now: datetime | None = None,
) -> RunLease:
    """Read this Run's lease from ``context.metadata['runLease']``."""
    metadata = getattr(context, "metadata", None)
    if not isinstance(metadata, Mapping):
        raise RunLeaseError("RUN_LEASE_MISSING", "run context has no metadata")
    raw = metadata.get("runLease")
    if raw is None:
        raise RunLeaseError("RUN_LEASE_MISSING", "run context has no run Leases")
    lease = parse_run_lease(str(raw), now=now)
    return validate_run_scope(
        lease,
        run_id=run_id if run_id is not None else metadata.get("runId"),
        session_id=session_id if session_id is not None else metadata.get("sessionId"),
        workspace_id=workspace_id if workspace_id is not None else metadata.get("workspaceId"),
    )
