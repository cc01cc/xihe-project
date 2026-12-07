"""Tests for the Event Sourcing context interfaces."""

from datetime import UTC, datetime

from xihe_agent.interfaces.context import AgentContext, ContextEpoch, ContextSource
from xihe_agent.interfaces.event import Event
from xihe_agent.interfaces.message import TextMessage


def test_event_with_sequence():
    event = Event(
        aggregate_id="session-1",
        sequence=0,
        type="prompt.admitted",
        payload={"message": {"role": "human", "content": "hello"}},
        created_at=datetime.now(UTC),
    )
    assigned = event.with_sequence(5)
    assert assigned.sequence == 5
    assert assigned.aggregate_id == "session-1"


def test_agent_context_snapshot_roundtrip():
    epoch = ContextEpoch(
        epoch_id="epoch-1",
        baseline_hash="hash-1",
        system_messages=["You are xihe"],
        sources=[ContextSource(key="agents_md", source_type="agents_md", content="hi", content_hash="h1")],
    )
    ctx = AgentContext(
        aggregate_id="session-1",
        latest_sequence=3,
        messages=[TextMessage(role="human", content="hello")],
        epoch=epoch,
        runtime_state={"key": "value"},
    )
    snapshot = ctx.to_snapshot()
    restored = AgentContext.from_snapshot(snapshot)

    assert restored.aggregate_id == "session-1"
    assert restored.latest_sequence == 3
    assert len(restored.messages) == 1
    assert restored.messages[0].role == "human"
    assert restored.messages[0].content == "hello"
    assert restored.epoch is not None
    assert restored.epoch.epoch_id == "epoch-1"
    assert restored.epoch.system_messages == ["You are xihe"]
    assert restored.runtime_state == {"key": "value"}


def test_continuation_snapshot_preserves_frozen_root_instructions_and_facts():
    epoch = ContextEpoch(
        epoch_id="epoch-root",
        baseline_hash="root-hash",
        system_messages=["You are xihe"],
        source_hash="root-hash",
        l1_rendered="root A rules",
        l1_status="ok",
        l1_root_id="root-a",
        env_status="ok",
        env_branch="main",
        env_head="abc123",
        env_is_repository=True,
        env_roots={
            "root-a": {
                "root_id": "root-a",
                "status": "ok",
                "is_repository": True,
                "branch": "main",
                "head": "abc123",
                "cwd": ".",
                "platform": "windows",
                "shell": "pwsh",
                "source": "runtime_root_read",
            },
            "root-b": {
                "root_id": "root-b",
                "status": "unavailable",
                "is_repository": False,
                "branch": "",
                "head": "",
                "cwd": "vendor",
                "platform": None,
                "shell": None,
                "source": "unavailable",
            },
        },
    )
    restored = AgentContext.from_snapshot(AgentContext(
        aggregate_id="session-1",
        epoch=epoch,
    ).to_snapshot())

    assert restored.epoch is not None
    assert restored.epoch.l1_root_id == "root-a"
    assert restored.epoch.l1_rendered == "root A rules"
    assert restored.epoch.env_roots["root-a"]["branch"] == "main"
    assert restored.epoch.env_roots["root-b"]["status"] == "unavailable"


def test_agent_context_empty():
    ctx = AgentContext.empty("session-2")
    assert ctx.aggregate_id == "session-2"
    assert ctx.latest_sequence == 0
    assert ctx.messages == []
    assert ctx.epoch is None


def test_agent_context_apply_prompt_admitted():
    ctx = AgentContext.empty("session-1")
    event = Event(
        aggregate_id="session-1",
        sequence=1,
        type="prompt.admitted",
        payload={"message": {"role": "human", "content": "hello"}},
        created_at=datetime.now(UTC),
    )
    ctx.apply_event(event)
    assert ctx.latest_sequence == 1
    assert len(ctx.messages) == 1
    assert ctx.messages[0].role == "human"
    assert ctx.messages[0].content == "hello"


