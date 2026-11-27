"""Direct, single-attempt HTTP senders and native response parsers.

Protocol references are recorded in PLAN-0439 T0.3 evidence. No SDK body
reconstruction, automatic retry or provider-name protocol inference occurs.
"""

from __future__ import annotations

import asyncio
import base64
import copy
import json
import time
from collections.abc import AsyncIterator
from dataclasses import dataclass, field
from typing import Any

import httpx
from loguru import logger

from xihe_agent.llm.api_request import ApiRequestError, ChatApiType, strict_json, validate_body
from xihe_agent.llm.error_classification import (
    LLM_PROVIDER_UNREACHABLE,
    LLM_TOOL_ROUTE_UNSUPPORTED,
    classify_output_truncation,
    classify_rejected_body,
)
from xihe_agent.llm.transport_metrics import TransportMetricsCollector

# PLAN-0416 T2.3: provider counters surfaced on the REGULAR usage wire. A counter
# the provider did not return is *unknown* — never a synthesized 0.
# task-114: cache_write_input_tokens is deliberately NOT in this set. There is no
# cacheWriteInputTokens field on the regular usage wire, and provider_unknown is
# derived from this set; including cache_write here made every normal response
# report a spurious unknown counter. It is audit-only (see AUDIT_USAGE_COUNTERS).
NATIVE_USAGE_COUNTERS: frozenset[str] = frozenset({"input_tokens", "output_tokens", "cache_read_input_tokens"})

