"""ApprovalCoordinator state machine, TTL, cancellation and external CP-gate waiters."""

import asyncio
import json
from datetime import UTC, datetime, timedelta
from unittest.mock import AsyncMock

import pytest
from _approval_tool_fixtures import _make_context, _publishing_sink, _wait_for_published
from _approval_tool_fixtures import tool as tool

from xihe_agent.adapters.approval_tool import (
    APPROVAL_EVENT_SINK_KEY,
    ApprovalAgentTool,
    ApprovalCoordinator,
    ApprovalExpiredError,
    ApprovalProtocolError,
    ApprovalRejectedError,
)

# ---------------------------------------------------------------------------
# Coordinator state machine: pending -> approved/rejected/expired
# ---------------------------------------------------------------------------


@pytest.mark.asyncio
async def test_coordinator_pending_payload_is_preserved_and_resolves_approved():
    coordinator = ApprovalCoordinator(timeout_seconds=1)
    published: list[dict] = []
    context = _make_context(
        "session-state",
        {"runId": "run-1", "sessionId": "session-state", "workspaceId": "ws-1"},
    )

    request_task = asyncio.create_task(
        coordinator.request("delete file", "README.md", context, _publishing_sink(published))
    )
    await _wait_for_published(published)

    request_id = published[0]["requestId"]
    status = coordinator.get_status(request_id)
    assert status is not None
    assert status["status"] == "pending"
    assert status["tool"] == "request_approval"
    assert status["action"] == "delete file"
    assert status["details"] == "README.md"
    assert status["runId"] == "run-1"
    assert status["sessionId"] == "session-state"
    assert status["workspaceId"] == "ws-1"
    assert status["expiresAt"].endswith("Z")
    assert len(coordinator.get_pending()) == 1
    assert coordinator.get_pending()[0]["requestId"] == request_id

    resolved_status, decision = coordinator.resolve_status(request_id, True)
    assert (resolved_status, decision) == ("accepted", True)

    result = await request_task
    # G3-a: the approved result is the request-approval envelope.
    assert result == {
        "content": json.dumps(
            {"feedback": "", "requestId": request_id, "status": "approved"},
            ensure_ascii=False,
            sort_keys=True,
            separators=(",", ":"),
        ),
        "requestId": request_id,
        "status": "approved",
        "feedback": "",
    }

    completed = coordinator.get_status(request_id)
    assert completed is not None
    assert completed["status"] == "approved"
    assert completed["approved"] is True
    assert completed["action"] == "delete file"
    assert coordinator.get_pending() == []


@pytest.mark.asyncio
async def test_coordinator_reject_transition_preserves_payload_and_raises():
    coordinator = ApprovalCoordinator(timeout_seconds=1)
    published: list[dict] = []
    context = _make_context("session-reject-state")

    request_task = asyncio.create_task(coordinator.request("rm -rf", None, context, _publishing_sink(published)))
    await _wait_for_published(published)
    request_id = published[0]["requestId"]

    assert coordinator.resolve_status(request_id, False) == ("accepted", False)
    with pytest.raises(ApprovalRejectedError):
        await request_task

    completed = coordinator.get_status(request_id)
    assert completed is not None
    assert completed["status"] == "rejected"
    assert completed["approved"] is False
    assert completed["requestId"] == request_id


@pytest.mark.asyncio
async def test_coordinator_reject_carries_bounded_feedback_to_terminal_error():
    """Rejection feedback travels CP→Agent and surfaces in the terminal error."""
    coordinator = ApprovalCoordinator(timeout_seconds=1)
    published: list[dict] = []
    context = _make_context("session-reject-feedback")

    request_task = asyncio.create_task(coordinator.request("rm -rf", None, context, _publishing_sink(published)))
    await _wait_for_published(published)
    request_id = published[0]["requestId"]

    assert coordinator.resolve_status(request_id, False, "x" * 900) == ("accepted", False)
    with pytest.raises(ApprovalRejectedError) as error:
        await request_task

    message = str(error.value)
    assert "User feedback:" in message
    assert message.count("x") == 512
    assert coordinator.approval_feedback == {}


