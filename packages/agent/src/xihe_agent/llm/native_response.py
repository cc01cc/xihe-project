"""Native response parsing: provider wire JSON -> `NativeResponse` (task-1268).

Split out of `llm/api_sender.py`. Pure: no transport, no retry, no provider-name
guessing. Behavior moved verbatim; `api_sender` re-exports the public names.
"""

from __future__ import annotations

import copy
from dataclasses import dataclass, field
from typing import Any

from xihe_agent.llm.api_request import ApiRequestError, ChatApiType, strict_json
from xihe_agent.llm.error_classification import (
    LLM_PROVIDER_ERROR,
    LLM_PROVIDER_INVALID_RESPONSE,
    LLM_TOOL_ARGUMENTS_TRUNCATED,
)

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
        raise ApiRequestError(LLM_PROVIDER_INVALID_RESPONSE, 502)
    return value


def _array(value: Any, *, nullable: bool = False) -> list[Any]:
    # openai-compat providers send explicit `"tool_calls": null` in chunks or
    # messages without calls; a present null means "no calls", while every
    # other non-list shape stays rejected (PLAN-0493 T0.2 diagnosis, approved
    # minimal patch).
    if value is None and nullable:
        return []
    if not isinstance(value, list):
        raise ApiRequestError(LLM_PROVIDER_INVALID_RESPONSE, 502)
    return value


def _text(value: Any) -> str:
    if not isinstance(value, str):
        raise ApiRequestError(LLM_PROVIDER_INVALID_RESPONSE, 502)
    return value


def _call(call_id: Any, name: Any, arguments: Any) -> dict[str, Any]:
    if not isinstance(call_id, str) or not call_id or not isinstance(name, str) or not name:
        raise ApiRequestError(LLM_PROVIDER_INVALID_RESPONSE, 502)
    try:
        args = strict_json(arguments) if isinstance(arguments, str) else arguments
    except ApiRequestError as exc:
        # task-111: a truncated native tool_call arguments payload is a
        # provider contract break, not a generic stream failure. Keep a bounded
        # redacted fragment for diagnosis under its own terminal code (D-206).
        raise ApiRequestError(
            LLM_TOOL_ARGUMENTS_TRUNCATED, 502, arguments if isinstance(arguments, str) else None
        ) from exc
    if not isinstance(args, dict):
        raise ApiRequestError(LLM_PROVIDER_INVALID_RESPONSE, 502)
    return {"id": call_id, "name": name, "args": args, "type": "tool_call"}


def parse_response(data: Any, api_type: ChatApiType) -> NativeResponse:
    data = _object(data)
    if data.get("error"):
        raise ApiRequestError(LLM_PROVIDER_ERROR, 502)
    result = NativeResponse()
    if api_type.parser == "chat-completions":
        choices = _array(data.get("choices"))
        if len(choices) != 1:
            raise ApiRequestError(LLM_PROVIDER_INVALID_RESPONSE, 502)
        choice = _object(choices[0])
        if not choice.get("finish_reason"):
            raise ApiRequestError(LLM_PROVIDER_INVALID_RESPONSE, 502)
        result.finish_reason = _finish_reason(choice.get("finish_reason"))
        message = _object(choice.get("message"))
        if message.get("role") != "assistant":
            raise ApiRequestError(LLM_PROVIDER_INVALID_RESPONSE, 502)
        result.records = [copy.deepcopy(message)]
        content = message.get("content")
        if content is not None:
            result.text = _text(content)
        for call in _array(message.get("tool_calls"), nullable=True):
            call = _object(call)
            function = _object(call.get("function"))
            if call.get("type") != "function":
                raise ApiRequestError(LLM_PROVIDER_INVALID_RESPONSE, 502)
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
    elif api_type.parser == "anthropic-messages":
        blocks = _array(data.get("content"))
        if data.get("role") != "assistant" or not data.get("stop_reason"):
            raise ApiRequestError(LLM_PROVIDER_INVALID_RESPONSE, 502)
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
                raise ApiRequestError(LLM_PROVIDER_INVALID_RESPONSE, 502)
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
    elif api_type.parser == "responses":
        if data.get("status") != "completed":
            raise ApiRequestError(LLM_PROVIDER_INVALID_RESPONSE, 502)
        # Non-"completed" statuses are rejected above, so this is informational only:
        # an incomplete response never reaches the truncation check.
        result.finish_reason = _finish_reason(data.get("status"))
        records = _array(data.get("output"))
        result.records = copy.deepcopy(records)
        for item in records:
            item = _object(item)
            if item.get("type") == "message":
                if item.get("role") != "assistant":
                    raise ApiRequestError(LLM_PROVIDER_INVALID_RESPONSE, 502)
                for block in _array(item.get("content")):
                    block = _object(block)
                    if block.get("type") == "output_text":
                        result.text += _text(block.get("text"))
            elif item.get("type") == "function_call":
                result.calls.append(_call(item.get("call_id"), item.get("name"), item.get("arguments")))
            elif item.get("type") != "reasoning":
                raise ApiRequestError(LLM_PROVIDER_INVALID_RESPONSE, 502)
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
    else:
        raise ApiRequestError(LLM_PROVIDER_INVALID_RESPONSE, 502)
    return result