# task-103/task-114: full counter universe captured by the per-step provider audit
# block. cache_write is recorded there (parse_response maps the provider's
# cache_creation/cache_write value into provider_usage) but never surfaced on the
# regular usage wire. AUDIT_ONLY_USAGE_COUNTERS is the audit-only delta.
AUDIT_ONLY_USAGE_COUNTERS: frozenset[str] = frozenset({"cache_write_input_tokens"})
AUDIT_USAGE_COUNTERS: frozenset[str] = NATIVE_USAGE_COUNTERS | AUDIT_ONLY_USAGE_COUNTERS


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

    task-1284: callers that hold no chat run (the judge and the template probe) carry a
    connection-scoped ``lease`` instead, authenticating with the CP service token. Exactly
    one identity is used; ``lease`` wins when set, otherwise the run fields apply.
    """

    cp_url: str
    run_token: str | None = None
    run_id: str | None = None
    connection_revision: int | None = None
    lease: str | None = None
    service_token: str | None = None


@dataclass
class NativeResponse:
    text: str = ""
    records: list[dict[str, Any]] = field(default_factory=list)
    calls: list[dict[str, Any]] = field(default_factory=list)
    usage: dict[str, int] = field(default_factory=dict)
    # PLAN-0416 T2.3: counters the provider actually returned, kept separately
    # from `usage` (which must stay in the LangChain UsageMetadata shape so
    # chunk merging stays valid). Keys outside this map are unknown.
    provider_usage: dict[str, int] = field(default_factory=dict)
    # task-27/Q-45: the provider's own stop reason, kept on the parsed result so the
    # sender can tell a silent truncation (200 + empty body + "length") from a normal
    # max_tokens cut. The audit payload cannot be used for this: it is only complete
    # after the stream ends, while the decision happens mid-stream.
    finish_reason: str | None = None


def _finish_reason(value: Any) -> str | None:
    """task-27: normalize a provider stop reason; absent/invalid becomes None."""
    return value if isinstance(value, str) and value else None


def _counter(mapping: dict[str, Any], key: str) -> int | None:
    """Return a provider counter, or ``None`` when the field is absent/invalid.

    Absence is recorded as unknown (PLAN-0416 T2.3); it is never coerced to 0.
    """
    value = mapping.get(key)
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        return None
    return int(value)


def _reported(usage: dict[str, Any], keys: tuple[tuple[str, str], ...]) -> dict[str, int]:
    """Map provider usage keys to normalized counter names, dropping absent ones."""
    reported: dict[str, int] = {}
    for name, provider_key in keys:
        value = _counter(usage, provider_key)
        if value is not None:
            reported[name] = value
    return reported


def _langchain_usage(reported: dict[str, int]) -> dict[str, Any]:
    """Build the UsageMetadata-shaped dict; unknown counters read as 0 here only.

    task-107 (B, D-1869①): the cached-prefix counter must survive this hop.
    sse_adapter reads it back from ``input_token_details.cache_read`` when it
    builds the per-call ``llm_usage`` event; dropping it here made every real run
    look like a provider that reports no cache at all, so the growth accounting
    fell back to the full charge on every call (the identity
    ``token_count - budget_consumed == cache_read`` could never hold).

    The key is added ONLY when the provider actually reported the counter: a
    missing counter must stay missing (absent -> fail-open full charge
    downstream), never become 0 ("no cache cost").
    """
    input_tokens = reported.get("input_tokens", 0)
    output_tokens = reported.get("output_tokens", 0)
    usage: dict[str, Any] = {
        "input_tokens": input_tokens,
        "output_tokens": output_tokens,
        "total_tokens": input_tokens + output_tokens,
    }
    cache_read = reported.get("cache_read_input_tokens")
    if cache_read is not None:
        usage["input_token_details"] = {"cache_read": cache_read}
    return usage


def _object(value: Any) -> dict[str, Any]:
    if not isinstance(value, dict):
        raise ApiRequestError("LLM_PROVIDER_INVALID_RESPONSE", 502)
    return value


def _array(value: Any, *, nullable: bool = False) -> list[Any]:
    # openai-compat providers send explicit `"tool_calls": null` in chunks or
    # messages without calls; a present null means "no calls", while every
    # other non-list shape stays rejected (PLAN-0493 T0.2 diagnosis, approved
    # minimal patch).
    if value is None and nullable:
        return []
    if not isinstance(value, list):
        raise ApiRequestError("LLM_PROVIDER_INVALID_RESPONSE", 502)
    return value


def _text(value: Any) -> str:
    if not isinstance(value, str):
        raise ApiRequestError("LLM_PROVIDER_INVALID_RESPONSE", 502)
    return value


def _call(call_id: Any, name: Any, arguments: Any) -> dict[str, Any]:
    if not isinstance(call_id, str) or not call_id or not isinstance(name, str) or not name:
        raise ApiRequestError("LLM_PROVIDER_INVALID_RESPONSE", 502)
    try:
        args = strict_json(arguments) if isinstance(arguments, str) else arguments
    except ApiRequestError as exc:
        # task-111: a truncated native tool_call arguments payload is a
        # provider contract break, not a generic stream failure. Keep a bounded
        # redacted fragment for diagnosis under its own terminal code (D-206).
        raise ApiRequestError(
            "LLM_TOOL_ARGUMENTS_TRUNCATED", 502, arguments if isinstance(arguments, str) else None
        ) from exc
    if not isinstance(args, dict):
        raise ApiRequestError("LLM_PROVIDER_INVALID_RESPONSE", 502)
    return {"id": call_id, "name": name, "args": args, "type": "tool_call"}


def parse_response(data: Any, api_type: ChatApiType) -> NativeResponse:
    data = _object(data)
    if data.get("error"):
        raise ApiRequestError("LLM_PROVIDER_ERROR", 502)
    result = NativeResponse()
    if api_type.shape == "chat-completions":
        choices = _array(data.get("choices"))
        if len(choices) != 1:
            raise ApiRequestError("LLM_PROVIDER_INVALID_RESPONSE", 502)
        choice = _object(choices[0])
        if not choice.get("finish_reason"):
            raise ApiRequestError("LLM_PROVIDER_INVALID_RESPONSE", 502)
        result.finish_reason = _finish_reason(choice.get("finish_reason"))
        message = _object(choice.get("message"))
        if message.get("role") != "assistant":
            raise ApiRequestError("LLM_PROVIDER_INVALID_RESPONSE", 502)
        result.records = [copy.deepcopy(message)]
        content = message.get("content")
        if content is not None:
            result.text = _text(content)
        for call in _array(message.get("tool_calls"), nullable=True):
            call = _object(call)
            function = _object(call.get("function"))
            if call.get("type") != "function":
                raise ApiRequestError("LLM_PROVIDER_INVALID_RESPONSE", 502)
            result.calls.append(_call(call.get("id"), function.get("name"), function.get("arguments")))
        usage = _object(data.get("usage") or {})
        result.provider_usage = _reported(
            usage,
            (("input_tokens", "prompt_tokens"), ("output_tokens", "completion_tokens")),
        )
        details = usage.get("prompt_tokens_details")
        if isinstance(details, dict):
            cached = _counter(details, "cached_tokens")
            if cached is not None:
                result.provider_usage["cache_read_input_tokens"] = cached
        result.usage = _langchain_usage(result.provider_usage)
    elif api_type.shape == "anthropic-messages":
        blocks = _array(data.get("content"))
        if data.get("role") != "assistant" or not data.get("stop_reason"):
            raise ApiRequestError("LLM_PROVIDER_INVALID_RESPONSE", 502)
        result.finish_reason = _finish_reason(data.get("stop_reason"))
        result.records = [{"role": "assistant", "content": copy.deepcopy(blocks)}]
        for block in blocks:
            block = _object(block)
            if block.get("type") == "text":
                result.text += _text(block.get("text"))
            elif block.get("type") == "tool_use":
                result.calls.append(_call(block.get("id"), block.get("name"), block.get("input")))
            elif block.get("type") == "thinking":
                _text(block.get("thinking"))
                _text(block.get("signature"))
            elif block.get("type") != "redacted_thinking":
                raise ApiRequestError("LLM_PROVIDER_INVALID_RESPONSE", 502)
        usage = _object(data.get("usage") or {})
        result.provider_usage = _reported(
            usage,
            (
                ("input_tokens", "input_tokens"),
                ("output_tokens", "output_tokens"),
                ("cache_read_input_tokens", "cache_read_input_tokens"),
                ("cache_write_input_tokens", "cache_creation_input_tokens"),
            ),
        )
        result.usage = _langchain_usage(result.provider_usage)
    else:
        if data.get("status") != "completed":
            raise ApiRequestError("LLM_PROVIDER_INVALID_RESPONSE", 502)
        # Non-"completed" statuses are rejected above, so this is informational only:
        # an incomplete response never reaches the truncation check.
        result.finish_reason = _finish_reason(data.get("status"))
        records = _array(data.get("output"))
        result.records = copy.deepcopy(records)
        for item in records:
            item = _object(item)
            if item.get("type") == "message":
                if item.get("role") != "assistant":
                    raise ApiRequestError("LLM_PROVIDER_INVALID_RESPONSE", 502)
                for block in _array(item.get("content")):
                    block = _object(block)
                    if block.get("type") == "output_text":
                        result.text += _text(block.get("text"))
            elif item.get("type") == "function_call":
                result.calls.append(_call(item.get("call_id"), item.get("name"), item.get("arguments")))
            elif item.get("type") != "reasoning":
                raise ApiRequestError("LLM_PROVIDER_INVALID_RESPONSE", 502)
        usage = _object(data.get("usage") or {})
        result.provider_usage = _reported(
            usage,
            (("input_tokens", "input_tokens"), ("output_tokens", "output_tokens")),
        )
        details = usage.get("input_tokens_details")
        if isinstance(details, dict):
            cached = _counter(details, "cached_tokens")
            if cached is not None:
                result.provider_usage["cache_read_input_tokens"] = cached
        result.usage = _langchain_usage(result.provider_usage)
    return result


class StreamParser:
    def __init__(self, api_type: ChatApiType):
        self.api_type = api_type
        self.complete = False
        self.message: dict[str, Any] = {"role": "assistant", "content": ""}
        self.calls: dict[int, dict[str, Any]] = {}
        self.blocks: dict[int, dict[str, Any]] = {}
        self.open_blocks: set[int] = set()
        self.usage: dict[str, Any] = {}
        self.finish: str | None = None
        self.response: dict[str, Any] | None = None
        self.started = False

    def feed(self, event: str, raw: str) -> tuple[str, str]:
        if self.complete:
            raise ApiRequestError("LLM_PROVIDER_INVALID_RESPONSE", 502)
        if raw == "[DONE]" and self.api_type.shape == "chat-completions":
            self.finish = self.finish or "stop"
            self.complete = True
            return "", ""
        try:
            data = _object(strict_json(raw))
            return self._feed(event, data)
        except (KeyError, TypeError, ValueError, IndexError) as exc:
            raise ApiRequestError("LLM_PROVIDER_INVALID_RESPONSE", 502) from exc
        except ApiRequestError as exc:
            if exc.code in {"INVALID_JSON", "DUPLICATE_JSON_KEY"}:
                raise ApiRequestError("LLM_PROVIDER_INVALID_RESPONSE", 502) from exc
            raise

    def _feed(self, event: str, data: dict[str, Any]) -> tuple[str, str]:
        if (
            data.get("error")
            or event == "error"
            or data.get("type") in {"error", "response.failed", "response.incomplete"}
        ):
            raise ApiRequestError("LLM_PROVIDER_ERROR", 502)
        if self.api_type.shape == "chat-completions":
            # openai-compat providers emit explicit JSON nulls where the spec
            # omits optional fields (`choices`, `role`, `content`, `tool_calls`,
            # `function`, per-fragment `name`/`arguments`); a present null means
            # "absent", while every other wrong type stays rejected
            # (PLAN-0493 T0.2 approved minimal-patch class).
            if "usage" in data and data["usage"] is not None:
                self.usage = _object(data["usage"])
            choices = _array(data.get("choices"), nullable=True)
            if not choices:
                return "", ""
            if len(choices) != 1 or choices[0].get("index", 0) != 0:
                raise ApiRequestError("LLM_PROVIDER_INVALID_RESPONSE", 502)
            choice = _object(choices[0])
            delta = _object(choice.get("delta") or {})
            if (delta.get("role") or "assistant") != "assistant":
                raise ApiRequestError("LLM_PROVIDER_INVALID_RESPONSE", 502)
            text = delta.get("content") or ""
            _text(text)
            self.message["content"] += text
            # PLAN-0761 (BL-555): OpenAI-compatible reasoning models (DeepSeek-R1, QwQ,
            # MiMo, GLM-think, ...) carry the thinking chain in `reasoning_content`; it is
            # optional in the wire spec, so an absent/None value means "no reasoning this
            # chunk" and every other non-string shape stays rejected (same rule as
            # `_array(..., nullable=True)` above). Without this the whole non-Anthropic
            # route would have no reasoning carrier at all - the exact gap BL-555 records.
            reasoning_value = delta.get("reasoning_content")
            if reasoning_value is not None:
                reasoning = _text(reasoning_value)
            else:
                reasoning = ""
            for call in _array(delta.get("tool_calls"), nullable=True):
                index = call.get("index")
                if type(index) is not int:
                    raise ApiRequestError("LLM_PROVIDER_INVALID_RESPONSE", 502)
                target = self.calls.setdefault(
                    index, {"id": "", "type": "function", "function": {"name": "", "arguments": ""}}
                )
                if call.get("id"):
                    target["id"] = call["id"]
                function = _object(call.get("function") or {})
                for field in ("name", "arguments"):
                    target["function"][field] += _text(function.get(field) or "")
            if choice.get("finish_reason"):
                self.finish = _text(choice["finish_reason"])
            return text, reasoning
        if self.api_type.shape == "anthropic-messages":
            kind = data.get("type")
            if event and event != kind:
                raise ApiRequestError("LLM_PROVIDER_INVALID_RESPONSE", 502)
            if kind == "message_start":
                if self.started:
                    raise ApiRequestError("LLM_PROVIDER_INVALID_RESPONSE", 502)
                self.started = True
                self.usage = _object(data["message"].get("usage", {})).copy()
            elif kind == "content_block_start":
                index = data["index"]
                if not self.started or type(index) is not int or index in self.blocks:
                    raise ApiRequestError("LLM_PROVIDER_INVALID_RESPONSE", 502)
                self.blocks[index] = copy.deepcopy(_object(data["content_block"]))
                self.open_blocks.add(index)
            elif kind == "content_block_delta":
                index = data["index"]
                if index not in self.open_blocks:
                    raise ApiRequestError("LLM_PROVIDER_INVALID_RESPONSE", 502)
                block = self.blocks[index]
                delta = _object(data["delta"])
                delta_type = delta.get("type")
                if delta_type == "text_delta" and block.get("type") == "text":
                    text = _text(delta["text"])
                    block["text"] = block.get("text", "") + text
                    return text, ""
                if delta_type == "input_json_delta" and block.get("type") == "tool_use":
                    block["_partial_json"] = block.get("_partial_json", "") + _text(delta["partial_json"])
                elif delta_type == "thinking_delta" and block.get("type") == "thinking":
                    text = _text(delta["thinking"])
                    block["thinking"] = block.get("thinking", "") + text
                    return "", text
                elif delta_type == "signature_delta" and block.get("type") == "thinking":
                    block["signature"] = block.get("signature", "") + _text(delta["signature"])
                else:
                    raise ApiRequestError("LLM_PROVIDER_INVALID_RESPONSE", 502)
            elif kind == "content_block_stop":
                index = data["index"]
                if index not in self.open_blocks:
                    raise ApiRequestError("LLM_PROVIDER_INVALID_RESPONSE", 502)
                self.open_blocks.remove(index)
                block = self.blocks[index]
                if "_partial_json" in block:
                    block["input"] = strict_json(block.pop("_partial_json"))
            elif kind == "message_delta":
                self.finish = data.get("delta", {}).get("stop_reason")
                self.usage.update(_object(data.get("usage", {})))
            elif kind == "message_stop":
                if not self.started or self.open_blocks or not self.finish:
                    raise ApiRequestError("LLM_PROVIDER_INVALID_RESPONSE", 502)
                self.complete = True
            elif kind != "ping":
                raise ApiRequestError("LLM_PROVIDER_INVALID_RESPONSE", 502)
            return "", ""
        kind = data.get("type")
        if event and event != kind:
            raise ApiRequestError("LLM_PROVIDER_INVALID_RESPONSE", 502)
        if kind == "response.output_text.delta":
            return _text(data.get("delta")), ""
        if kind in {"response.reasoning_text.delta", "response.reasoning_summary_text.delta"}:
            return "", _text(data.get("delta"))
        if kind == "response.completed":
            self.response = _object(data.get("response"))
            self.complete = True
        elif not isinstance(kind, str) or not kind.startswith("response."):
            raise ApiRequestError("LLM_PROVIDER_INVALID_RESPONSE", 502)
        return "", ""

    def result(self) -> NativeResponse:
        if not self.complete:
            raise ApiRequestError("LLM_PROVIDER_STREAM_TRUNCATED", 502)
        if self.api_type.shape == "chat-completions":
            if self.calls:
                self.message["tool_calls"] = [self.calls[i] for i in sorted(self.calls)]
            return parse_response(
                {"choices": [{"message": self.message, "finish_reason": self.finish}], "usage": self.usage},
                self.api_type,
            )
        if self.api_type.shape == "anthropic-messages":
            return parse_response(
                {
                    "role": "assistant",
                    "content": [self.blocks[i] for i in sorted(self.blocks)],
                    "stop_reason": self.finish,
                    "usage": self.usage,
                },
                self.api_type,
            )
        return parse_response(self.response, self.api_type)


def tools_non_empty(body: dict[str, Any]) -> bool:
    """PLAN-0591 I1: rendered `tools` length > 0 (built-in tools included)."""
    tools = body.get("tools")
    return isinstance(tools, list) and len(tools) > 0


# PLAN-0605: apiTypes whose renderer can emit image content parts. Anything else
# must fail closed even when the capability data claims vision support, so a
# missing renderer can never degrade into "silently drops the image".
VISION_RENDERERS: frozenset[str] = frozenset({"openai-chat-completions"})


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
        if dispatch is not None:
            # task-1202 / D-1956: chat egress is CP-mediated. CP owns the provider
            # credential, the endpoint and the auth header, so this path must never
            # read them from the lease — a grant that still carries them is ignored.
            #
            # task-1284: a connection-scoped lease carries its own identity (no chat run),
            # so it authenticates with the CP service token instead of a run token.
            if dispatch.lease:
                if not dispatch.service_token:
                    raise ApiRequestError("SERVICE_TOKEN_MISSING", 401)
                token = dispatch.service_token
            else:
                if not dispatch.run_token or not dispatch.run_id:
                    raise ApiRequestError("RUN_TOKEN_MISSING", 401)
                token = dispatch.run_token
            self.url = dispatch.cp_url.rstrip("/") + "/internal/v1/llm/dispatch"
            self.headers = {
                "Content-Type": "application/json",
                "X-Request-Id": request_id,
                "Authorization": f"Bearer {token}",
            }
        else:
            # judge / template probe hold no chat-run identity, so they stay
            # provider-direct until task-1284 gives the dispatch endpoint a second
            # identity source. The lease→(url, headers) resolution lives with the
            # other provider-endpoint helpers, not in the chat transport.
            from xihe_agent.config_client import resolve_provider_transport

            self.url, self.headers = resolve_provider_transport(api_type, grant, request_id)

    @classmethod
    def dispatch_via_cp(
        cls,
        api_type: ChatApiType,
        grant: dict[str, Any],
        request_id: str,
        timeout: float,
        dispatch: CpDispatch,
    ) -> ApiSender:
        """CP-mediated sender for callers without a chat run (judge / template probe, task-1284).

        Named as a factory so the only literal construction site stays in the chat adapter and
        this class; the judge/probe hold a connection-scoped lease and send through CP.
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
            raise ApiRequestError("LLM_VISION_ROUTE_UNSUPPORTED")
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
            async with asyncio.timeout(self.timeout), httpx.AsyncClient(follow_redirects=False) as client:  # noqa: SIM117 -- client owns nested streamed response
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