@pytest.mark.asyncio
async def test_coordinator_expiry_transitions_to_expired_and_raises():
    coordinator = ApprovalCoordinator(timeout_seconds=0.01)
    published: list[dict] = []
    context = _make_context("session-expiry-state")

    with pytest.raises(ApprovalExpiredError):
        await coordinator.request("rotate key", None, context, _publishing_sink(published))

    request_id = published[0]["requestId"]
    completed = coordinator.get_status(request_id)
    assert completed is not None
    assert completed["status"] == "expired"
    assert completed["approved"] is None
    assert completed["requestId"] == request_id
    assert coordinator.resolve_status(request_id, True) == ("expired", None)


# ---------------------------------------------------------------------------
# Duplicate decision idempotency
# ---------------------------------------------------------------------------


@pytest.mark.asyncio
async def test_duplicate_same_decision_returns_already_decided_and_consistent_result():
    coordinator = ApprovalCoordinator(timeout_seconds=1)
    published: list[dict] = []
    context = _make_context("session-dup-approve")

    request_task = asyncio.create_task(coordinator.request("deploy", None, context, _publishing_sink(published)))
    await _wait_for_published(published)
    request_id = published[0]["requestId"]

    assert coordinator.resolve_status(request_id, True) == ("accepted", True)
    assert coordinator.resolve_status(request_id, True) == ("already_decided", True)
    assert coordinator.resolve_status(request_id, True) == ("already_decided", True)

    result = await request_task
    assert result["status"] == "approved"

    # After completion the terminal outcome keeps reporting already_decided.
    assert coordinator.resolve_status(request_id, True) == ("already_decided", True)


@pytest.mark.asyncio
async def test_duplicate_same_rejection_is_idempotent_after_completion():
    coordinator = ApprovalCoordinator(timeout_seconds=1)
    published: list[dict] = []
    context = _make_context("session-dup-reject")

    request_task = asyncio.create_task(coordinator.request("drop table", None, context, _publishing_sink(published)))
    await _wait_for_published(published)
    request_id = published[0]["requestId"]

    assert coordinator.resolve_status(request_id, False) == ("accepted", False)
    with pytest.raises(ApprovalRejectedError):
        await request_task

    assert coordinator.resolve_status(request_id, False) == ("already_decided", False)
    assert coordinator.get_status(request_id)["status"] == "rejected"


# ---------------------------------------------------------------------------
# Conflicting decisions
# ---------------------------------------------------------------------------


@pytest.mark.asyncio
async def test_opposite_decisions_report_conflict():
    coordinator = ApprovalCoordinator(timeout_seconds=1)
    published: list[dict] = []
    context = _make_context("session-conflict")

    request_task = asyncio.create_task(coordinator.request("scale cluster", None, context, _publishing_sink(published)))
    await _wait_for_published(published)
    request_id = published[0]["requestId"]

    status, decision = coordinator.resolve_status(request_id, True)
    assert (status, decision) == ("accepted", True)

    status, decision = coordinator.resolve_status(request_id, False)
    assert (status, decision) == ("conflict", True)

    result = await request_task
    assert result["status"] == "approved"

    # Post-completion conflict still reports the recorded decision.
    assert coordinator.resolve_status(request_id, False) == ("conflict", True)


# ---------------------------------------------------------------------------
# Completed TTL: queryable within timeout, purged after timeout
# ---------------------------------------------------------------------------


@pytest.mark.asyncio
async def test_completed_outcome_survives_within_ttl(monkeypatch):
    import xihe_agent.adapters.approval_tool as approval_module

    coordinator = ApprovalCoordinator(timeout_seconds=60)
    published: list[dict] = []
    context = _make_context("session-ttl")

    request_task = asyncio.create_task(coordinator.request("cleanup cache", None, context, _publishing_sink(published)))
    await _wait_for_published(published)
    request_id = published[0]["requestId"]

    coordinator.resolve_status(request_id, True)
    assert (await request_task)["status"] == "approved"

    # Freeze just under the TTL boundary; outcome must remain queryable.
    just_before_expiry = coordinator.completed_at[request_id] + timedelta(seconds=59)
    frozen = _FrozenDatetime(just_before_expiry)
    monkeypatch.setattr(approval_module, "datetime", frozen)

    assert coordinator.get_status(request_id) is not None
    assert coordinator.get_pending() == []
    assert coordinator.resolve_status(request_id, True) == ("already_decided", True)


