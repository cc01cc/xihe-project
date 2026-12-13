"""Runtime checkpoint tuple round trips, lineage attach and bounded list pages."""

from __future__ import annotations

import base64
from typing import Annotated, TypedDict
from uuid import uuid4

import pytest
from _checkpoint_saver_fixtures import _saver
from langchain_core.messages import AIMessage, BaseMessage, HumanMessage, ToolMessage
from langgraph.checkpoint.base import empty_checkpoint
from langgraph.graph import END, START, StateGraph
from langgraph.graph.message import add_messages

from xihe_agent.interfaces.tool import (
    ACQUIRE_CREDENTIAL_TOOL_NAME,
    CHECKPOINT_SAFE_OUTPUT_PREFIX,
    CHECKPOINT_SAFE_OUTPUT_SCHEMA_KEY,
    CHECKPOINT_SAFE_OUTPUT_SUFFIX,
    CHECKPOINT_SAFE_PROBE_SCHEMA_VERSION,
    CHECKPOINT_SAFE_PROBE_TOOL_NAME,
    CREDENTIAL_DELIVERED_PLACEHOLDER,
    CREDENTIAL_HANDOFF_REQUIRED_KEY,
)


def test_runtime_pregel_v4_checkpoint_without_pending_sends_round_trips(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    saver = _saver()
    stored_rows: list[dict] = []

    def to_row(body: dict) -> dict:
        return {
            "threadId": saver.thread_id,
            "checkpointNs": body["checkpointNs"],
            "checkpointId": body["checkpointId"],
            "parentCheckpointId": body["parentCheckpointId"],
            "lineageId": saver.lineage_id,
            "sourceRunId": saver.trace_metadata["sourceRunId"],
            "sessionId": saver._owner["sessionId"],
            "branchId": saver.trace_metadata["branchId"],
            "userId": saver._owner["userId"],
            "workspaceId": saver._owner["workspaceId"],
            "schemaVersion": saver.schema_version,
            "createdAt": "2026-10-14T00:00:00Z",
            "producerVersion": saver.trace_metadata["producerVersion"],
            "payloadType": body["payloadType"],
            "payloadBase64": body["payloadBase64"],
            "metadata": body["metadata"],
            "pendingWrites": [],
        }

    def request(method: str, path: str, *, json=None, params=None, allow_not_found=False):
        if method == "GET":
            return stored_rows[-1:] if stored_rows else []
        if method == "PUT":
            stored_rows.append(to_row(json))
        return None

    monkeypatch.setattr(saver, "_request_sync", request)

    class AgentState(TypedDict):
        messages: Annotated[list[BaseMessage], add_messages]

    def model_node(state: AgentState) -> dict:
        return {"messages": [AIMessage(content=f"observed {len(state['messages'])} messages")]}

    builder = StateGraph(AgentState)
    builder.add_node("model", model_node)
    builder.add_edge(START, "model")
    builder.add_edge("model", END)
    graph = builder.compile(checkpointer=saver)
    result = graph.invoke(
        {"messages": [HumanMessage(content="runtime checkpoint input", id="runtime-human")]},
        config={"configurable": {"thread_id": saver.thread_id, "checkpoint_ns": ""}},
    )

    assert result["messages"][-1].content == "observed 1 messages"
    assert len(stored_rows) >= 2
    assert all(
        "pending_sends"
        not in saver.serde.loads_typed(
            (
                row["payloadType"],
                base64.b64decode(row["payloadBase64"], validate=True),
            )
        )
        for row in stored_rows
    )
    restored = saver._tuple(stored_rows[-1])
    assert restored.checkpoint["v"] == 4
    assert "pending_sends" not in restored.checkpoint
    restored_message_ids = [
        (type(message).__name__, message.id) for message in restored.checkpoint["channel_values"].get("messages", [])
    ]
    assert any(message_id == "runtime-human" for _, message_id in restored_message_ids)


def test_attach_accepts_existing_lineage_and_uses_cp_provenance() -> None:
    saver = _saver()
    producer_version = "0.9.1"
    source_run_id = str(uuid4())
    result = {
        "lineageId": str(uuid4()),
        "threadId": str(uuid4()),
        "sessionId": saver._owner["sessionId"],
        "sourceRunId": source_run_id,
        "branchId": str(uuid4()),
        "userId": saver._owner["userId"],
        "workspaceId": saver._owner["workspaceId"],
        "schemaVersion": 1,
        "createdAt": "2026-10-14T00:00:00Z",
        "producerVersion": producer_version,
    }

    saver._accept_lineage(
        result,
        expected_thread_id=result["threadId"],
        expected_source_run_id=source_run_id,
        expected_probe_id=None,
        check_source_run_id=True,
        check_producer_version=False,
    )

    assert saver.thread_id == result["threadId"]
    assert saver.lineage_id == result["lineageId"]
    assert saver.trace_metadata["sourceRunId"] == result["sourceRunId"]
    assert saver.trace_metadata["producerVersion"] == producer_version
    with pytest.raises(RuntimeError, match="lineage scope mismatch"):
        saver._accept_lineage(
            result,
            expected_thread_id=result["threadId"],
            expected_source_run_id=str(uuid4()),
            expected_probe_id=None,
            check_source_run_id=True,
            check_producer_version=False,
        )


def test_list_without_limit_yields_bounded_pages_in_latest_first_order(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    saver = _saver()
    first_page = [{"checkpointId": f"{index:032x}"} for index in (3, 2)]
    second_page = [{"checkpointId": f"{1:032x}"}]
    calls: list[dict] = []

    def request(method: str, path: str, *, json=None, params=None, allow_not_found=False):
        calls.append(dict(method=method, path=path, params=params))
        return first_page if len(calls) == 1 else second_page[:1]

    monkeypatch.setattr(saver, "_request_sync", request)
    monkeypatch.setattr(saver, "_tuple", lambda row: row["checkpointId"])
    config = {"configurable": {"thread_id": saver.thread_id, "checkpoint_ns": ""}}
    rows = list(saver.list(config))

    assert rows == [row["checkpointId"] for row in first_page + second_page]
    assert len(calls) == 2
    assert calls[0]["params"]["limit"] == 2
    assert calls[1]["params"]["limit"] == 2
    assert calls[1]["params"]["beforeCheckpointId"] == first_page[-1]["checkpointId"]


def test_list_explicit_limit_stops_at_requested_count_across_bounded_pages(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    saver = _saver()
    first_page = [{"checkpointId": f"{index:032x}"} for index in (5, 4)]
    second_page = [{"checkpointId": f"{index:032x}"} for index in (3, 2)]
    calls: list[dict] = []

    def request(method: str, path: str, *, json=None, params=None, allow_not_found=False):
        calls.append(dict(method=method, path=path, params=params))
        return first_page if len(calls) == 1 else second_page[:1]

    monkeypatch.setattr(saver, "_request_sync", request)
    monkeypatch.setattr(saver, "_tuple", lambda row: row["checkpointId"])
    config = {"configurable": {"thread_id": saver.thread_id, "checkpoint_ns": ""}}
    rows = list(saver.list(config, limit=3))

    assert rows == [f"{value:032x}" for value in (5, 4, 3)]
    assert [call["params"]["limit"] for call in calls] == [2, 1]
    assert calls[1]["params"]["beforeCheckpointId"] == first_page[-1]["checkpointId"]


@pytest.mark.asyncio
async def test_async_list_fetches_one_bounded_page(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    saver = _saver()
    first_page = [{"checkpointId": f"{index:032x}"} for index in (2, 1)]
    second_page = [{"checkpointId": "0" * 32}]
    calls: list[dict] = []

    async def request(method: str, path: str, *, json=None, params=None, allow_not_found=False):
        calls.append(dict(method=method, path=path, params=params))
        return first_page if len(calls) == 1 else second_page

    monkeypatch.setattr(saver, "_arequest", request)
    rows = await saver._list_async(checkpoint_ns="")

    assert len(rows) == 2
    assert len(calls) == 1
    assert calls[0]["params"]["limit"] == 2


def test_checkpoint_tuple_round_trip_uses_langgraph_typed_serializer() -> None:
    saver = _saver()
    checkpoint = empty_checkpoint()
    checkpoint["id"] = "checkpoint-1"
    checkpoint["channel_values"] = {"messages": [HumanMessage(content="synthetic", id="human-1")]}
    payload_type, payload = saver.serde.dumps_typed(checkpoint)
    pending_message = ToolMessage(
        content=CHECKPOINT_SAFE_OUTPUT_PREFIX + '{"status":"ok"}' + CHECKPOINT_SAFE_OUTPUT_SUFFIX,
        tool_call_id="probe-call",
        name=CHECKPOINT_SAFE_PROBE_TOOL_NAME,
        additional_kwargs={CHECKPOINT_SAFE_OUTPUT_SCHEMA_KEY: CHECKPOINT_SAFE_PROBE_SCHEMA_VERSION},
        status="success",
    )
    write_type, write_payload = saver.serde.dumps_typed(pending_message)

    restored = saver._tuple(
        {
            "threadId": saver.thread_id,
            "checkpointNs": "",
            "checkpointId": "checkpoint-1",
            "parentCheckpointId": None,
            "lineageId": saver.lineage_id,
            "sourceRunId": None,
            "sessionId": saver._owner["sessionId"],
            "branchId": saver.trace_metadata["branchId"],
            "userId": saver._owner["userId"],
            "workspaceId": saver._owner["workspaceId"],
            "schemaVersion": 1,
            "createdAt": "2026-10-14T00:00:01Z",
            "producerVersion": saver.trace_metadata["producerVersion"],
            "payloadType": payload_type,
            "payloadBase64": base64.b64encode(payload).decode("ascii"),
            "metadata": {
                "source": "input",
                "step": 0,
                "writes": {"x": "omitted"},
                "lineageId": "untrusted-agent-value",
                "branchId": "untrusted-agent-value",
            },
            "pendingWrites": [
                {
                    "taskId": "task-1",
                    "channel": "messages",
                    "payloadType": write_type,
                    "payloadBase64": base64.b64encode(write_payload).decode("ascii"),
                    "writeIndex": 0,
                }
            ],
        }
    )

    assert restored.checkpoint["channel_values"] == {"messages": [HumanMessage(content="synthetic", id="human-1")]}
    assert restored.metadata == {
        "source": "input",
        "step": 0,
        "lineageId": saver.lineage_id,
        "sourceRunId": None,
        "checkpointId": "checkpoint-1",
        "sessionId": saver._owner["sessionId"],
        "branchId": saver.trace_metadata["branchId"],
        "userId": saver._owner["userId"],
        "workspaceId": saver._owner["workspaceId"],
        "stateSchemaVersion": saver.schema_version,
        "createdAt": "2026-10-14T00:00:01Z",
        "producerVersion": saver.trace_metadata["producerVersion"],
    }
    assert restored.pending_writes == [("task-1", "messages", pending_message)]


def test_checkpoint_tuple_revalidates_schema_and_reprojects_credential_state() -> None:
    saver = _saver()
    canary = "restore-credential-canary"
    message = ToolMessage(
        content=CREDENTIAL_DELIVERED_PLACEHOLDER,
        tool_call_id="current-call",
        name=ACQUIRE_CREDENTIAL_TOOL_NAME,
        additional_kwargs={CREDENTIAL_HANDOFF_REQUIRED_KEY: True},
        response_metadata={"secret": canary},
        artifact={"secret": canary},
        id="credential-message",
    )
    checkpoint = empty_checkpoint()
    checkpoint["id"] = "checkpoint-restore"
    checkpoint["channel_values"] = {
        "messages": [
            AIMessage(
                content="",
                tool_calls=[{"name": ACQUIRE_CREDENTIAL_TOOL_NAME, "args": {}, "id": "current-call"}],
                id="credential-call",
            ),
            message,
        ]
    }
    payload_type, payload = saver.serde.dumps_typed(checkpoint)
    row = {
        "threadId": saver.thread_id,
        "checkpointNs": "",
        "checkpointId": "checkpoint-restore",
        "parentCheckpointId": None,
        "lineageId": saver.lineage_id,
        "sourceRunId": None,
        "sessionId": saver._owner["sessionId"],
        "branchId": saver.trace_metadata["branchId"],
        "userId": saver._owner["userId"],
        "workspaceId": saver._owner["workspaceId"],
        "schemaVersion": 1,
        "createdAt": "2026-10-14T00:00:02Z",
        "producerVersion": saver.trace_metadata["producerVersion"],
        "payloadType": payload_type,
        "payloadBase64": base64.b64encode(payload).decode("ascii"),
        "metadata": {},
        "pendingWrites": [],
    }

    restored = saver._tuple(row)
    restored_message = restored.checkpoint["channel_values"]["messages"][1]
    assert restored_message.content == CREDENTIAL_DELIVERED_PLACEHOLDER
    assert restored_message.tool_call_id == "current-call"
    assert restored_message.additional_kwargs == {CREDENTIAL_HANDOFF_REQUIRED_KEY: True}
    assert restored_message.response_metadata == {}
    assert restored_message.artifact is None
    assert canary not in repr(restored)

    for invalid_version in (2, True):
        invalid_row = {**row, "schemaVersion": invalid_version}
        with pytest.raises(RuntimeError, match="lineage metadata mismatch"):
            saver._tuple(invalid_row)


def test_checkpoint_tuple_rejects_unsafe_state_and_pending_write_on_restore() -> None:
    saver = _saver()
    checkpoint = empty_checkpoint()
    checkpoint["id"] = "checkpoint-unsafe"
    checkpoint["channel_values"] = {
        "messages": [HumanMessage(content="safe")],
        "debug": "not allowed",
    }
    payload_type, payload = saver.serde.dumps_typed(checkpoint)
    write_type, write_payload = saver.serde.dumps_typed("unsafe pending")
    row = {
        "threadId": saver.thread_id,
        "checkpointNs": "",
        "checkpointId": "checkpoint-unsafe",
        "parentCheckpointId": None,
        "lineageId": saver.lineage_id,
        "sourceRunId": None,
        "sessionId": saver._owner["sessionId"],
        "branchId": saver.trace_metadata["branchId"],
        "userId": saver._owner["userId"],
        "workspaceId": saver._owner["workspaceId"],
        "schemaVersion": 1,
        "createdAt": "2026-10-14T00:00:03Z",
        "producerVersion": saver.trace_metadata["producerVersion"],
        "payloadType": payload_type,
        "payloadBase64": base64.b64encode(payload).decode("ascii"),
        "metadata": {},
        "pendingWrites": [],
    }
    with pytest.raises(RuntimeError, match="unsupported channel"):
        saver._tuple(row)

    safe = empty_checkpoint()
    safe["id"] = "checkpoint-unsafe"
    safe["channel_values"] = {"messages": [HumanMessage(content="safe")]}
    safe_type, safe_payload = saver.serde.dumps_typed(safe)
    row["payloadType"] = safe_type
    row["payloadBase64"] = base64.b64encode(safe_payload).decode("ascii")
    row["pendingWrites"] = [
        {
            "taskId": "task-1",
            "channel": "unsafe",
            "payloadType": write_type,
            "payloadBase64": base64.b64encode(write_payload).decode("ascii"),
            "writeIndex": 0,
        }
    ]
    with pytest.raises(RuntimeError, match="no checkpoint-safe projection"):
        saver._tuple(row)


def test_config_rejects_a_thread_outside_the_bound_lineage() -> None:
    saver = _saver()
    with pytest.raises(RuntimeError, match="thread scope mismatch"):
        saver._config_parts({"configurable": {"thread_id": str(uuid4())}})
