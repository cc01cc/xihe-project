"""Run-scoped helpers for the chat route: usage wire mapping, RAG slot, guidance close, CP seams.

These are the pieces `POST /internal/v1/agent/chat` needs but does not own: the provider
usage projection, the CP-retrieved RAG slot, the guidance-consumer close, and the two
CP clients bound to this run's lease. They live here to keep `api/chat.py` a route module;
`api/chat.py` re-exports every name, so imports, `chat_mod` lookups and the tests that
monkeypatch these seams keep resolving through the route module.
"""

from __future__ import annotations

import asyncio
from typing import Any

from loguru import logger

from xihe_agent.adapters.api_chat_model import ApiChatModel
from xihe_agent.agent_runner.guidance import GuidanceConsumer
from xihe_agent.app_state import cp_context_service_client, cp_event_store_client
from xihe_agent.context.event_sourced_provider import EventSourcedContextProvider
from xihe_agent.llm.api_request import ApiRequestError, uses_rag_context

# Normalized provider counter -> usage wire field.
_PROVIDER_USAGE_WIRE: dict[str, str] = {
    "input_tokens": "inputTokens",
    "output_tokens": "outputTokens",
    "cache_read_input_tokens": "cacheReadInputTokens",
}


def _apply_provider_usage(usage_data: dict[str, Any], model: ApiChatModel) -> None:
    """Separate provider truth from local estimation.

    Only counters the provider actually returned are surfaced; a counter no
    dispatched step reported is dropped from the wire and listed as unknown
    instead of being reported as 0. `source` keeps describing the provider
    counters, so cost mapping still sees `real` only for real numbers.
    """
    reported = model.provider_reported
    totals = model.provider_usage_totals
    for counter, wire in _PROVIDER_USAGE_WIRE.items():
        if counter in reported:
            usage_data[wire] = totals[counter]
        else:
            usage_data.pop(wire, None)
    if {"input_tokens", "output_tokens"} <= reported:
        usage_data["totalTokens"] = totals["input_tokens"] + totals["output_tokens"]
    else:
        usage_data.pop("totalTokens", None)
    unknown = sorted(model.provider_unknown)
    if unknown:
        usage_data["providerUnknownFields"] = unknown
    else:
        usage_data.pop("providerUnknownFields", None)
    if reported:
        usage_data["source"] = "real"
    else:
        usage_data["source"] = "estimated" if usage_data.get("estimatedInputTokens") else "fallback"


def _run_rag_context(data: dict[str, Any], body_source: str) -> tuple[str, str]:
    """Consume CP-retrieved context; never query the RAG data plane here."""
    raw = data.get("rag_context")
    if raw is not None and not isinstance(raw, str):
        raise ApiRequestError("RAG_CONTEXT_INVALID", 400)
    if not uses_rag_context(body_source):
        return "", "disabled"
    context = raw or ""
    return context, "ready" if context else "empty"


async def _close_guidance_consumer(consumer: GuidanceConsumer | None) -> None:
    if consumer is None:
        return
    try:
        await asyncio.shield(consumer.aclose())
    except asyncio.CancelledError:
        raise
    except Exception as e:  # noqa: BLE001 — close failure must not change the Run result
        logger.warning("guidance consumer close failed: {}", e)


def _run_scoped_event_store(run_lease: str):
    """The run's view of the CP event store; module-level so tests can substitute it."""
    return cp_event_store_client.with_run_lease(run_lease)


def _run_scoped_context_provider(run_lease: str):
    """The run's view of the CP context provider; module-level so tests can substitute it."""
    return EventSourcedContextProvider(cp_context_service_client.with_run_lease(run_lease))
