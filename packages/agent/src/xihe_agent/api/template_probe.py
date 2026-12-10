"""task-1206: one bounded provider send for a saved API request template.

This is deliberately **not a run**. It never writes Event Sourcing events, never
creates a ``chat_run``/session row and never redeems a run-scoped (one-use) lease:
the CP mints a connection-scoped lease with ``runId=null`` and posts the template
source here, this module renders it with minimal fixture values, sends exactly ONE
request through the shared :class:`ApiSender`, and returns what happened.

The response is always HTTP 200 with a structured outcome, including when the
provider rejects us: the caller asked "what does this template do against this
connection", so ``httpStatus``/``first200``/``elapsedMs``/``errorCode`` travel
together (a provider can wrap a 404 inside a 400, so the raw status is never
collapsed into a friendly code).
"""

from __future__ import annotations

import os
import time
from collections.abc import Callable
from typing import Any

from fastapi import APIRouter, Depends, Request
from fastapi.responses import JSONResponse
from loguru import logger
from pydantic import BaseModel, ConfigDict, Field

from xihe_agent.api.shared import problem_details, verify_api_token
from xihe_agent.llm.api_request import CHAT_TYPES, ApiRequestError, render_request
from xihe_agent.llm.api_sender import ApiSender, CpDispatch
from xihe_agent.llm.error_classification import LLM_PROVIDER_INVALID_RESPONSE
from xihe_agent.service_token import resolve_service_token

router = APIRouter()

# One probe is one interactive click; 30s bounds the worst provider tail while staying
# well under the CP request timeout. Overridable for the E2E profile.
PROBE_TIMEOUT_SECONDS = 30.0
PROBE_TIMEOUT_ENV = "XIHE_TEMPLATE_PROBE_TIMEOUT_SECONDS"
# The panel shows the first 200 bytes, per the acceptance contract.
PREVIEW_BYTES = 200


def _probe_timeout_seconds() -> float:
    raw = os.environ.get(PROBE_TIMEOUT_ENV)
    if raw is None or not raw.strip():
        return PROBE_TIMEOUT_SECONDS
    try:
        value = float(raw)
    except ValueError:
        return PROBE_TIMEOUT_SECONDS
    return value if value > 0 else PROBE_TIMEOUT_SECONDS


class TemplateProbeRequest(BaseModel):
    """camelCase wire names (CP contract) behind snake_case fields."""

    model_config = ConfigDict(populate_by_name=True)

    api_type_id: str = Field(min_length=1, alias="apiTypeId")
    api_type_version: int = Field(alias="apiTypeVersion")
    body_source: str = Field(min_length=1, alias="bodySource")
    model: str = Field(min_length=1)
    provider_connection_id: str | None = Field(default=None, alias="providerConnectionId")
    connection_revision: int | None = Field(default=None, alias="connectionRevision")
    provider: str | None = None
    credential_lease: str | None = Field(default=None, alias="credentialLease")


def _minimal_values(model: str) -> dict[str, Any]:
    """Minimal typed fixture for every declared slot.

    Mirrors the value set ``api/chat.py`` passes to ``render_request`` before a run
    starts, so a template that renders for a real run also renders here.
    """
    return {
        "model": model,
        "user_input": "ping",
        "agent_instructions": "",
        "skill_catalog": "",
        "agent_memory": "",
        "rag_context": "",
        "tools": [],
        "conversation_history": [{"role": "user", "content": "ping"}],
    }


def _preview(data: bytes | None) -> str:
    if not data:
        return ""
    head = data[:PREVIEW_BYTES].decode("utf-8", errors="replace")
    return head + ("\u2026" if len(data) > PREVIEW_BYTES else "")


