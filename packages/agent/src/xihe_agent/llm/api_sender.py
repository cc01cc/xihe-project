"""CP-mediated, single-attempt HTTP senders and native response parsers.

Protocol references are recorded in PLAN-0439 T0.3 evidence. The Agent never
holds a provider endpoint or credential: every attempt is addressed to CP's
dispatch face. No SDK body reconstruction, automatic retry or provider-name
protocol inference occurs.
"""

from __future__ import annotations

import asyncio
import base64
import json
import time
from collections.abc import AsyncIterator
from dataclasses import dataclass
from typing import Any

import httpx
from loguru import logger

from xihe_agent.llm.api_request import CHAT_TYPES, ApiRequestError, ChatApiType, strict_json, validate_body
from xihe_agent.llm.error_classification import (
    LLM_PROVIDER_UNREACHABLE,
    LLM_TOOL_ROUTE_UNSUPPORTED,
    LLM_VISION_ROUTE_UNSUPPORTED,
    classify_output_truncation,
    classify_rejected_body,
)
from xihe_agent.llm.native_response import (  # noqa: F401 - re-exported for existing importers
    AUDIT_ONLY_USAGE_COUNTERS,
    AUDIT_USAGE_COUNTERS,
    NATIVE_USAGE_COUNTERS,
    NativeResponse,
    _langchain_usage,
    parse_response,
)
from xihe_agent.llm.stream_parser import StreamParser
from xihe_agent.llm.transport_metrics import TransportMetricsCollector
from xihe_agent.outbound_proxy import internal_hop_trust_env
from xihe_agent.run_lease import RunLeaseError, lease_headers, parse_run_lease

__all__ = [
    "AUDIT_ONLY_USAGE_COUNTERS",
    "AUDIT_USAGE_COUNTERS",
    "ApiSender",
    "AttemptAudit",
    "CpDispatch",
    "NATIVE_USAGE_COUNTERS",
    "NativeResponse",
    "StreamParser",
    "VISION_RENDERERS",
    "images_non_empty",
    "parse_response",
    "tools_non_empty",
    "vision_route_supported",
]


@dataclass
class AttemptAudit:
    """task-103: the verbatim bytes and timings of one dispatch attempt.

    Filled by ``ApiSender.stream`` and read by the adapter after the attempt ends, so the
    per-step provider event can carry the exact bytes exchanged. Nothing here is derived
    from a re-rendered body or a parsed response: the request bytes are the serialized
    payload handed to the transport, the response bytes are the raw wire bytes.
    """

    request_bytes: bytes | None = None
    response_bytes: bytes | None = None
    error_bytes: bytes | None = None
    http_status: int | None = None
    streamed: bool = False
    ttft_ms: int | None = None
    total_ms: int | None = None


@dataclass(frozen=True)
class CpDispatch:
    """Per-run CP dispatch target (task-1202).

    Chat egress is CP-mediated: the Agent renders the body and CP owns the provider
    credential, endpoint validation and auth-header construction (D-1956). ``run_id``
    is the identity carrier CP resolves the connection and revision from.

    Run-scoped callers authenticate with a run Lease. The judge and template
    probe have no run context, so they are the only callers allowed to set
    ``service_token``; the sender rejects it when ``run_id`` is present.
    ``lease`` is the provider credential lease carried in the body; it is never
    an identity credential.
    """

    cp_url: str
    run_lease: str | None = None
    service_token: str | None = None
    run_id: str | None = None
    connection_revision: int | None = None
    lease: str | None = None


def tools_non_empty(body: dict[str, Any]) -> bool:
    """PLAN-0591 I1: rendered `tools` length > 0 (built-in tools included)."""
    tools = body.get("tools")
    return isinstance(tools, list) and len(tools) > 0


# PLAN-0605: apiTypes whose registry wire profile declares an image renderer. The
# profile name is data; the actual transform stays in `vision_render`.
VISION_RENDERERS: frozenset[str] = frozenset(
    type_id for type_id, api_type in CHAT_TYPES.items() if api_type.wire is not None and api_type.wire.vision_renderer
)


