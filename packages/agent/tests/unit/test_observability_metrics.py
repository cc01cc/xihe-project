"""task-1151: Agent metrics must move on real transport events, not on import."""

from __future__ import annotations

from fastapi import FastAPI
from fastapi.testclient import TestClient

from xihe_agent.llm.api_request import ApiRequestError
from xihe_agent.llm.transport_metrics import (
    ATTEMPT_EVENT,
    OUTCOME_ERROR,
    OUTCOME_TIMEOUT,
    TransportMetricsCollector,
)
from xihe_agent.observability.metrics import (
    REGISTRY,
    observe_run_seconds,
    observe_transport_event,
    render_metrics,
    router,
)
from xihe_agent.version import build_commit


def _sample(name: str, labels: dict[str, str] | None = None) -> float:
    value = REGISTRY.get_sample_value(name, labels or {})
    return 0.0 if value is None else value


def test_timeout_attempt_increments_only_terminal_attempts() -> None:
    before = _sample("xihe_agent_attempts_total", {"outcome": OUTCOME_TIMEOUT})

    # Progress events are not attempts and must not move the counter.
    observe_transport_event("transport_progress", {"outcome": OUTCOME_TIMEOUT})
    assert _sample("xihe_agent_attempts_total", {"outcome": OUTCOME_TIMEOUT}) == before

    observe_transport_event(ATTEMPT_EVENT, {"outcome": OUTCOME_TIMEOUT, "errorCode": None})
    assert _sample("xihe_agent_attempts_total", {"outcome": OUTCOME_TIMEOUT}) == before + 1


def test_real_transport_timeout_reaches_the_counter() -> None:
    before = _sample("xihe_agent_attempts_total", {"outcome": OUTCOME_TIMEOUT})
    recorder = TransportMetricsCollector(observe_transport_event).begin_attempt()
    recorder.failed(ApiRequestError("LLM_PROVIDER_TIMEOUT", status=504))
    assert _sample("xihe_agent_attempts_total", {"outcome": OUTCOME_TIMEOUT}) == before + 1


def test_provider_error_code_increments() -> None:
    before = _sample("xihe_agent_provider_errors_total", {"code": "LLM_PROVIDER_TIMEOUT"})
    observe_transport_event(
        ATTEMPT_EVENT,
        {"outcome": OUTCOME_ERROR, "errorCode": "LLM_PROVIDER_TIMEOUT"},
    )
    assert _sample("xihe_agent_provider_errors_total", {"code": "LLM_PROVIDER_TIMEOUT"}) == before + 1


def test_unknown_outcome_is_ignored_instead_of_inventing_a_value() -> None:
    observe_transport_event(ATTEMPT_EVENT, {"outcome": "not-a-real-outcome"})
    text = render_metrics().decode()
    assert 'outcome="not-a-real-outcome"' not in text


def test_run_histogram_moves_on_real_duration() -> None:
    before = _sample("xihe_agent_run_seconds_count")
    observe_run_seconds(1.25)
    assert _sample("xihe_agent_run_seconds_count") == before + 1


def test_build_info_and_scrape_shape() -> None:
    text = render_metrics().decode()
    assert "xihe_agent_build_info" in text
    assert "xihe_agent_run_seconds" in text
    assert _sample("xihe_agent_build_info", {"commit": build_commit() or "unknown"}) == 1.0


def test_metrics_route_is_reachable_from_loopback_only() -> None:
    app = FastAPI()
    app.include_router(router)

    loopback = TestClient(app, client=("127.0.0.1", 50000))
    response = loopback.get("/metrics")
    assert response.status_code == 200
    assert "xihe_agent_build_info" in response.text

    remote = TestClient(app, client=("203.0.113.9", 50000))
    assert remote.get("/metrics").status_code == 403


def test_main_app_mounts_metrics_route() -> None:
    from xihe_agent.main import app

    loopback = TestClient(app, client=("127.0.0.1", 50000))
    response = loopback.get("/metrics")
    assert response.status_code == 200
    assert "xihe_agent_build_info" in response.text
