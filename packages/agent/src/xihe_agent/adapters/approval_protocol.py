"""Support module split out of `approval_tool.py` (task-1335).

Moved verbatim; the original module re-exports these names so existing
imports keep resolving.
"""

from __future__ import annotations

import hashlib
import json
import os
import re
from collections.abc import Awaitable, Callable
from datetime import UTC, datetime
from typing import Any, TypeGuard

from loguru import logger
from pydantic import BaseModel, Field

from xihe_agent.interfaces.context import AgentContext
from xihe_agent.interfaces.tool import CheckpointSafeToolSchema

ApprovalEventSink = Callable[[dict[str, Any]], Awaitable[None]]


APPROVAL_EVENT_SINK_KEY = "_approval_event_sink"


class ApprovalTerminalError(RuntimeError):
    """Terminal error raised when an approval gate cannot continue a run."""

    code = "APPROVAL_FAILED"


class ApprovalRejectedError(ApprovalTerminalError):
    code = "APPROVAL_REJECTED"


class ApprovalExpiredError(ApprovalTerminalError):
    code = "APPROVAL_EXPIRED"


class ApprovalExecutorUnsupportedError(ApprovalTerminalError):
    code = "APPROVAL_EXECUTOR_UNSUPPORTED"


class ApprovalProtocolError(ApprovalTerminalError):
    """Terminal: the CP gate approval signal violated the frozen contract.

    Fail-closed companion for malformed/mismatched 409 APPROVAL_REQUIRED
    extensions (PLAN-0328 T1.9): no waiter may be registered from them and the
    call must not be retried.
    """

    code = "APPROVAL_FAILED"


class ApprovalRetryFailedError(ApprovalTerminalError):
    """Terminal: the single post-grant retry did not succeed (fail closed).

    A second 409/403 or any other retry-side MCP failure ends the approval flow
    for this call; the Agent never retries a third time.
    """

    code = "APPROVAL_FAILED"


APPROVAL_DETAILS_PREVIEW_LIMIT = 500


APPROVAL_FEEDBACK_LIMIT = 512


APPROVAL_REQUEST_ID_PATTERN = re.compile(r"^[A-Za-z0-9-]{1,128}$")


EXTERNAL_WAIT_CEILING_S = 3600.0


REQUEST_APPROVAL_ENVELOPE_VERSION = "request-approval-envelope.v1"


CHECKPOINT_SAFE_APPROVAL_INPUT_MAX_LENGTH = 65536


REQUEST_APPROVAL_CHECKPOINT_SAFE_SCHEMA = CheckpointSafeToolSchema(
    version=REQUEST_APPROVAL_ENVELOPE_VERSION,
    input_schema={
        "type": "object",
        "properties": {
            "action": {"type": "string", "maxLength": CHECKPOINT_SAFE_APPROVAL_INPUT_MAX_LENGTH},
            "details": {"type": "string", "maxLength": CHECKPOINT_SAFE_APPROVAL_INPUT_MAX_LENGTH},
        },
        "required": ["action"],
        "additionalProperties": False,
    },
    output_schema={
        "type": "object",
        "properties": {
            "requestId": {"type": "string", "maxLength": 64},
            "status": {
                "type": "string",
                "enum": ["approved", "rejected", "expired", "error"],
            },
            # Rejection feedback is capped at APPROVAL_FEEDBACK_LIMIT (512) before
            # it reaches the coordinator; 2048 is the draft baseline with headroom.
            # Only meaningful for status=rejected; "" otherwise.
            "feedback": {"type": "string", "maxLength": 2048},
        },
        "required": ["requestId", "status"],
        "additionalProperties": False,
    },
)


APPROVAL_RESUME_LOOKUP_KEY = "_approval_resume_lookup"


ApprovalResumeLookup = Callable[[str], Awaitable[dict[str, Any] | None]]


APPROVAL_RESUME_STATE_APPROVED = "approved"


APPROVAL_RESUME_STATE_REJECTED = "rejected"


