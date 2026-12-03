from __future__ import annotations

import json
from typing import Any

import pytest
from langchain_core.messages import ToolMessage

from xihe_agent.adapters.sse_adapter import LangGraphEventAdapter
from xihe_agent.agent_runner.tool_adapter import LCToolAdapter
from xihe_agent.interfaces.context import AgentContext
from xihe_agent.interfaces.tool import ToolSpec
from xihe_agent.interfaces.tool_entity_refs import (
    TOOL_RESULT_ENTITY_REFS_KEY,
    attach_entity_refs_to_text,
    normalize_entity_refs,
)

WORKSPACE = "11111111-1111-1111-1111-111111111111"
TASK = "22222222-2222-2222-2222-222222222222"
SESSION = "33333333-3333-3333-3333-333333333333"
RUN = "44444444-4444-4444-4444-444444444444"
DECISION = "55555555-5555-5555-5555-555555555555"
EVENT = "66666666-6666-6666-6666-666666666666"


def _task() -> dict[str, Any]:
    return {
        "taskId": TASK,
        "teamRootSessionId": SESSION,
        "taskNo": 12,
        "revision": 3,
        "subject": "Fix login",
        "description": "body",
        "status": "in_progress",
    }


def test_normalizes_real_team_task_envelope_and_keeps_numeric_refs() -> None:
    envelope = {
        "status": "ok",
        "task": _task(),
        TOOL_RESULT_ENTITY_REFS_KEY: [
            {"kind": "task", "id": TASK, "workspaceId": WORKSPACE, "label": "Fix login"}
        ],
        "refs": 4,
    }
    result = {
        "content": json.dumps(envelope, separators=(",", ":")),
        **envelope,
    }

    refs = normalize_entity_refs(
        result,
        tool_name="team_task_get",
        workspace_id=WORKSPACE,
    )
    rendered = attach_entity_refs_to_text(result["content"], refs)
    parsed = json.loads(rendered)

    assert refs == [
        {"kind": "task", "id": TASK, "workspaceId": WORKSPACE, "label": "Fix login"}
    ]
    assert parsed["refs"] == 4
    assert parsed[TOOL_RESULT_ENTITY_REFS_KEY] == refs
    assert parsed["task"]["taskId"] == TASK


def test_covers_decision_calendar_session_and_run_shapes() -> None:
    decision = {
        "id": DECISION,
        "workspaceId": WORKSPACE,
        "title": "Choose storage",
    }
    event = {
        "id": EVENT,
        "workspaceId": WORKSPACE,
        "title": "Planning",
    }
    spawn = {
        "sessionId": SESSION,
        "runId": RUN,
        "workspaceId": WORKSPACE,
    }

    assert normalize_entity_refs(decision, tool_name="decision_get") == [
        {"kind": "decision", "id": DECISION, "workspaceId": WORKSPACE, "label": "Choose storage"}
    ]
    assert normalize_entity_refs(event, tool_name="calendar_event_get") == [
        {"kind": "calendar", "id": EVENT, "workspaceId": WORKSPACE, "label": "Planning"}
    ]
    assert normalize_entity_refs(spawn, tool_name="spawn_agent") == [
        {"kind": "session", "id": SESSION, "workspaceId": WORKSPACE},
        {"kind": "run", "id": RUN, "workspaceId": WORKSPACE},
    ]


def test_unknown_or_unsafe_refs_degrade_to_text() -> None:
    raw = {
        TOOL_RESULT_ENTITY_REFS_KEY: [
            {"kind": "file", "id": "src/secret.ts"},
            {"kind": "decision", "id": "https://example.invalid"},
            {"kind": "run", "id": RUN, "label": "Bearer abcdefghijklmnop"},
        ],
        "text": "see src/secret.ts",
    }
    refs = normalize_entity_refs(
        raw,
        workspace_id=WORKSPACE,
    )

    assert refs == [{"kind": "run", "id": RUN, "workspaceId": WORKSPACE}]
    assert attach_entity_refs_to_text(raw, refs) is raw


class _FakeTeamTaskTool:
    spec = ToolSpec(
        name="team_task_get",
        description="test",
        input_schema={"type": "object", "properties": {"taskId": {"type": "string"}}},
    )

    async def execute(self, _input: dict[str, Any], _context: AgentContext) -> dict[str, Any]:
        envelope = {"status": "ok", "task": _task()}
        return {
            "content": json.dumps(envelope, separators=(",", ":")),
            **envelope,
        }


class _EventStore:
    def __init__(self) -> None:
        self.events: list[Any] = []

    async def append(self, event: Any) -> Any:
        self.events.append(event)
        return event


@pytest.mark.asyncio
async def test_tool_adapter_emits_entity_refs_and_json_body() -> None:
    context = AgentContext.empty("session")
    context.metadata["workspaceId"] = WORKSPACE
    store = _EventStore()
    adapter = LCToolAdapter(_FakeTeamTaskTool(), context, store)

    text, artifact = await adapter._arun(taskId=TASK)

    assert artifact is None
    assert WORKSPACE in text
    assert TASK in text
    event = next(item for item in store.events if item.type == "tool.result")
    assert event.payload[TOOL_RESULT_ENTITY_REFS_KEY] == [
        {"kind": "task", "id": TASK, "workspaceId": WORKSPACE, "label": "Fix login"}
    ]


def test_sse_projects_entity_refs_for_live_cards() -> None:
    body = json.dumps(
        {
            "sessionId": SESSION,
            "runId": RUN,
            "workspaceId": WORKSPACE,
        },
        separators=(",", ":"),
    )
    event = LangGraphEventAdapter(local_tool_names={"spawn_agent"}).translate(
        {
            "event": "on_tool_end",
            "name": "spawn_agent",
            "run_id": "tool-run",
            "data": {"output": ToolMessage(content=body, tool_call_id="provider-call")},
        }
    )

    assert event is not None
    assert event.data[TOOL_RESULT_ENTITY_REFS_KEY] == [
        {"kind": "session", "id": SESSION, "workspaceId": WORKSPACE},
        {"kind": "run", "id": RUN, "workspaceId": WORKSPACE},
    ]
