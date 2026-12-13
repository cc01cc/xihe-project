"""request_approval tool surface, agent-side events and CP grant-hash vectors."""

import asyncio
import hashlib
import json
from datetime import UTC, datetime

import pytest
from _approval_tool_fixtures import _make_context, _publishing_sink, _wait_for_published
from _approval_tool_fixtures import tool as tool

from xihe_agent.adapters.approval_tool import (
    APPROVAL_EVENT_SINK_KEY,
    ApprovalAgentTool,
    ApprovalExpiredError,
    ApprovalProtocolError,
    ApprovalRejectedError,
    is_valid_approval_request_id,
    parse_approval_expiry,
    redact_approval_details,
)
from xihe_agent.interfaces.context import AgentContext


def test_approval_tool_creation(tool):
    assert tool.name == "request_approval"
    assert "human approval" in tool.description
    assert tool.spec.input_schema["required"] == ["action"]
    assert tool.coordinator.pending_requests == {}
    assert tool.coordinator.pending_payloads == {}
    assert tool.coordinator.approval_results == {}


@pytest.mark.asyncio
async def test_approval_pending(tool):
    published: list[dict] = []
    context = _make_context("legacy-pending", {"runId": "run-pending"})
    context.metadata[APPROVAL_EVENT_SINK_KEY] = _publishing_sink(published)

    request_task = asyncio.create_task(
        tool.execute({"action": "delete file", "details": "/tmp/test.txt"}, context)
    )
    await _wait_for_published(published)

    pending = tool.get_pending()
    assert len(pending) == 1
    assert pending[0]["requestId"] == published[0]["requestId"]
    assert pending[0]["action"] == "delete file"
    assert pending[0]["details"] == "/tmp/test.txt"

    tool.resolve_approval(published[0]["requestId"], True)
    approved_result = await request_task
    assert approved_result["status"] == "approved"


@pytest.mark.asyncio
async def test_approval_resolve(tool):
    published: list[dict] = []
    context = _make_context("legacy-resolve")
    context.metadata[APPROVAL_EVENT_SINK_KEY] = _publishing_sink(published)

    request_task = asyncio.create_task(tool.execute({"action": "format disk", "details": "/dev/sda"}, context))
    await _wait_for_published(published)

    request_id = published[0]["requestId"]
    assert tool.resolve_approval(request_id, True) is True
    result = await request_task
    assert result["status"] == "approved"
    assert result["requestId"] == request_id


@pytest.mark.asyncio
async def test_approval_rejection(tool):
    published: list[dict] = []
    context = _make_context("legacy-reject")
    context.metadata[APPROVAL_EVENT_SINK_KEY] = _publishing_sink(published)

    request_task = asyncio.create_task(tool.execute({"action": "delete database"}, context))
    await _wait_for_published(published)

    tool.resolve_approval(published[0]["requestId"], False)
    with pytest.raises(ApprovalRejectedError):
        await request_task


def test_approval_already_resolved(tool):
    result = tool.resolve_approval("nonexistent-id", True)
    assert result is False


def test_approval_get_pending_returns_list(tool):
    pending = tool.get_pending()
    assert isinstance(pending, list)

    tool.coordinator.pending_payloads["test-id"] = {
        "requestId": "test-id",
        "action": "restart service",
        "details": "nginx",
    }
    pending = tool.get_pending()
    assert len(pending) == 1
    assert pending[0]["requestId"] == "test-id"
    assert pending[0]["action"] == "restart service"


@pytest.mark.asyncio
async def test_agent_approval_emits_canonical_event_before_waiting():
    import asyncio

    tool = ApprovalAgentTool(timeout_seconds=1)
    context = AgentContext.empty("session-1")
    context.metadata.update({"runId": "run-1", "sessionId": "session-1", "workspaceId": "workspace-1"})
    published = []

    async def publish(payload):
        published.append(payload)

    context.metadata["_approval_event_sink"] = publish
    request_task = asyncio.create_task(tool.execute({"action": "delete file", "details": "README.md"}, context))
    for _ in range(10):
        if published:
            break
        await asyncio.sleep(0)

    assert len(published) == 1
    payload = published[0]
    assert payload["requestId"] in tool.pending_requests
    assert payload["runId"] == "run-1"
    assert payload["sessionId"] == "session-1"
    assert payload["workspaceId"] == "workspace-1"
    assert payload["tool"] == "request_approval"
    assert payload["action"] == "delete file"
    assert payload["details"] == "README.md"
    assert payload["expiresAt"].endswith("Z")

    tool.resolve_approval(payload["requestId"], True)
    result = await request_task
    # G3-a: the approved result is the request-approval envelope.
    assert result["status"] == "approved"
    assert result["requestId"] == payload["requestId"]
    assert result["feedback"] == ""
    assert '"status":"approved"' in result["content"]