@pytest.mark.asyncio
async def test_completed_outcome_is_purged_after_ttl(monkeypatch):
    import xihe_agent.adapters.approval_tool as approval_module

    coordinator = ApprovalCoordinator(timeout_seconds=60)
    published: list[dict] = []
    context = _make_context("session-ttl-purge")

    request_task = asyncio.create_task(coordinator.request("cleanup cache", None, context, _publishing_sink(published)))
    await _wait_for_published(published)
    request_id = published[0]["requestId"]

    coordinator.resolve_status(request_id, True)
    await request_task

    after_expiry = coordinator.completed_at[request_id] + timedelta(seconds=61)
    monkeypatch.setattr(approval_module, "datetime", _FrozenDatetime(after_expiry))

    assert coordinator.get_status(request_id) is None
    assert coordinator.resolve_status(request_id, True) == ("not_found", None)


class _FrozenDatetime:
    """Instance that replaces ``datetime`` in approval_tool: now() is frozen, rest delegates."""

    def __init__(self, fixed_now: datetime) -> None:
        self._fixed_now = fixed_now

    def now(self, tz=None):
        if tz is not None:
            return self._fixed_now.astimezone(tz)
        return self._fixed_now

    def __getattr__(self, name):
        return getattr(datetime, name)


# ---------------------------------------------------------------------------
# Agent restart: fresh coordinator has no knowledge of prior requests
# ---------------------------------------------------------------------------


@pytest.mark.asyncio
async def test_new_coordinator_instance_cannot_see_old_requests():
    first = ApprovalCoordinator(timeout_seconds=60)
    published_first: list[dict] = []
    context = _make_context("session-restart")

    request_task = asyncio.create_task(first.request("restart probe", None, context, _publishing_sink(published_first)))
    await _wait_for_published(published_first)
    request_id = published_first[0]["requestId"]
    first.resolve_status(request_id, True)
    await request_task

    restarted = ApprovalCoordinator(timeout_seconds=60)
    assert restarted.get_status(request_id) is None
    assert restarted.get_pending() == []
    assert restarted.resolve_status(request_id, True) == ("not_found", None)


# ---------------------------------------------------------------------------
# Event sink isolation
# ---------------------------------------------------------------------------


@pytest.mark.asyncio
async def test_request_without_sink_raises_and_leaves_no_pending():
    coordinator = ApprovalCoordinator(timeout_seconds=1)
    context = _make_context("session-no-sink")

    with pytest.raises(RuntimeError, match="could not be delivered"):
        await coordinator.request("delete file", None, context, None)

    assert coordinator.get_pending() == []
    assert coordinator.pending_requests == {}
    assert coordinator.pending_payloads == {}


@pytest.mark.asyncio
async def test_non_callable_sink_is_treated_as_none():
    tool = ApprovalAgentTool(timeout_seconds=1)
    context = _make_context("session-bad-sink", {APPROVAL_EVENT_SINK_KEY: "not-callable"})

    with pytest.raises(RuntimeError, match="could not be delivered"):
        await tool.execute({"action": "delete file"}, context)

    assert tool.get_pending() == []
    assert tool.coordinator.pending_requests == {}


# ---------------------------------------------------------------------------
# Reject -> no downstream tool: coordinator gains no new pending after rejection
# ---------------------------------------------------------------------------


@pytest.mark.asyncio
async def test_reject_raises_and_produces_no_new_pending():
    coordinator = ApprovalCoordinator(timeout_seconds=1)
    published: list[dict] = []
    context = _make_context("session-no-downstream")

    request_task = asyncio.create_task(coordinator.request("delete file", None, context, _publishing_sink(published)))
    await _wait_for_published(published)
    request_id = published[0]["requestId"]

    coordinator.resolve_status(request_id, False)
    with pytest.raises(ApprovalRejectedError):
        await request_task

    assert coordinator.get_pending() == []
    assert coordinator.pending_requests == {}
    assert coordinator.pending_payloads == {}


# ---------------------------------------------------------------------------
# Publish-before-wait ordering
# ---------------------------------------------------------------------------


@pytest.mark.asyncio
async def test_event_sink_is_called_before_entering_wait():
    coordinator = ApprovalCoordinator(timeout_seconds=1)
    context = _make_context("session-order")

    order: list[str] = []

    async def recording_sink(payload):
        order.append("publish")

    waiting_sink = AsyncMock(side_effect=recording_sink)
    request_task = asyncio.create_task(coordinator.request("delete file", None, context, waiting_sink))

    for _ in range(100):
        if waiting_sink.call_count:
            break
        await asyncio.sleep(0)

    assert waiting_sink.call_count == 1
    assert order == ["publish"]

    # The request is registered as pending (waiting) only after the sink ran.
    request_id = waiting_sink.call_args.args[0]["requestId"]
    assert request_id in coordinator.pending_requests
    assert coordinator.get_status(request_id)["status"] == "pending"

    coordinator.resolve_status(request_id, True)
    result = await request_task
    assert result["status"] == "approved"
    assert waiting_sink.await_count == 1