APPROVAL_RESUME_STATE_EXPIRED = "expired"


APPROVAL_RESUME_STATE_PENDING = "pending"


def _approval_envelope_result(request_id: str, status: str, feedback: str = "") -> dict[str, Any]:
    """Result whose content is the canonical request-approval envelope JSON."""
    envelope = {"requestId": request_id, "status": status, "feedback": feedback}
    return {
        "content": json.dumps(envelope, ensure_ascii=False, sort_keys=True, separators=(",", ":")),
        **envelope,
    }


_SECRET_PATTERNS = (
    re.compile(r"(?i)(bearer\s+[A-Za-z0-9\-._~+/=]+)"),
    re.compile(r'(?i)(api[_-]?key\s*[:=]\s*[^\s",}]+)'),
    re.compile(r'(?i)(secret\s*[:=]\s*[^\s",}]+)'),
    re.compile(r'(?i)(password\s*[:=]\s*[^\s",}]+)'),
    re.compile(r'(?i)(token\s*[:=]\s*[^\s",}]+)'),
)


def redact_approval_details(details: str | None) -> tuple[str, str]:
    """Redact approval details to a bounded preview plus canonical hash.

    PLAN-271 P0: full MCP arguments must never enter the approval row, SSE
    replay, or ordinary logs. Returns (preview, arguments_hash).

    PLAN-292 M1: the hash is always taken over the canonical form — parse
    then json.dumps(ensure_ascii=False, sort_keys=True, separators=(",", ":")).
    CP rebuilds the same canonical bytes with Jackson (ORDER_MAP_ENTRIES_BY_KEYS,
    compact) to match the grant by hash, so a >500-char preview truncation can
    no longer fail an approved call. String inputs must NOT be hashed raw.
    """
    raw = details or ""
    try:
        parsed = json.loads(raw) if isinstance(raw, str) else raw
        canonical = json.dumps(parsed, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    except Exception:
        canonical = str(raw)
    arguments_hash = hashlib.sha256(canonical.encode("utf-8")).hexdigest()
    preview = canonical
    for pattern in _SECRET_PATTERNS:
        preview = pattern.sub("[REDACTED]", preview)
    if len(preview) > APPROVAL_DETAILS_PREVIEW_LIMIT:
        preview = preview[:APPROVAL_DETAILS_PREVIEW_LIMIT] + "…[truncated]"
    if not preview:
        # Fail-closed redaction: never fall back to raw full arguments.
        preview = "[REDACTED]"
    return preview, arguments_hash


def _configured_timeout_seconds() -> float:
    raw = os.getenv("XIHE_APPROVAL_TIMEOUT_SECONDS", "300")
    try:
        return max(0.1, float(raw))
    except ValueError:
        logger.warning("Invalid XIHE_APPROVAL_TIMEOUT_SECONDS value: {}", raw)
        return 300.0


def is_valid_approval_request_id(request_id: Any) -> TypeGuard[str]:
    """PLAN-0328 T1.9: the CP gate provides the request id; validate before keying state.

    Returns True only for a `str` matching the id pattern, so callers can rely
    on the narrowed `str` type after the guard.
    """
    return isinstance(request_id, str) and bool(APPROVAL_REQUEST_ID_PATTERN.fullmatch(request_id))


def parse_approval_expiry(value: Any) -> datetime:
    """Parse the CP gate expiresAt; malformed values fail closed (never wait unbounded)."""
    if isinstance(value, datetime):
        parsed = value
    elif isinstance(value, str) and value:
        try:
            parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
        except ValueError:
            raise ApprovalProtocolError("CP gate approval expiresAt is malformed") from None
    else:
        raise ApprovalProtocolError("CP gate approval expiresAt is missing")
    if parsed.tzinfo is None:
        parsed = parsed.replace(tzinfo=UTC)
    return parsed


class ApprovalInput(BaseModel):
    action: str = Field(description="Description of the action requiring approval")
    details: str | None = Field(default=None, description="Additional details")


class ApprovalCoordinatorResumeMixin:
    """Methods moved out of ApprovalCoordinator."""
    _complete: Any
    _resume_expires_at: Any
    await_external: Any


    def _external_payload(
        self,
        request_id: str,
        tool: str,
        expires_at: Any,
        context: AgentContext | None,
    ) -> dict[str, Any]:
        """Safe pending payload for a CP-owned approval (no raw arguments ever)."""
        metadata = context.metadata if context is not None else {}
        expires = ""
        if isinstance(expires_at, datetime):
            normalized = expires_at if expires_at.tzinfo else expires_at.replace(tzinfo=UTC)
            expires = normalized.isoformat().replace("+00:00", "Z")
        return {
            "requestId": request_id,
            "runId": str(metadata.get("runId", "")),
            "sessionId": str(metadata.get("sessionId", context.aggregate_id if context is not None else "")),
            "workspaceId": str(metadata.get("workspaceId", "")),
            "tool": tool,
            "action": f"Execute {tool}",
            "expiresAt": expires,
            "source": "cp_gate",
        }


    async def _resume_row(
        self, lookup: ApprovalResumeLookup, run_id: str
    ) -> dict[str, Any] | None:
        """Call the C4 resume lookup, mapping every failure to "no row".

        Falling through to a fresh request on failure is acceptable because CP
        keeps at most one live approval per run (claim/replay vocabulary), so a
        duplicate publish is refused rather than silently double-asking.
        """
        try:
            row = await lookup(run_id)
        except Exception:
            logger.warning(
                "Approval resume lookup failed; falling back to a fresh request: runId={}",
                run_id,
                exc_info=True,
            )
            return None
        if not isinstance(row, dict) or not isinstance(row.get("requestId"), str) or not row["requestId"]:
            return None
        return row


    async def _request_from_resume_row(
        self, row: dict[str, Any], context: AgentContext, tool: str
    ) -> dict[str, Any] | None:
        """Map one CP durable approval row (looked up by runId) to an outcome.

        Returns None for unrecognized states so the caller falls through to a
        fresh request. Terminal outcomes re-raise exactly what the normal wait
        path raises (PLAN-0381 T3.2 unchanged); the completed tables are primed so
        a retried decision push resolves idempotently instead of not_found.
        """
        request_id = row["requestId"]
        state = row.get("state")
        feedback = row.get("feedback")
        if not isinstance(feedback, str):
            feedback = None
        payload = self._external_payload(
            request_id, tool, row.get("expiresAt") or "", context
        )
        if state == APPROVAL_RESUME_STATE_APPROVED:
            self._complete(request_id, payload, "approved", True)
            return _approval_envelope_result(request_id=request_id, status="approved")
        if state == APPROVAL_RESUME_STATE_REJECTED:
            self._complete(request_id, payload, "rejected", False)
            message = f"Approval request rejected: {request_id}"
            if feedback:
                message = f"{message}. User feedback: {feedback}"
            raise ApprovalRejectedError(message)
        if state == APPROVAL_RESUME_STATE_EXPIRED:
            self._complete(request_id, payload, "expired", None)
            raise ApprovalExpiredError(f"Approval request expired: {request_id}")
        if state == APPROVAL_RESUME_STATE_PENDING:
            # Reuse the proven CP-gate wait: it registers the waiter under the CP
            # requestId, never publishes (the durable row already exists — 判据 7
            # forbids a second request), clamps to the local ceiling and raises
            # the same terminal errors on rejection/expiry.
            # L-8 conservative choice: the remaining durable window owns the wait;
            # a missing/malformed expiresAt is a protocol violation, never an
            # unbounded wait.
            await self.await_external(request_id, tool, self._resume_expires_at(row, request_id), context)
            return _approval_envelope_result(request_id=request_id, status="approved")
        logger.warning(
            "Approval resume row has an unrecognized state: requestId={} state={}",
            request_id,
            state,
        )
        return None
