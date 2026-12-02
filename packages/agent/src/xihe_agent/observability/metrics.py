"""Agent-owned Prometheus metrics and the loopback-only ``/metrics`` route.

Emit-point discipline (task-1151 requirement 3): provider-attempt outcomes are
counted here because the Agent is where those attempts happen. Tool execution is
counted by Runtime and end-to-end runs by CP; this module must not duplicate
either.

The attempt vocabulary is imported from :mod:`xihe_agent.llm.transport_metrics`
instead of being restated, so a new terminal outcome cannot silently appear in
the exporter but not in the transport event stream.
"""

from __future__ import annotations

import asyncio
import time
from collections.abc import AsyncIterator
from typing import Any

from fastapi import APIRouter, Request
from fastapi.responses import Response
from prometheus_client import (
    CONTENT_TYPE_LATEST,
    CollectorRegistry,
    Counter,
    Gauge,
    Histogram,
    generate_latest,
)

from xihe_agent.interfaces.agent_runner import AgentEvent
from xihe_agent.llm.transport_metrics import (
    ATTEMPT_EVENT,
    OUTCOME_ABORTED,
    OUTCOME_ERROR,
    OUTCOME_SUCCESS,
    OUTCOME_TIMEOUT,
)
from xihe_agent.version import build_commit

REGISTRY = CollectorRegistry(auto_describe=True)

_RUN_SECONDS = Histogram(
    "xihe_agent_run_seconds",
    "Wall clock of one Agent chat run, request admission to terminal event",
    registry=REGISTRY,
)
_ATTEMPTS = Counter(
    "xihe_agent_attempts",
    "Provider transport attempts by terminal outcome",
    ("outcome",),
    registry=REGISTRY,
)
_PROVIDER_ERRORS = Counter(
    "xihe_agent_provider_errors",
    "Provider transport terminal error codes",
    ("code",),
    registry=REGISTRY,
)
_BUILD_INFO = Gauge(
    "xihe_agent_build_info",
    "Always 1; the commit label is the payload",
    ("commit",),
    registry=REGISTRY,
)

_KNOWN_OUTCOMES = {
    OUTCOME_SUCCESS,
    OUTCOME_ERROR,
    OUTCOME_TIMEOUT,
    OUTCOME_ABORTED,
}
_LOOPBACK_HOSTS = {"127.0.0.1", "::1", "::ffff:127.0.0.1"}
_BUILD_COMMIT = build_commit() or "unknown"
_BUILD_INFO.labels(commit=_BUILD_COMMIT).set(1.0)

router = APIRouter()


def observe_transport_event(event_type: str, payload: dict[str, Any]) -> None:
    """Record one terminal provider attempt; progress events are ignored.

    Unknown outcomes are ignored rather than coerced into a new enum value:
    the transport module is the authority for outcome vocabulary.
    """
    if event_type != ATTEMPT_EVENT:
        return
    outcome = payload.get("outcome")
    if outcome not in _KNOWN_OUTCOMES:
        return
    _ATTEMPTS.labels(outcome=outcome).inc()
    error_code = payload.get("errorCode")
    if isinstance(error_code, str) and error_code:
        _PROVIDER_ERRORS.labels(code=error_code).inc()


def observe_run_seconds(seconds: float) -> None:
    """Record one Agent chat run duration (non-negative seconds)."""
    _RUN_SECONDS.observe(max(0.0, float(seconds)))


async def observe_run_lifecycle() -> AsyncIterator[None]:
    """FastAPI yield dependency: measure the full streaming response lifetime."""
    started = time.monotonic()
    try:
        yield
    finally:
        observe_run_seconds(time.monotonic() - started)


class TransportEventQueue(asyncio.Queue[Any]):
    """Queue that observes each AgentEvent on enqueue and exposes a 2-arg sink."""

    def sink(self, event_type: str, payload: dict[str, Any]) -> None:
        self.put_nowait(AgentEvent(type=event_type, data=payload))

    def put_nowait(self, item: Any) -> None:
        observe_transport_event(item.type, item.data)
        super().put_nowait(item)


def render_metrics() -> bytes:
    """Return the Prometheus text exposition for this process."""
    return generate_latest(REGISTRY)


def _is_loopback(request: Request) -> bool:
    client = request.client
    host = (client.host if client is not None else "") or ""
    return host in _LOOPBACK_HOSTS


@router.get("/metrics", include_in_schema=False)
def metrics(request: Request) -> Response:
    """Prometheus scrape endpoint; intentionally not exposed off-loopback.

    The Agent listener may be bound beyond loopback for CP traffic, so relying on the
    bind address alone would publish provider telemetry on every interface.
    """
    if not _is_loopback(request):
        return Response(status_code=403)
    return Response(content=render_metrics(), media_type=CONTENT_TYPE_LATEST)
