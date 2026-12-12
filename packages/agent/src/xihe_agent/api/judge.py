"""The judge decision endpoint.

CP's ``JudgeDecisionService`` assembles the input window and a short-lived credential
lease; this endpoint redeems the lease (the credential never travels in the request body,
same contract as ``rag/embedding/test``), sends ONE completion through the shared
:class:`ApiSender` transport, and returns the raw verdict plus the metered facts.

The model wire shape is confined to ``_run_judge``: the shape follows the connection's
apiType, so a different provider shape changes only that function's body construction,
while the CP-side ``JudgeModelClient`` seam and this endpoint's contract stay untouched.

Fail-closed is CP-side: any problem here surfaces as a Problem Details response, and the CP
service records the refusal and does not speak.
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
from xihe_agent.llm.api_request import CHAT_TYPES, SHAPE_RESPONSES, ApiRequestError, chat_type
from xihe_agent.llm.api_sender import ApiSender, CpDispatch, NativeResponse
from xihe_agent.service_token import resolve_service_token

router = APIRouter()

# The judge follows the connection's apiType: egress is CP-mediated, so CP tells us which
# apiType the leased connection is bound to. The fallback is the OpenAI-compatible chat
# shape; a missing or unknown apiType fails closed.
JUDGE_API_TYPE_ID = "openai-chat-completions"
# The judge sits on the wake-round critical path. 8s matches the CP audit vocabulary
# ("judge did not answer within 8s"); beyond that the run is better off without an answer.
JUDGE_TIMEOUT_SECONDS = 8.0
# The verdict is a short JSON object, so bounding the completion bounds the per-call spend:
# the judge is a metered model consumer like any chat turn.
JUDGE_MAX_COMPLETION_TOKENS = 400

JUDGE_TIMEOUT_ENV = "XIHE_JUDGE_TIMEOUT_SECONDS"
JUDGE_MAX_TOKENS_ENV = "XIHE_JUDGE_MAX_TOKENS"


def _positive_float_env(name: str, default: float) -> float:
    """Read a positive float override, keeping the frozen default on bad input."""
    raw = os.environ.get(name)
    if raw is None or not raw.strip():
        return default
    try:
        value = float(raw)
    except ValueError:
        logger.warning("ignoring invalid {}={!r}; using default {}", name, raw, default)
        return default
    if value <= 0:
        logger.warning("ignoring non-positive {}={!r}; using default {}", name, raw, default)
        return default
    return value


def _positive_int_env(name: str, default: int) -> int:
    """Read a positive integer override, keeping the frozen default on bad input."""
    raw = os.environ.get(name)
    if raw is None or not raw.strip():
        return default
    try:
        value = int(raw)
    except ValueError:
        logger.warning("ignoring invalid {}={!r}; using default {}", name, raw, default)
        return default
    if value <= 0:
        logger.warning("ignoring non-positive {}={!r}; using default {}", name, raw, default)
        return default
    return value


def _judge_timeout_seconds() -> float:
    return _positive_float_env(JUDGE_TIMEOUT_ENV, JUDGE_TIMEOUT_SECONDS)


def _judge_max_completion_tokens() -> int:
    return _positive_int_env(JUDGE_MAX_TOKENS_ENV, JUDGE_MAX_COMPLETION_TOKENS)


class JudgeDecideRequest(BaseModel):
    """camelCase wire names (CP contract) behind snake_case fields."""

    model_config = ConfigDict(populate_by_name=True)

    model_provider: str | None = Field(default=None, alias="modelProvider")
    model_name: str = Field(min_length=1, alias="modelName")
    prompt: str = Field(min_length=1)
    judge_credential_lease: str | None = Field(default=None, alias="judgeCredentialLease")
    api_type_id: str | None = Field(default=None, alias="apiTypeId")
    api_type_version: int | None = Field(default=None, alias="apiTypeVersion")


async def _run_judge(
    grant: dict[str, Any],
    model_name: str,
    prompt: str,
    request_id: str,
    sender_factory: Callable[[dict[str, Any]], Any] | None = None,
    clock: Callable[[], float] = time.monotonic,
    dispatch: CpDispatch | None = None,
) -> dict[str, Any]:
    """One provider completion; returns the raw verdict plus metered facts.

    ``sender_factory`` is the test seam — production always builds the shared ApiSender.
    Provider counters the response did not carry stay ``None``: unknown is never
    synthesized as 0.
    """
    # The lease is bound to the connection's apiType, and the wire shape follows it. CP
    # resolves the connection, so the apiType comes from the request payload.
    api_type = CHAT_TYPES.get(str(grant.get("apiTypeId") or "")) or CHAT_TYPES[JUDGE_API_TYPE_ID]
    timeout_seconds = _judge_timeout_seconds()
    max_completion_tokens = _judge_max_completion_tokens()
    if sender_factory is not None:
        sender = sender_factory(grant)
    else:
        # Without a CP dispatch target the judge would fall back to a direct provider call,
        # which is not an allowed egress path; fail closed instead of re-opening it.
        if dispatch is None:
            raise ApiRequestError("JUDGE_DISPATCH_MISSING", 500)
        sender = ApiSender.dispatch_via_cp(api_type, grant, request_id, timeout_seconds, dispatch)
    # Evidence line: requestId, the provider endpoint and the effective bounded-call limits.
    # No prompt, credential or response body here.
    logger.info(
        "judge provider call requestId={} model={} endpoint={} timeoutSeconds={} maxCompletionTokens={}",
        request_id or "-",
        model_name,
        "-",
        timeout_seconds,
        max_completion_tokens,
    )
    body: dict[str, Any]
    if api_type.shape == SHAPE_RESPONSES:
        # Responses wire shape: conversation records live under `input`, not `messages`.
        body = {
            "model": model_name,
            "input": [{"role": "user", "content": prompt}],
            "max_output_tokens": max_completion_tokens,
            "temperature": 0,
        }
    else:
        body = {
            "model": model_name,
            "messages": [{"role": "user", "content": prompt}],
            "max_tokens": max_completion_tokens,
            "temperature": 0,
        }
    started = clock()
    last: NativeResponse | None = None
    async for _kind, _text, response in sender.stream(body):
        if response is not None:
            last = response
    latency_ms = int((clock() - started) * 1000)
    if last is None or not isinstance(last.text, str):
        raise ApiRequestError("LLM_PROVIDER_INVALID_RESPONSE", 502)
    logger.info(
        "judge provider call completed requestId={} latencyMs={} promptTokens={} completionTokens={}",
        request_id or "-",
        latency_ms,
        last.provider_usage.get("input_tokens"),
        last.provider_usage.get("output_tokens"),
    )
    return {
        "verdictText": last.text,
        "promptTokens": last.provider_usage.get("input_tokens"),
        "completionTokens": last.provider_usage.get("output_tokens"),
        "latencyMs": latency_ms,
    }


@router.post("/internal/v1/agent/judge/decide", dependencies=[Depends(verify_api_token)])
async def judge_decide(request: Request) -> JSONResponse:
    """One judge completion for one CP-assembled prompt."""
    request_id = request.headers.get("X-Request-Id", "")
    try:
        payload = JudgeDecideRequest(**(await request.json()))
    except ValueError as invalid:
        return problem_details(request_id, 400, "INVALID_REQUEST", str(invalid))
    if not payload.judge_credential_lease:
        return problem_details(
            request_id,
            409,
            "PROVIDER_CREDENTIAL_LEASE_INVALID",
            "judgeCredentialLease is required; the credential never travels in the body",
        )
    # Egress is CP-mediated. The apiType (wire shape) arrives in the payload from CP, because
    # the lease entity has no apiType — it lives on the connection. Missing or unknown fails
    # closed.
    try:
        api_type = chat_type(payload.api_type_id, payload.api_type_version)
    except ApiRequestError as exc:
        return problem_details(request_id, 409, "API_TYPE_CONTRACT_INVALID", exc.code)
    try:
        from xihe_agent.app_state import CP_URL

        # The grant only carries capabilities; CP owns the credential, endpoint and headers.
        # The judge sends no tools/images, so both capability gates are off.
        grant = {
            "operation": "chat",
            "apiTypeId": api_type.id,
            "apiTypeVersion": api_type.version,
            "toolsSupported": False,
            "visionSupported": False,
        }
        dispatch = CpDispatch(
            cp_url=CP_URL,
            lease=payload.judge_credential_lease,
            service_token=resolve_service_token(),
        )
        result = await _run_judge(grant, payload.model_name, payload.prompt, request_id, dispatch=dispatch)
    except ApiRequestError as exc:
        logger.warning(
            "judge provider failed requestId={} status={} code={}",
            request_id or "-",
            exc.status or 502,
            exc.code,
        )
        return problem_details(request_id, exc.status or 502, "JUDGE_PROVIDER_FAILED", exc.code)
    return JSONResponse(
        status_code=200,
        headers={"X-Request-Id": request_id},
        content={"status": "ok", **result, "requestId": request_id},
    )