def test_agent_context_apply_llm_token():
    ctx = AgentContext.empty("session-1")
    event = Event(
        aggregate_id="session-1",
        sequence=2,
        type="llm.token",
        payload={"message": {"role": "ai", "content": "hi there"}},
        created_at=datetime.now(UTC),
    )
    ctx.apply_event(event)
    assert ctx.latest_sequence == 2
    assert len(ctx.messages) == 1
    assert ctx.messages[0].role == "ai"
    assert ctx.messages[0].content == "hi there"


def test_agent_context_apply_tool_result():
    ctx = AgentContext.empty("session-1")
    event = Event(
        aggregate_id="session-1",
        sequence=3,
        type="tool.result",
        payload={"tool_name": "read_file", "result": {"content": "file content"}},
        created_at=datetime.now(UTC),
    )
    ctx.apply_event(event)
    assert ctx.latest_sequence == 3
    assert len(ctx.messages) == 1
    assert ctx.messages[0].role == "tool"
    assert ctx.messages[0].content == "file content"


def test_agent_context_apply_epoch_started():
    ctx = AgentContext.empty("session-1")
    event = Event(
        aggregate_id="session-1",
        sequence=1,
        type="epoch.started",
        payload={
            "epoch_id": "epoch-1",
            "baseline_hash": "hash-1",
            "system_messages": ["You are xihe"],
            "sources": [{"key": "agents_md", "source_type": "agents_md", "content": "hi", "content_hash": "h1"}],
        },
        created_at=datetime.now(UTC),
    )
    ctx.apply_event(event)
    assert ctx.latest_sequence == 1
    assert ctx.epoch is not None
    assert ctx.epoch.epoch_id == "epoch-1"
    assert ctx.epoch.system_messages == ["You are xihe"]
    assert len(ctx.epoch.sources) == 1
    assert ctx.epoch.sources[0].key == "agents_md"


def test_agent_context_apply_legacy_session_forked_ignores_source_cursor():
    ctx = AgentContext.empty("session-2")
    event = Event(
        aggregate_id="session-2",
        sequence=1,
        type="session.forked",
        payload={
            "source_session_id": "session-1",
            "anchor_message_id": "message-5",
            "at_sequence": 5,
        },
        created_at=datetime.now(UTC),
    )
    ctx.apply_event(event)
    assert ctx.latest_sequence == 1
    assert ctx.metadata["forked_from"] == {
        "source_session_id": "session-1",
        "anchor_message_id": "message-5",
    }
    assert "at_sequence" not in ctx.metadata["forked_from"]


def test_agent_context_apply_fork_seed_restores_messages_and_summary():
    ctx = AgentContext.empty("session-2")
    ctx.runtime_state["tool_calls"] = [{"call_id": "parent-call"}]
    event = Event(
        aggregate_id="session-2",
        sequence=7,
        type="session.forked",
        payload={
            "source_session_id": "session-1",
            "anchor_message_id": "message-5",
            "at_sequence": 50,
            "summary_seed": {
                "messages": [
                    {"role": "human", "content": "earlier prompt"},
                    {"role": "tool", "content": "visible tool result"},
                    {"role": "ai", "content": "last answer"},
                ],
                "summary": "earlier history summary",
                "summaryHash": "sha256-seed",
                "contextEpoch": "child-epoch-1",
            },
        },
        created_at=datetime.now(UTC),
    )

    ctx.apply_event(event)

    assert ctx.latest_sequence == 7
    assert [(message.role, message.content) for message in ctx.messages] == [
        ("human", "earlier prompt"),
        ("tool", "visible tool result"),
        ("ai", "last answer"),
    ]
    assert ctx.epoch is not None
    assert ctx.epoch.epoch_id == "child-epoch-1"
    assert ctx.epoch.summary_hash == "sha256-seed"
    assert ctx.epoch.system_messages == [
        "Conversation summary of compacted history:",
        "earlier history summary",
    ]
    assert ctx.runtime_state == {}
    assert ctx.metadata["forked_from"] == {
        "source_session_id": "session-1",
        "anchor_message_id": "message-5",
    }