async def _run_probe(
    grant: dict[str, Any],
    payload: TemplateProbeRequest,
    request_id: str,
    sender_factory: Callable[[dict[str, Any], Any], Any] | None = None,
    clock: Callable[[], float] = time.monotonic,
    dispatch: CpDispatch | None = None,
) -> dict[str, Any]:
    """One provider attempt; returns the four display facts plus the outcome."""
    api_type = CHAT_TYPES.get(payload.api_type_id)
    if api_type is None or api_type.version != payload.api_type_version:
        raise ApiRequestError("API_TYPE_CONTRACT_INVALID", 400)
    started = clock()
    error: ApiRequestError | None = None
    response = None
    sender = None
    try:
        body = render_request(payload.body_source, api_type, _minimal_values(payload.model))
        # A probe is one bounded attempt, so the response bytes are captured verbatim
        # (``AttemptAudit.response_bytes``). Streaming shape is fixed by the apiType and
        # is not something a template can change, so forcing a single response loses
        # no coverage while keeping the reading comparable across providers.
        body["stream"] = False
        timeout_seconds = _probe_timeout_seconds()
        if sender_factory is not None:
            sender = sender_factory(grant, api_type)
        else:
            # Without a CP dispatch target the probe would fall back to a direct provider call,
            # which task-1284 removed; fail closed instead of silently re-opening that egress.
            if dispatch is None:
                raise ApiRequestError("PROBE_DISPATCH_MISSING", 500)
            sender = ApiSender.dispatch_via_cp(api_type, grant, request_id, timeout_seconds, dispatch)
        async for _kind, _text, item in sender.stream(body):
            if item is not None:
                response = item
    except ApiRequestError as exc:
        error = exc
        logger.warning(
            "template probe failed requestId={} status={} code={}",
            request_id or "-",
            exc.status or 0,
            exc.code,
        )
    elapsed_ms = int((clock() - started) * 1000)
    audit = getattr(sender, "audit", None) if sender is not None else None
    http_status = getattr(audit, "http_status", None)
    raw = getattr(audit, "response_bytes", None) or getattr(audit, "error_bytes", None)
    payload_out: dict[str, Any] = {
        "outcome": "ok" if error is None and response is not None else "failed",
        "httpStatus": http_status,
        "first200": _preview(raw),
        "elapsedMs": elapsed_ms,
        "errorCode": error.code if error is not None else None,
        "providerDetail": (error.detail if error is not None else None),
        "transportError": _transport_error(error),
        "requestId": request_id,
    }
    if error is None and response is None:
        payload_out["errorCode"] = LLM_PROVIDER_INVALID_RESPONSE
    return payload_out


def _transport_error(error: ApiRequestError | None) -> str | None:
    """Name the transport failure class when no HTTP response came back at all.

    ``ApiSender`` maps httpx failures to two codes; the underlying class is the only
    place an operator can tell a proxy reset from a DNS miss, so it is surfaced
    instead of being folded into one "unreachable" wording.
    """
    if error is None:
        return None
    cause = error.__cause__
    if cause is None:
        return None
    name = type(cause).__name__
    # ApiRequestError rewrites the timeout code to LLM_PROVIDER_UNREACHABLE, so the
    # class name is the only surviving evidence that this was a deadline, not a reset.
    return "TIMEOUT" if "Timeout" in name else name


@router.post("/internal/v1/agent/template-probe", dependencies=[Depends(verify_api_token)])
async def template_probe(request: Request) -> JSONResponse:
    request_id = request.headers.get("X-Request-Id", "")
    try:
        payload = TemplateProbeRequest(**(await request.json()))
    except (ValueError, TypeError) as invalid:
        return problem_details(request_id, 400, "INVALID_REQUEST", str(invalid))
    if not payload.credential_lease:
        return problem_details(
            request_id,
            409,
            "PROVIDER_CREDENTIAL_LEASE_INVALID",
            "credentialLease is required; the credential never travels in the body",
        )
    api_type = CHAT_TYPES.get(payload.api_type_id)
    if api_type is None or api_type.version != payload.api_type_version:
        return problem_details(request_id, 400, "API_TYPE_CONTRACT_INVALID", "unknown apiType or version mismatch")
    try:
        # task-1284: the probe holds no chat run, so it hands CP the connection-scoped
        # lease and CP resolves the connection/credential/apiType. The body is still
        # rendered here (the template is Agent-owned); the credential never leaves CP.
        from xihe_agent.app_state import CP_URL

        grant = {
            "operation": "chat",
            "apiTypeId": api_type.id,
            "apiTypeVersion": api_type.version,
            "toolsSupported": False,
            "visionSupported": False,
        }
        dispatch = CpDispatch(
            cp_url=CP_URL,
            lease=payload.credential_lease,
            service_token=resolve_service_token(),
            connection_revision=payload.connection_revision,
        )
        result = await _run_probe(grant, payload, request_id, dispatch=dispatch)
    except ApiRequestError as exc:
        # Rendering/validation failures happen before any provider call.
        return problem_details(request_id, exc.status or 400, exc.code, exc.code)
    return JSONResponse(status_code=200, headers={"X-Request-Id": request_id}, content=result)