def images_non_empty(body: dict[str, Any]) -> bool:
    """PLAN-0605: does the rendered body carry at least one image content part?

    Recognizes OpenAI-compatible parts (`type=image_url`), Anthropic-style parts
    (`type=image`) and the Responses API shape (`input_image`). Text-only bodies,
    including plain-string content, return False.
    """
    # `messages` covers chat-completions/Anthropic shapes; `input` covers the
    # Responses shape.
    for wire_field in ("messages", "input"):
        items = body.get(wire_field)
        if not isinstance(items, list):
            continue
        for item in items:
            if not isinstance(item, dict):
                continue
            content = item.get("content")
            if not isinstance(content, list):
                continue
            for part in content:
                if isinstance(part, dict) and part.get("type") in ("image_url", "input_image", "image"):
                    return True
    return False


def vision_route_supported(api_type_id: str, vision_supported: bool) -> bool:
    """PLAN-0605 gate decision (pure): capability data AND a renderer for this apiType."""
    return vision_supported and api_type_id in VISION_RENDERERS


async def _recording_lines(response: httpx.Response, audit: AttemptAudit, started: float) -> AsyncIterator[str]:
    """Yield SSE lines while recording the exact response bytes (task-103).

    Line semantics match httpx's ``aiter_lines`` (split on LF, strip a trailing CR) so the
    SSE state machine is unchanged; the difference is that every raw chunk is also kept,
    giving the audit the byte-for-byte body the provider sent.
    """
    pending = b""
    raw = bytearray()
    try:
        async for chunk in response.aiter_bytes():
            if audit.ttft_ms is None:
                audit.ttft_ms = int((time.monotonic() - started) * 1000)
            raw += chunk
            pending += chunk
            while True:
                index = pending.find(b"\n")
                if index < 0:
                    break
                line, pending = pending[:index], pending[index + 1 :]
                yield line.rstrip(b"\r").decode("utf-8", errors="replace")
    finally:
        audit.response_bytes = bytes(raw)