def test_agent_context_apply_uncompressed_fork_seed_has_messages_without_summary_baseline():
    ctx = AgentContext.empty("session-2")
    event = Event(
        aggregate_id="session-2",
        sequence=2,
        type="session.forked",
        payload={
            "source_session_id": "session-1",
            "anchor_message_id": "message-2",
            "summary_seed": {
                "messages": [{"role": "human", "content": "uncompressed history"}],
                "contextEpoch": "child-epoch-2",
            },
        },
        created_at=datetime.now(UTC),
    )

    ctx.apply_event(event)

    assert ctx.latest_sequence == 2
    assert len(ctx.messages) == 1
    assert ctx.messages[0].content == "uncompressed history"
    assert ctx.epoch is not None
    assert ctx.epoch.epoch_id == "child-epoch-2"
    assert ctx.epoch.summary_hash == ""
    assert ctx.epoch.system_messages == []


def test_agent_context_apply_compaction():
    ctx = AgentContext.empty("session-1")
    for i in range(12):
        ctx.messages.append(TextMessage(role="human", content=f"turn-{i}"))
    ctx.epoch = ContextEpoch(
        epoch_id="e1",
        baseline_hash="",
        system_messages=[],
        source_hash="keep-me",
        l1_rendered="<system-reminder>rules</system-reminder>",
    )
    event = Event(
        aggregate_id="session-1",
        sequence=10,
        type="compaction.applied",
        payload={"summary": "summary of conversation", "summaryHash": "h1"},
        created_at=datetime.now(UTC),
    )
    ctx.apply_event(event)
    # PLAN-0341 T1.4 (V4): summary is SUM-only — never injected into messages.
    assert all(m.role != "system" or "summary of conversation" not in m.content for m in ctx.messages)
    assert all(m.content != "summary of conversation" for m in ctx.messages)
    # Keep-recent tail is retained verbatim.
    assert any(m.content == "turn-11" for m in ctx.messages)
    assert not any(m.content == "turn-0" for m in ctx.messages)
    # PLAN-0340: L1 half survives compaction.
    assert ctx.epoch is not None
    assert ctx.epoch.source_hash == "keep-me"
    assert ctx.epoch.l1_rendered == "<system-reminder>rules</system-reminder>"
    assert ctx.epoch.summary_hash == "h1"
    assert any("summary of conversation" in s for s in ctx.epoch.system_messages)


def test_agent_context_apply_manual_compaction():
    """PLAN-0410 D7-B1=C: the branch-targeted manual type applies identically."""
    ctx = AgentContext.empty("session-1")
    for i in range(12):
        ctx.messages.append(TextMessage(role="human", content=f"turn-{i}"))
    event = Event(
        aggregate_id="session-1",
        sequence=11,
        type="compaction.manual_applied",
        payload={"summary": "manual summary", "summaryHash": "h2"},
        created_at=datetime.now(UTC),
    )
    ctx.apply_event(event)
    # Both compaction types truncate to the keep-recent tail (no double-write).
    assert len(ctx.messages) == 10
    assert ctx.messages[-1].content == "turn-11"
    assert not any(m.content == "turn-0" for m in ctx.messages)
    assert ctx.epoch is not None
    assert ctx.epoch.summary_hash == "h2"
    assert any("manual summary" in s for s in ctx.epoch.system_messages)


def test_agent_context_source_changed_replaces_l1_not_messages():
    ctx = AgentContext.empty("session-1")
    event = Event(
        aggregate_id="session-1",
        sequence=1,
        type="context.source_changed",
        payload={
            "status": "created",
            "source_hash": "h1",
            "rendered_text": "<system-reminder>rules-v1</system-reminder>",
            "sources": [
                {
                    "key": "AGENTS.md",
                    "source_type": "agents_md",
                    "content": "rules-v1",
                    "content_hash": "h1",
                }
            ],
        },
        created_at=datetime.now(UTC),
    )
    ctx.apply_event(event)
    assert len(ctx.messages) == 0
    assert ctx.epoch is not None
    assert ctx.epoch.source_hash == "h1"
    assert "rules-v1" in ctx.epoch.l1_rendered