# ---------------------------------------------------------------------------
# task cancellation must clean up pending approvals
# ---------------------------------------------------------------------------


@pytest.mark.asyncio
async def test_cancellation_while_waiting_cleans_pending_state():
    coordinator = ApprovalCoordinator(timeout_seconds=60)
    published: list[dict] = []
    context = _make_context("session-cancel-wait")

    request_task = asyncio.create_task(
        coordinator.request("delete file", "README.md", context, _publishing_sink(published))
    )
    await _wait_for_published(published)
    request_id = published[0]["requestId"]
    assert request_id in coordinator.pending_requests

    request_task.cancel()
    with pytest.raises(asyncio.CancelledError):
        await request_task

    assert coordinator.get_pending() == []
    assert coordinator.pending_requests == {}
    assert coordinator.pending_payloads == {}
    # A late decision has no stale pending record to replay.
    assert coordinator.resolve_status(request_id, True) == ("not_found", None)


@pytest.mark.asyncio
async def test_cancellation_during_publish_cleans_pending_state():
    coordinator = ApprovalCoordinator(timeout_seconds=60)
    context = _make_context("session-cancel-publish")
    entered = asyncio.Event()

    async def blocking_sink(payload):
        entered.set()
        await asyncio.sleep(30)

    request_task = asyncio.create_task(coordinator.request("deploy", None, context, blocking_sink))
    await asyncio.wait_for(entered.wait(), timeout=1)
    assert coordinator.pending_requests != {}

    request_task.cancel()
    with pytest.raises(asyncio.CancelledError):
        await request_task

    assert coordinator.get_pending() == []
    assert coordinator.pending_requests == {}
    assert coordinator.pending_payloads == {}


# ---------------------------------------------------------------------------
# External (CP-gate) waiter registered via await_external
# ---------------------------------------------------------------------------


def _external_deadline(seconds: float = 30.0) -> datetime:
    return datetime.now(UTC) + timedelta(seconds=seconds)


@pytest.mark.asyncio
async def test_await_external_registers_waiter_before_resolving_and_approves():
    coordinator = ApprovalCoordinator(timeout_seconds=5)
    context = _make_context(
        "session-external",
        {"runId": "run-9", "workspaceId": "ws-9"},
    )

    task = asyncio.create_task(coordinator.await_external("apr-ext-1", "read_file", _external_deadline(), context))
    await asyncio.sleep(0)

    pending = coordinator.get_status("apr-ext-1")
    assert pending is not None
    assert pending["status"] == "pending"
    assert pending["tool"] == "read_file"
    assert pending["source"] == "cp_gate"
    assert pending["runId"] == "run-9"
    assert pending["workspaceId"] == "ws-9"
    assert pending["expiresAt"].endswith("Z")
    # The external waiter payload never carries raw arguments/details.
    assert "arguments" not in pending
    assert "details" not in pending
    assert len(coordinator.get_pending()) == 1

    assert coordinator.resolve_status("apr-ext-1", True) == ("accepted", True)
    assert await asyncio.wait_for(task, timeout=5) is True

    assert coordinator.get_pending() == []
    completed = coordinator.get_status("apr-ext-1")
    assert completed is not None
    assert completed["status"] == "approved"
    assert completed["approved"] is True


@pytest.mark.asyncio
async def test_await_external_rejection_carries_feedback_and_clears_state():
    coordinator = ApprovalCoordinator(timeout_seconds=5)

    task = asyncio.create_task(coordinator.await_external("apr-ext-2", "delete_file", _external_deadline()))
    await asyncio.sleep(0)

    assert coordinator.resolve_status("apr-ext-2", False, "not this file") == ("accepted", False)
    with pytest.raises(ApprovalRejectedError, match="not this file"):
        await asyncio.wait_for(task, timeout=5)

    assert coordinator.approval_feedback == {}
    assert coordinator.pending_requests == {}
    assert coordinator.get_status("apr-ext-2")["status"] == "rejected"