@pytest.mark.asyncio
async def test_agent_approval_expires_fail_closed():

    tool = ApprovalAgentTool(timeout_seconds=0.01)
    context = AgentContext.empty("session-expired")
    published = []

    async def publish(payload):
        published.append(payload)

    context.metadata["_approval_event_sink"] = publish
    with pytest.raises(ApprovalExpiredError):
        await tool.execute({"action": "rotate key"}, context)
    assert published[0]["requestId"] not in tool.pending_requests


@pytest.mark.asyncio
async def test_agent_approval_rejection_is_terminal():
    import asyncio

    tool = ApprovalAgentTool(timeout_seconds=1)
    context = AgentContext.empty("session-rejected")
    published = []

    async def publish(payload):
        published.append(payload)

    context.metadata["_approval_event_sink"] = publish
    request_task = asyncio.create_task(tool.execute({"action": "delete file"}, context))
    for _ in range(10):
        if published:
            break
        await asyncio.sleep(0)

    tool.resolve_approval(published[0]["requestId"], False)
    with pytest.raises(ApprovalRejectedError):
        await request_task


# --- canonical arguments hash (CP grant matching) ---


def test_canonical_hash_matches_cp_vector():
    """Cross-language fixture: the hash below is asserted by the CP test
    ApprovalServiceTest.consumeApprovedGrantCrossLanguageCanonicalVector,
    which recomputes it with Jackson (ORDER_MAP_ENTRIES_BY_KEYS + compact).
    If this hash changes, both suites must change in the same commit."""
    wrapper = {
        "tool": "write_file",
        "arguments": {
            "path": "notes/大文件.md",
            "content": '中文内容 line1\nline2 "quoted"',
            "mode": "overwrite",
            "size": 1234,
            "flag": True,
            "nested": {"b": 1, "a": [1, 2, "x"], "e": "", "d": None},
        },
    }
    details = json.dumps(wrapper, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    preview, arguments_hash = redact_approval_details(details)
    assert arguments_hash == "827e3965b8f623f5722f1ba4f8a29dd38fce8d661b92e386d27502a4fa2a7c27"
    assert preview == details


def test_canonical_hash_is_input_format_independent():
    """Same logical object, different key order / spacing -> same hash."""
    compact = json.dumps(
        {"tool": "write_file", "arguments": {"path": "a.md", "content": "hi"}},
        ensure_ascii=False,
        sort_keys=True,
        separators=(",", ":"),
    )
    spaced = json.dumps(
        {"arguments": {"content": "hi", "path": "a.md"}, "tool": "write_file"},
        ensure_ascii=False,
        indent=2,
    )
    _, hash_compact = redact_approval_details(compact)
    _, hash_spaced = redact_approval_details(spaced)
    assert hash_compact == hash_spaced


def test_hash_covers_full_arguments_beyond_preview_limit():
    """>500-char arguments must hash the FULL canonical
    form so CP can match after preview truncation."""
    big_content = "x" * 2000
    details = json.dumps(
        {"tool": "write_file", "arguments": {"path": "big.md", "content": big_content}},
        ensure_ascii=False,
        sort_keys=True,
        separators=(",", ":"),
    )
    preview, arguments_hash = redact_approval_details(details)
    assert preview.endswith("…[truncated]")
    full_hash = hashlib.sha256(details.encode("utf-8")).hexdigest()
    assert arguments_hash == full_hash
    truncated_hash = hashlib.sha256((details[:500] + "…[truncated]").encode("utf-8")).hexdigest()
    assert arguments_hash != truncated_hash


def test_parse_approval_expiry_normalizes_and_validates():
    parsed = parse_approval_expiry("2026-09-15T15:00:00Z")
    assert parsed == datetime(2026, 9, 15, 15, 0, tzinfo=UTC)
    assert parse_approval_expiry("2026-09-15T15:00:00").tzinfo == UTC
    assert parse_approval_expiry(parsed) == parsed
    with pytest.raises(ApprovalProtocolError):
        parse_approval_expiry("not-a-timestamp")
    with pytest.raises(ApprovalProtocolError):
        parse_approval_expiry(None)


def test_is_valid_approval_request_id_matches_cp_shape():
    assert is_valid_approval_request_id("3b1c9f6e-1f2a-4b3c-8d4e-5f6a7b8c9d0e")
    assert is_valid_approval_request_id("apr-0001")
    assert not is_valid_approval_request_id("")
    assert not is_valid_approval_request_id("has space")
    assert not is_valid_approval_request_id("x" * 129)
    assert not is_valid_approval_request_id(None)