def test_agent_context_from_events():
    events = [
        Event(
            aggregate_id="session-1",
            sequence=1,
            type="prompt.admitted",
            payload={"message": {"role": "human", "content": "hello"}},
            created_at=datetime.now(UTC),
        ),
        Event(
            aggregate_id="session-1",
            sequence=2,
            type="llm.token",
            payload={"message": {"role": "ai", "content": "hi"}},
            created_at=datetime.now(UTC),
        ),
    ]
    ctx = AgentContext.from_events("session-1", events)
    assert ctx.aggregate_id == "session-1"
    assert ctx.latest_sequence == 2
    assert len(ctx.messages) == 2
    assert ctx.messages[0].role == "human"
    assert ctx.messages[1].role == "ai"


# --- PLAN-0416 D2: "no epoch" must read the same on every recovery path ---

# CP's emptyContextSlots() emits exactly these seven keys for a branch that
# never established a baseline (ContextProjectionService.emptyContext).
_CP_PLACEHOLDER_EPOCH = {
    "epoch_id": "",
    "source_hash": "",
    "summary_hash": "",
    "system_messages": [],
    "l1_sources": [],
    "l1_rendered": "",
    "sources": [],
}

# The same absence, plus the keys a richer legacy snapshot carries as empty:
# none of them may count as content either.
_EXTENDED_EMPTY_EPOCH = {
    **_CP_PLACEHOLDER_EPOCH,
    "baseline_hash": "",
    "l1_status": "",
    "env_status": "",
    "env_branch": "",
    "env_head": "",
    "env_is_repository": False,
    "env_observed_at": "",
    "env_cwd": None,
    "env_platform": None,
    "env_shell": None,
}


def _snapshot_with_epoch(epoch):
    return {
        "aggregate_id": "session-1",
        "latest_sequence": 1,
        "messages": [{"role": "human", "content": "hello", "sequence": 1}],
        "epoch": epoch,
        "runtime_state": {},
    }


def test_from_snapshot_normalizes_placeholder_epoch_to_none():
    for placeholder in (_CP_PLACEHOLDER_EPOCH, _EXTENDED_EMPTY_EPOCH):
        ctx = AgentContext.from_snapshot(_snapshot_with_epoch(placeholder))

        assert ctx.epoch is None
        assert ctx.to_snapshot()["epoch"] is None


def test_from_snapshot_keeps_epoch_when_any_slot_carries_content():
    filled_shapes = [
        {"epoch_id": "epoch-1"},
        {"baseline_hash": "hash-1"},
        {"summary_hash": "summary-1"},
        {"system_messages": ["SUMMARY"]},
        {"l1_rendered": "rendered rules"},
        {"l1_status": "missing"},
        {"env_status": "ok"},
        {"env_branch": "main"},
        {"env_is_repository": True},
        {
            "sources": [
                {"key": "agents_md", "source_type": "agents_md", "content": "hi", "content_hash": "h1"}
            ]
        },
    ]
    for filled in filled_shapes:
        ctx = AgentContext.from_snapshot(_snapshot_with_epoch({**_CP_PLACEHOLDER_EPOCH, **filled}))
        assert ctx.epoch is not None, filled
        assert ctx.to_snapshot()["epoch"] is not None, filled


def test_from_snapshot_tolerates_non_dict_epoch():
    ctx = AgentContext.from_snapshot(_snapshot_with_epoch("unexpected"))

    assert ctx.epoch is None


def test_no_epoch_reads_the_same_on_replay_and_restore():
    """T2.4/V13: both recovery paths must report the same absent-epoch value."""
    replayed = AgentContext.empty("session-1")
    replayed.apply_event(
        Event(
            aggregate_id="session-1",
            sequence=1,
            type="prompt.admitted",
            payload={"message": {"role": "human", "content": "hello"}},
            created_at=datetime.now(UTC),
        )
    )
    restored = AgentContext.from_snapshot(_snapshot_with_epoch(_CP_PLACEHOLDER_EPOCH))

    replayed_epoch = replayed.to_snapshot()["epoch"]
    restored_epoch = restored.to_snapshot()["epoch"]
    assert replayed_epoch is None
    assert restored_epoch is None
    assert replayed.messages[0].content == restored.messages[0].content
