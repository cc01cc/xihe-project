"""Prometheus text exposition for the Agent process (task-1151).

The exporter is deliberately small: it exposes the provider-attempt facts the
Agent already owns, plus its build identity. End-to-end and tool metrics stay
with CP/Runtime respectively.
"""

from xihe_agent.observability.metrics import (
    REGISTRY,
    TransportEventQueue,
    observe_run_lifecycle,
    observe_run_seconds,
    observe_transport_event,
    render_metrics,
    router,
)

__all__ = [
    "REGISTRY",
    "TransportEventQueue",
    "observe_run_lifecycle",
    "observe_run_seconds",
    "observe_transport_event",
    "render_metrics",
    "router",
]