class ApiSender:
    def __init__(
        self,
        api_type: ChatApiType,
        grant: dict[str, Any],
        request_id: str,
        timeout: float,
        collector: TransportMetricsCollector | None = None,
        dispatch: CpDispatch | None = None,
    ):
        self.api_type = api_type
        self.request_id = request_id
        self.timeout = timeout
        self._collector = collector
        # task-103: the last attempt's verbatim capture, read by the adapter once the
        # attempt ends (never shared across attempts - a new one is created per call).
        self.audit: AttemptAudit | None = None
        # PLAN-0591: fail-closed capability gate. Missing key = unsupported.
        if "toolsSupported" not in grant:
            logger.warning(
                "provider lease missing toolsSupported; treating as unsupported provider={} apiType={}@{}",
                grant.get("provider"),
                api_type.id,
                api_type.version,
            )
        self.tools_supported = grant.get("toolsSupported") is True
        # PLAN-0605: per-API-Type vision capability, mirroring toolsSupported.
        if "visionSupported" not in grant:
            logger.warning(
                "provider lease missing visionSupported; treating as unsupported provider={} apiType={}@{}",
                grant.get("provider"),
                api_type.id,
                api_type.version,
            )
        self.vision_supported = grant.get("visionSupported") is True
        if (
            grant.get("operation") != "chat"
            or grant.get("apiTypeId") != api_type.id
            or grant.get("apiTypeVersion") != api_type.version
        ):
            raise ApiRequestError("API_TYPE_OPERATION_MISMATCH")
        self._dispatch = dispatch
        self.url = ""
        self.headers: dict[str, str] = {}
        if dispatch is not None:
            # task-1202 / D-1956: CP owns the provider credential, endpoint and
            # auth header. Run-scoped callers authenticate with the run Lease;
            # the only service-token callers are the connection-scoped
            # judge/template-probe hops, and they must not carry a run id.
            if dispatch.run_lease and dispatch.service_token:
                raise ApiRequestError("CP_DISPATCH_CREDENTIAL_CONFLICT", 500)
            if dispatch.service_token:
                if dispatch.run_id:
                    raise ApiRequestError("SERVICE_TOKEN_NOT_ALLOWED_FOR_RUN", 403)
                self.url = dispatch.cp_url.rstrip("/") + "/internal/v1/llm/dispatch"
                self.headers = {
                    "Content-Type": "application/json",
                    "X-Request-Id": request_id,
                    "Authorization": f"Bearer {dispatch.service_token}",
                }
            else:
                if not dispatch.run_lease:
                    raise ApiRequestError("RUN_LEASE_MISSING", 401)
                try:
                    run_lease = parse_run_lease(dispatch.run_lease)
                except RunLeaseError as exc:
                    raise ApiRequestError(exc.code, 401) from exc
                self.url = dispatch.cp_url.rstrip("/") + "/internal/v1/llm/dispatch"
                self.headers = {
                    "Content-Type": "application/json",
                    "X-Request-Id": request_id,
                    **lease_headers(run_lease),
                }

    @classmethod
    def dispatch_via_cp(
        cls,
        api_type: ChatApiType,
        grant: dict[str, Any],
        request_id: str,
        timeout: float,
        dispatch: CpDispatch,
    ) -> ApiSender:
        """CP-mediated sender for the judge / template-probe hops (task-1284).

        Named as a factory so the only literal construction site stays in the chat adapter and
        this class; the judge/probe have no run and use the explicit service-token whitelist.
        """
        return cls(api_type, grant, request_id, timeout, dispatch=dispatch)

    async def stream(self, body: dict[str, Any]) -> AsyncIterator[tuple[str, str, NativeResponse | None]]:
        validate_body(body, self.api_type)
        # task-103: a rejected attempt must not leave the previous attempt's capture visible.
        self.audit = None
        # PLAN-0591: capability gate BEFORE the transport attempt opens, so a
        # rejected request never counts as an outbound attempt and never reaches
        # the provider.
        if tools_non_empty(body) and not self.tools_supported:
            raise ApiRequestError(LLM_TOOL_ROUTE_UNSUPPORTED)
        # PLAN-0605: vision gate. Two independent reasons to fail closed before the
        # attempt opens: the apiType is not declared vision-capable, or this build has
        # no renderer for it. Neither may degrade into dropping the image silently.
        if images_non_empty(body) and not vision_route_supported(self.api_type.id, self.vision_supported):
            raise ApiRequestError(LLM_VISION_ROUTE_UNSUPPORTED)
        if self._dispatch is None:
            raise ApiRequestError("CP_DISPATCH_REQUIRED", 503)
        # PLAN-0508: one bounded progress/terminal attempt per HTTP dispatch.
        probe = self._collector.begin_attempt() if self._collector is not None else None
        # task-103: capture the exact request bytes. The body is serialized here (the same
        # encoding httpx uses for json=) and sent as content, so the recorded bytes are
        # provably the bytes on the wire, not a second possibly-different render.
        audit = AttemptAudit()
        self.audit = audit
        started = time.monotonic()
        payload = json.dumps(body, ensure_ascii=False, separators=(",", ":"), allow_nan=False).encode("utf-8")
        audit.request_bytes = payload
        content = payload
        if self._dispatch is not None:
            # CP decodes and forwards only, so the base64 carries exactly the bytes we
            # rendered: the provider-side sha256 still equals audit.request_bytes
            # (task-1201 parity). Never re-serialize the body on the way out.
            envelope: dict[str, Any] = {
                "apiTypeId": self.api_type.id,
                "apiTypeVersion": self.api_type.version,
                "bodyBase64": base64.b64encode(payload).decode("ascii"),
            }
            if self._dispatch.lease:
                # task-1284: identity is the connection-scoped lease; revision is optional
                # because the lease already carries the connection binding.
                envelope["lease"] = self._dispatch.lease
                if self._dispatch.connection_revision is not None:
                    envelope["connectionRevision"] = self._dispatch.connection_revision
            else:
                envelope["runId"] = self._dispatch.run_id
                envelope["connectionRevision"] = self._dispatch.connection_revision
            content = json.dumps(
                envelope,
                ensure_ascii=False,
                separators=(",", ":"),
            ).encode("utf-8")
        # No retry loop, redirect replay or SDK retry. Total deadline covers reading
        # the entire response, independently of HTTPX's per-hop timeout.
        try:
            # task-1993 / D-2004: this is the internal Agent->CP hop. Never let an
            # inherited env proxy intercept it; the internal route must stay direct
            # even when the host sets HTTP(S)_PROXY without NO_PROXY.
            async with (  # noqa: SIM117 -- client owns nested streamed response
                asyncio.timeout(self.timeout),
                httpx.AsyncClient(
                    follow_redirects=False,
                    trust_env=internal_hop_trust_env(),
                ) as client,
            ):
                async with client.stream(
                    "POST", self.url, headers=self.headers, content=content, timeout=self.timeout
                ) as response:
                    audit.http_status = response.status_code
                    if not 200 <= response.status_code < 300:
                        # task-103: the provider's original error body belongs in the
                        # record, so read it before raising instead of discarding it.
                        audit.error_bytes = await response.aread()
                        # task-27/Q-45: the status is only the first key. The provider's
                        # own error body decides whether this is a context window, and
                        # the classifier is the single place that decision is written
                        # down (401/403 -> credentials, >=500 -> unreachable, else the
                        # whitelist, fail closed to REJECTED).
                        failure = classify_rejected_body(response.status_code, audit.error_bytes)
                        raise ApiRequestError(failure.code, 502, detail=failure.detail, retryable=failure.retryable)
                    if not body.get("stream", False):
                        raw = await response.aread()
                        audit.streamed = False
                        audit.response_bytes = raw
                        try:
                            result = parse_response(strict_json(raw.decode("utf-8")), self.api_type)
                        except ApiRequestError as exc:
                            if exc.code in {"INVALID_JSON", "DUPLICATE_JSON_KEY"}:
                                raise ApiRequestError("LLM_PROVIDER_INVALID_RESPONSE", 502) from exc
                            raise
                        except (UnicodeError, ValueError, TypeError, KeyError) as exc:
                            raise ApiRequestError("LLM_PROVIDER_INVALID_RESPONSE", 502) from exc
                        # task-27/Q-45: a 200 with an empty body and finish_reason=length is
                        # the provider's silent truncation (task-113). It is reported, never
                        # retried by compaction: "length" can also be a normal max_tokens cut.
                        truncation = classify_output_truncation(
                            finish_reason=result.finish_reason, text=result.text, calls=result.calls
                        )
                        if truncation is not None:
                            raise ApiRequestError(
                                truncation.code, 502, detail=truncation.detail, retryable=truncation.retryable
                            )
                        if probe is not None:
                            probe.observe_content(result.text, "")
                            probe.succeeded()
                        yield result.text, "", result
                        return
                    if "text/event-stream" not in response.headers.get("content-type", ""):
                        raise ApiRequestError("LLM_PROVIDER_INVALID_RESPONSE", 502)
                    audit.streamed = True
                    parser = StreamParser(self.api_type)
                    event = ""
                    data: list[str] = []
                    async for line in _recording_lines(response, audit, started):
                        if line == "":
                            if data:
                                text, reasoning = parser.feed(event, "\n".join(data))
                                if text or reasoning:
                                    if probe is not None:
                                        probe.observe_content(text, reasoning)
                                    yield text, reasoning, None
                                if parser.complete:
                                    result = parser.result()
                                    truncation = classify_output_truncation(
                                        finish_reason=result.finish_reason,
                                        text=result.text,
                                        calls=result.calls,
                                    )
                                    if truncation is not None:
                                        raise ApiRequestError(
                                            truncation.code,
                                            502,
                                            detail=truncation.detail,
                                            retryable=truncation.retryable,
                                        )
                                    if probe is not None:
                                        probe.succeeded()
                                    yield "", "", result
                                    return
                            event, data = "", []
                        elif line.startswith("data:"):
                            data.append(line[5:].removeprefix(" "))
                        elif line.startswith("event:"):
                            event = line[6:].strip()
                        elif line.startswith(":") or line.startswith(("id:", "retry:")):
                            continue
                        else:
                            raise ApiRequestError("LLM_PROVIDER_INVALID_RESPONSE", 502)
                    raise ApiRequestError("LLM_PROVIDER_STREAM_TRUNCATED", 502)
        except asyncio.CancelledError:
            if probe is not None:
                probe.aborted()
            raise
        except GeneratorExit:
            # Early consumer close: terminate the attempt from this path instead
            # of yielding more telemetry (generators must not yield on close).
            if probe is not None:
                probe.aborted()
            raise
        except (TimeoutError, httpx.TimeoutException) as exc:
            error = ApiRequestError("LLM_PROVIDER_TIMEOUT", 504)
            if probe is not None:
                probe.failed(error)
            raise error from exc
        except httpx.HTTPError as exc:
            error = ApiRequestError(LLM_PROVIDER_UNREACHABLE, 502)
            if probe is not None:
                probe.failed(error)
            raise error from exc
        except BaseException as exc:
            if probe is not None:
                probe.failed(exc)
            raise
        finally:
            audit.total_ms = int((time.monotonic() - started) * 1000)
            if probe is not None:
                probe.close()