@pytest.mark.asyncio
async def test_await_external_expires_at_deadline_and_late_decision_is_expired():
    coordinator = ApprovalCoordinator(timeout_seconds=60)

    with pytest.raises(ApprovalExpiredError):
        await coordinator.await_external("apr-ext-3", "read_file", _external_deadline(0.05))

    assert coordinator.get_pending() == []
    assert coordinator.pending_requests == {}
    assert coordinator.pending_payloads == {}
    assert coordinator.get_status("apr-ext-3")["status"] == "expired"
    # Late decisions cannot revive an expired external request.
    assert coordinator.resolve_status("apr-ext-3", True) == ("expired", None)


@pytest.mark.asyncio
async def test_await_external_already_expired_deadline_waits_for_nothing():
    coordinator = ApprovalCoordinator(timeout_seconds=60)
    started = asyncio.get_running_loop().time()

    with pytest.raises(ApprovalExpiredError):
        await coordinator.await_external("apr-ext-4", "read_file", _external_deadline(-5))

    assert asyncio.get_running_loop().time() - started < 1.0
    assert coordinator.pending_requests == {}
    assert coordinator.get_status("apr-ext-4")["status"] == "expired"


@pytest.mark.asyncio
@pytest.mark.parametrize("request_id", ["", None, "bad id!", "x" * 200, 123])
async def test_await_external_malformed_request_id_fails_closed(request_id):
    coordinator = ApprovalCoordinator(timeout_seconds=60)

    with pytest.raises(ApprovalProtocolError):
        await coordinator.await_external(request_id, "read_file", _external_deadline())

    assert coordinator.pending_requests == {}
    assert coordinator.pending_payloads == {}


@pytest.mark.asyncio
async def test_await_external_malformed_expiry_leaves_no_partial_state():
    coordinator = ApprovalCoordinator(timeout_seconds=60)

    with pytest.raises(ApprovalProtocolError):
        await coordinator.await_external("apr-ext-5", "read_file", "not-a-timestamp")

    assert coordinator.pending_requests == {}
    assert coordinator.pending_payloads == {}
    assert coordinator.get_status("apr-ext-5") is None


@pytest.mark.asyncio
async def test_await_external_duplicate_request_id_fails_closed_without_clobbering():
    coordinator = ApprovalCoordinator(timeout_seconds=60)

    task = asyncio.create_task(coordinator.await_external("apr-ext-6", "read_file", _external_deadline()))
    await asyncio.sleep(0)

    with pytest.raises(ApprovalProtocolError):
        await asyncio.wait_for(coordinator.await_external("apr-ext-6", "read_file", _external_deadline()), timeout=2)

    assert "apr-ext-6" in coordinator.pending_requests
    coordinator.resolve_status("apr-ext-6", True)
    assert await asyncio.wait_for(task, timeout=5) is True


@pytest.mark.asyncio
async def test_await_external_cancellation_cleans_pending():
    coordinator = ApprovalCoordinator(timeout_seconds=60)

    task = asyncio.create_task(coordinator.await_external("apr-ext-7", "read_file", _external_deadline()))
    await asyncio.sleep(0)
    assert "apr-ext-7" in coordinator.pending_requests

    task.cancel()
    with pytest.raises(asyncio.CancelledError):
        await task

    assert coordinator.get_pending() == []
    assert coordinator.pending_requests == {}
    assert coordinator.pending_payloads == {}
    assert coordinator.resolve_status("apr-ext-7", True) == ("not_found", None)


@pytest.mark.asyncio
async def test_await_external_far_future_deadline_is_clamped_fail_closed(monkeypatch):
    import xihe_agent.adapters.approval_tool as approval_module

    monkeypatch.setattr(approval_module, "EXTERNAL_WAIT_CEILING_S", 0.05)
    coordinator = ApprovalCoordinator(timeout_seconds=60)

    with pytest.raises(ApprovalExpiredError):
        await coordinator.await_external("apr-ext-8", "read_file", _external_deadline(3600))

    assert coordinator.get_status("apr-ext-8")["status"] == "expired"


@pytest.mark.asyncio
async def test_agent_tool_await_external_approval_delegates_to_coordinator():
    tool = ApprovalAgentTool(timeout_seconds=5)

    task = asyncio.create_task(tool.await_external_approval("apr-facade-1", "write_file", _external_deadline()))
    await asyncio.sleep(0)

    assert tool.resolve_approval_status("apr-facade-1", True) == ("accepted", True)
    assert await asyncio.wait_for(task, timeout=5) is True
