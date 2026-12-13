"""Checkpoint serialization safety: safe tool state, schema projection and channel policy."""

from __future__ import annotations

import base64
from types import SimpleNamespace
from typing import Annotated, TypedDict
from uuid import uuid4

import pytest
from _checkpoint_saver_fixtures import _run_immediate, _saver
from langchain_core.language_models.fake_chat_models import FakeMessagesListChatModel
from langchain_core.messages import AIMessage, BaseMessage, HumanMessage, ToolMessage
from langgraph.checkpoint.base import empty_checkpoint
from langgraph.graph import END, START, StateGraph
from langgraph.graph.message import add_messages

from xihe_agent.agent_runner.checkpoint_saver import CpAgentCheckpointSaver
from xihe_agent.interfaces.tool import (
    ACQUIRE_CREDENTIAL_TOOL_NAME,
    CHECKPOINT_SAFE_OUTPUT_PREFIX,
    CHECKPOINT_SAFE_OUTPUT_SCHEMA_KEY,
    CHECKPOINT_SAFE_OUTPUT_SUFFIX,
    CHECKPOINT_SAFE_PROBE_SCHEMA_VERSION,
    CHECKPOINT_SAFE_PROBE_TOOL_NAME,
    CREDENTIAL_DELIVERED_PLACEHOLDER,
    CREDENTIAL_HANDOFF_REQUIRED_KEY,
    CheckpointSafeToolSchema,
    ToolSpec,
)


def test_metadata_only_keeps_checkpoint_safe_langgraph_fields() -> None:
    assert CpAgentCheckpointSaver._safe_metadata(
        {
            "source": "fork",
            "step": 4,
            "eventSequence": 18,
            "writes": {"messages": "sensitive body"},
            "secretCanary": "must-not-persist",
        }
    ) == {"source": "fork", "step": 4, "eventSequence": 18}
    assert CpAgentCheckpointSaver._safe_metadata({"source": "unknown", "step": True}) == {}


def test_source_run_checkpoint_carries_exact_event_store_cursor(monkeypatch: pytest.MonkeyPatch) -> None:
    saver = _saver()
    saver._source_run_id = str(uuid4())
    saver._event_sequence_provider = lambda: 37
    checkpoint = empty_checkpoint()
    checkpoint["id"] = "checkpoint-cursor"
    checkpoint["channel_values"] = {"messages": [HumanMessage(content="safe input", id="human-cursor")]}
    captured: list[dict] = []
    monkeypatch.setattr(saver, "_request_sync", lambda method, path, *, json=None, **kwargs: captured.append(json))

    saver.put(
        {"configurable": {"thread_id": saver.thread_id, "checkpoint_ns": ""}},
        checkpoint,
        {"source": "input", "step": 0, "eventSequence": 12},
        {},
    )

    assert captured[0]["metadata"] == {"source": "input", "step": 0, "eventSequence": 37}


def test_source_run_checkpoint_fails_closed_without_event_cursor(monkeypatch: pytest.MonkeyPatch) -> None:
    saver = _saver()
    saver._source_run_id = str(uuid4())
    checkpoint = empty_checkpoint()
    checkpoint["id"] = "checkpoint-no-cursor"
    checkpoint["channel_values"] = {"messages": [HumanMessage(content="safe input")]}
    requests: list[dict] = []
    monkeypatch.setattr(saver, "_request_sync", lambda method, path, *, json=None, **kwargs: requests.append(json))

    with pytest.raises(RuntimeError, match="requires an EventStore cursor"):
        saver.put(
            {"configurable": {"thread_id": saver.thread_id, "checkpoint_ns": ""}},
            checkpoint,
            {"source": "input", "step": 0},
            {},
        )
    assert requests == []


def test_continuation_preflight_accepts_completed_safe_tool_message_in_pending_writes(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    saver = _saver()
    call_id = "origin-call-id-not-a-uuid"
    assistant = AIMessage(
        content="",
        tool_calls=[{"name": CHECKPOINT_SAFE_PROBE_TOOL_NAME, "args": {}, "id": call_id, "type": "tool_call"}],
    )
    result = ToolMessage(
        content=(CHECKPOINT_SAFE_OUTPUT_PREFIX + '{"status":"ok"}' + CHECKPOINT_SAFE_OUTPUT_SUFFIX),
        tool_call_id=call_id,
        name=CHECKPOINT_SAFE_PROBE_TOOL_NAME,
        additional_kwargs={CHECKPOINT_SAFE_OUTPUT_SCHEMA_KEY: CHECKPOINT_SAFE_PROBE_SCHEMA_VERSION},
    )
    loaded = SimpleNamespace(
        checkpoint={"id": "checkpoint-safe", "channel_values": {"messages": [assistant]}},
        pending_writes=[("task-1", "messages", result)],
    )

    async def get_tuple(config):
        return loaded

    monkeypatch.setattr(saver, "aget_tuple", get_tuple)
    _run_immediate(
        saver.preflight_completed_tool_calls(
            checkpoint_id="checkpoint-safe",
            completed_tool_call_ids=[call_id],
        )
    )


def test_continuation_preflight_rejects_missing_safe_result_and_unavailable_credential(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    saver = _saver()
    call_id = "origin-call-id"
    assistant = AIMessage(
        content="",
        tool_calls=[{"name": CHECKPOINT_SAFE_PROBE_TOOL_NAME, "args": {}, "id": call_id, "type": "tool_call"}],
    )
    loaded = SimpleNamespace(
        checkpoint={"id": "checkpoint-safe", "channel_values": {"messages": [assistant]}},
        pending_writes=[],
    )

    async def get_tuple(config):
        return loaded

    monkeypatch.setattr(saver, "aget_tuple", get_tuple)
    with pytest.raises(RuntimeError, match="no matching safe checkpoint result"):
        _run_immediate(
            saver.preflight_completed_tool_calls(
                checkpoint_id="checkpoint-safe",
                completed_tool_call_ids=[call_id],
            )
        )

    credential = ToolMessage(
        content=CREDENTIAL_DELIVERED_PLACEHOLDER,
        tool_call_id="credential-origin-call",
        name=ACQUIRE_CREDENTIAL_TOOL_NAME,
        additional_kwargs={CREDENTIAL_HANDOFF_REQUIRED_KEY: True},
    )
    loaded.checkpoint["channel_values"]["messages"].append(credential)
    with pytest.raises(RuntimeError, match="credential handoff is unavailable"):
        _run_immediate(
            saver.preflight_completed_tool_calls(
                checkpoint_id="checkpoint-safe",
                completed_tool_call_ids=[],
            )
        )


def test_acquire_credential_canary_is_redacted_before_checkpoint_serialization(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    saver = _saver()
    canary = "credential-canary-0510-do-not-persist"
    secret_message = ToolMessage(
        content=canary,
        tool_call_id="credential-call",
        name=ACQUIRE_CREDENTIAL_TOOL_NAME,
        additional_kwargs={"credentialValue": canary},
        response_metadata={"credentialValue": canary},
        artifact={"secret": canary},
        id="credential-message-1",
    )
    assistant_message = AIMessage(
        content="Synthetic assistant content",
        additional_kwargs={"providerResponse": canary},
        response_metadata={"headers": {"authorization": canary}, "rawResponse": canary},
        id="assistant-message-1",
    )
    checkpoint = empty_checkpoint()
    checkpoint["id"] = "checkpoint-secret"
    checkpoint["channel_values"] = {"messages": [assistant_message, secret_message]}
    captured: list[dict] = []

    def capture(method: str, path: str, *, json=None, params=None, allow_not_found=False):
        captured.append(json)
        return None

    monkeypatch.setattr(saver, "_request_sync", capture)
    saver.put(
        {"configurable": {"thread_id": saver.thread_id, "checkpoint_ns": ""}},
        checkpoint,
        {"source": "loop", "step": 1},
        {},
    )

    body = captured[0]
    payload = base64.b64decode(body["payloadBase64"], validate=True)
    persisted = saver.serde.loads_typed((body["payloadType"], payload))
    persisted_assistant = persisted["channel_values"]["messages"][0]
    persisted_message = persisted["channel_values"]["messages"][1]
    assert canary.encode() not in payload
    assert persisted_assistant.content == assistant_message.content
    assert persisted_assistant.id == assistant_message.id
    assert persisted_assistant.additional_kwargs == {}
    assert persisted_assistant.response_metadata == {}
    assert persisted_message.content == CREDENTIAL_DELIVERED_PLACEHOLDER
    assert persisted_message.id == secret_message.id
    assert persisted_message.additional_kwargs == {}
    assert persisted_message.response_metadata == {}
    assert persisted_message.artifact is None
    assert checkpoint["channel_values"]["messages"][0].additional_kwargs["providerResponse"] == canary

    saver.put_writes(
        saver._checkpoint_config(saver.thread_id, "", "checkpoint-secret"),
        [("messages", secret_message)],
        task_id="credential-task",
    )
    write_body = captured[1]
    write_payload = base64.b64decode(write_body["writes"][0]["payloadBase64"], validate=True)
    persisted_write = saver.serde.loads_typed((write_body["writes"][0]["payloadType"], write_payload))
    assert canary.encode() not in write_payload
    assert isinstance(persisted_write, ToolMessage)
    assert persisted_write.content == CREDENTIAL_DELIVERED_PLACEHOLDER
    assert persisted_write.id == secret_message.id
    assert persisted_write.additional_kwargs == {}
    assert persisted_write.response_metadata == {}
    assert persisted_write.artifact is None
    assert secret_message.content == canary
    assert assistant_message.additional_kwargs["providerResponse"] == canary


def test_unknown_or_out_of_schema_tool_outputs_fail_closed_before_storage() -> None:
    saver = _saver()
    unknown = ToolMessage(content="possibly sensitive output", tool_call_id="call-1", name="read_file")
    with pytest.raises(RuntimeError, match="no checkpoint-safe schema"):
        saver._value_for_storage(unknown)

    out_of_schema = ToolMessage(
        content=(
            CHECKPOINT_SAFE_OUTPUT_PREFIX
            + '{"status":"ok","secret":"must-not-persist"}'
            + CHECKPOINT_SAFE_OUTPUT_SUFFIX
        ),
        tool_call_id="call-2",
        name=CHECKPOINT_SAFE_PROBE_TOOL_NAME,
        additional_kwargs={CHECKPOINT_SAFE_OUTPUT_SCHEMA_KEY: CHECKPOINT_SAFE_PROBE_SCHEMA_VERSION},
    )
    with pytest.raises(RuntimeError, match="does not match its checkpoint-safe schema"):
        saver._value_for_storage(out_of_schema)

    argument_canary = "provider-tool-argument-canary"
    unsafe_tool_call = AIMessage(
        content="",
        tool_calls=[
            {
                "name": CHECKPOINT_SAFE_PROBE_TOOL_NAME,
                "args": {"secret": argument_canary},
                "id": "call-3",
                "type": "tool_call",
            }
        ],
    )
    with pytest.raises(RuntimeError, match="do not match their checkpoint-safe schema"):
        saver._value_for_storage(unsafe_tool_call)


def test_unsafe_tool_state_keeps_current_langgraph_run_in_memory_and_stales_checkpoint(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    saver = _saver()
    source_run_id = str(uuid4())
    saver._source_run_id = source_run_id
    saver._trace_metadata["sourceRunId"] = source_run_id
    event_cursor = [1]
    saver._event_sequence_provider = lambda: event_cursor[0]
    stored_rows: list[dict] = []
    persisted_writes: list[dict] = []

    def to_row(body: dict) -> dict:
        return {
            "threadId": saver.thread_id,
            "checkpointNs": body["checkpointNs"],
            "checkpointId": body["checkpointId"],
            "parentCheckpointId": body["parentCheckpointId"],
            "lineageId": saver.lineage_id,
            "sourceRunId": source_run_id,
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
            if stored_rows and path.endswith("/checkpoints"):
                return stored_rows[-1:]
            return stored_rows[-1] if stored_rows else None
        if method == "PUT":
            stored_rows.append(to_row(json))
        elif method == "POST":
            persisted_writes.append(json)
        return None

    monkeypatch.setattr(saver, "_request_sync", request)
    initial = empty_checkpoint()
    initial["id"] = uuid4().hex
    initial["channel_values"] = {"messages": [HumanMessage(content="prior safe state")]}
    saver.put(
        {"configurable": {"thread_id": saver.thread_id, "checkpoint_ns": ""}},
        initial,
        {"source": "input", "step": 0},
        {},
    )

    canary = "unsafe-tool-current-run-canary"
    observed_by_model: list[str] = []
    model = FakeMessagesListChatModel(responses=[AIMessage(content="I received the tool result")])

    class AgentState(TypedDict):
        messages: Annotated[list[BaseMessage], add_messages]

    def unsafe_tool_node(_state: AgentState) -> dict:
        # Represents the durable tool.result append that precedes returning
        # its in-memory ToolMessage to LangGraph.
        event_cursor[0] = 2
        return {
            "messages": [
                ToolMessage(
                    content=canary,
                    tool_call_id="originating-call-unsafe",
                    name="unregistered_tool",
                    id="unsafe-tool-result",
                )
            ]
        }

    def following_model_node(state: AgentState) -> dict:
        observed_by_model.append(state["messages"][-1].content)
        return {"messages": [model.invoke(state["messages"])]}

    builder = StateGraph(AgentState)
    builder.add_node("tools", unsafe_tool_node)
    builder.add_node("model", following_model_node)
    builder.add_edge(START, "tools")
    builder.add_edge("tools", "model")
    builder.add_edge("model", END)
    graph = builder.compile(checkpointer=saver)
    result = graph.invoke(
        {
            "messages": [
                AIMessage(
                    content="",
                    tool_calls=[
                        {
                            "name": "unregistered_tool",
                            "args": {},
                            "id": "originating-call-unsafe",
                            "type": "tool_call",
                        }
                    ],
                )
            ]
        },
        config={"configurable": {"thread_id": saver.thread_id, "checkpoint_ns": ""}},
    )

    assert observed_by_model == [canary]
    assert result["messages"][-1].content == "I received the tool result"
    assert len(stored_rows) == 1
    assert persisted_writes == []
    assert stored_rows[0]["metadata"]["eventSequence"] == 1
    assert stored_rows[0]["metadata"]["eventSequence"] != event_cursor[0]
    persisted_payload = base64.b64decode(stored_rows[0]["payloadBase64"], validate=True)
    assert canary.encode() not in persisted_payload
    assert not any(canary.encode() in repr(item).encode() for item in persisted_writes)


def test_async_unsafe_checkpoint_latches_out_all_later_writes(monkeypatch: pytest.MonkeyPatch) -> None:
    saver = _saver()
    requests: list[str] = []

    async def request(method: str, path: str, **kwargs):
        requests.append(method)
        return None

    monkeypatch.setattr(saver, "_arequest", request)
    checkpoint = empty_checkpoint()
    checkpoint["id"] = "checkpoint-unsafe-async"
    checkpoint["channel_values"] = {
        "messages": [
            ToolMessage(
                content="raw unregistered output",
                tool_call_id="origin-call",
                name="unregistered_tool",
            )
        ]
    }
    config = {"configurable": {"thread_id": saver.thread_id, "checkpoint_ns": ""}}

    resumed_config = _run_immediate(saver.aput(config, checkpoint, {"source": "loop", "step": 1}, {}))
    assert resumed_config["configurable"]["checkpoint_id"] == checkpoint["id"]
    _run_immediate(
        saver.aput_writes(
            {**config, "configurable": {**config["configurable"], "checkpoint_id": checkpoint["id"]}},
            [("messages", HumanMessage(content="later safe write"))],
            task_id="later-task",
        )
    )
    assert requests == []


def test_versioned_tool_spec_schema_projects_only_declared_input_and_output_fields() -> None:
    schema = CheckpointSafeToolSchema(
        version="xihe.read-summary.v1",
        input_schema={
            "type": "object",
            "properties": {"path": {"type": "string", "maxLength": 128}},
            "required": ["path"],
            "additionalProperties": False,
        },
        output_schema={
            "type": "object",
            "properties": {
                "status": {"type": "string", "enum": ["ok"], "maxLength": 8},
                "summary": {"type": "string", "maxLength": 256},
            },
            "required": ["status", "summary"],
            "additionalProperties": False,
        },
    )
    spec = ToolSpec("read_summary", "read a bounded summary", {}, checkpoint_safe_schema=schema)
    saver = _saver(tool_specs=(spec,))
    assistant = AIMessage(
        content="",
        tool_calls=[
            {
                "name": "read_summary",
                "args": {"path": "README.md"},
                "id": "safe-call-1",
                "type": "tool_call",
            }
        ],
    )
    projected_call = saver._value_for_storage(assistant).tool_calls[0]
    assert projected_call["args"] == {"path": "README.md"}

    safe_output = ToolMessage(
        content=(
            CHECKPOINT_SAFE_OUTPUT_PREFIX + '{ "summary" : "bounded", "status" : "ok" }' + CHECKPOINT_SAFE_OUTPUT_SUFFIX
        ),
        tool_call_id="safe-call-1",
        name="read_summary",
        additional_kwargs={CHECKPOINT_SAFE_OUTPUT_SCHEMA_KEY: schema.version},
        status="success",
    )
    projected_output = saver._value_for_storage(safe_output)
    assert projected_output.content == (
        CHECKPOINT_SAFE_OUTPUT_PREFIX + '{"status":"ok","summary":"bounded"}' + CHECKPOINT_SAFE_OUTPUT_SUFFIX
    )
    assert projected_output.additional_kwargs == {CHECKPOINT_SAFE_OUTPUT_SCHEMA_KEY: schema.version}

    unsafe_call = assistant.model_copy(deep=True)
    unsafe_call.tool_calls[0]["args"] = {"path": "README.md", "secret": "must-not-persist"}
    with pytest.raises(RuntimeError, match="do not match their checkpoint-safe schema"):
        saver._value_for_storage(unsafe_call)
    unsafe_output = safe_output.model_copy(
        update={
            "content": CHECKPOINT_SAFE_OUTPUT_PREFIX
            + '{"status":"ok","secret":"hidden"}'
            + CHECKPOINT_SAFE_OUTPUT_SUFFIX
        }
    )
    with pytest.raises(RuntimeError, match="does not match its checkpoint-safe schema"):
        saver._value_for_storage(unsafe_output)
    with pytest.raises(ValueError, match="sensitive field name"):
        CheckpointSafeToolSchema(
            version="xihe.bad-tool.v1",
            input_schema={"type": "object", "properties": {}, "required": [], "additionalProperties": False},
            output_schema={
                "type": "object",
                "properties": {"accessToken": {"type": "string"}},
                "required": ["accessToken"],
                "additionalProperties": False,
            },
        )


def test_checkpoint_safe_tool_output_rejects_duplicate_json_keys_with_canary() -> None:
    saver = _saver()
    canary = "duplicate-checkpoint-json-canary"
    message = ToolMessage(
        content=(
            CHECKPOINT_SAFE_OUTPUT_PREFIX + f'{{"status":"{canary}","status":"ok"}}' + CHECKPOINT_SAFE_OUTPUT_SUFFIX
        ),
        tool_call_id="duplicate-call",
        name=CHECKPOINT_SAFE_PROBE_TOOL_NAME,
        additional_kwargs={CHECKPOINT_SAFE_OUTPUT_SCHEMA_KEY: CHECKPOINT_SAFE_PROBE_SCHEMA_VERSION},
        status="success",
    )

    with pytest.raises(RuntimeError, match="does not match its checkpoint-safe schema") as error:
        saver._value_for_storage(message)

    assert canary not in str(error.value)


def test_checkpoint_tuple_rejects_duplicate_json_keys_in_restored_safe_tool_output() -> None:
    saver = _saver()
    canary = "duplicate-restored-json-canary"
    message = ToolMessage(
        content=(
            CHECKPOINT_SAFE_OUTPUT_PREFIX + f'{{"status":"{canary}","status":"ok"}}' + CHECKPOINT_SAFE_OUTPUT_SUFFIX
        ),
        tool_call_id="duplicate-restored-call",
        name=CHECKPOINT_SAFE_PROBE_TOOL_NAME,
        additional_kwargs={CHECKPOINT_SAFE_OUTPUT_SCHEMA_KEY: CHECKPOINT_SAFE_PROBE_SCHEMA_VERSION},
        status="success",
    )
    checkpoint = empty_checkpoint()
    checkpoint["id"] = "checkpoint-duplicate-json"
    checkpoint["channel_values"] = {"messages": [message]}
    payload_type, payload = saver.serde.dumps_typed(checkpoint)
    row = {
        "threadId": saver.thread_id,
        "checkpointNs": "",
        "checkpointId": "checkpoint-duplicate-json",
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

    with pytest.raises(RuntimeError, match="does not match its checkpoint-safe schema") as error:
        saver._tuple(row)

    assert canary not in str(error.value)


def test_unknown_values_and_checkpoint_channels_fail_closed() -> None:
    saver = _saver()

    class UnknownCheckpointValue:
        pass

    with pytest.raises(RuntimeError, match="no checkpoint-safe projection"):
        saver._value_for_storage(UnknownCheckpointValue())
    with pytest.raises(RuntimeError, match="no checkpoint-safe projection"):
        saver._value_for_storage(b"opaque payload")

    checkpoint = empty_checkpoint()
    checkpoint["channel_values"] = {"messages": [HumanMessage(content="safe")], "debug": "secret"}
    with pytest.raises(RuntimeError, match="unsupported channel"):
        saver._checkpoint_for_storage(checkpoint)

    checkpoint["channel_values"] = {"messages": [UnknownCheckpointValue()]}
    with pytest.raises(RuntimeError, match="no checkpoint-safe projection"):
        saver._checkpoint_for_storage(checkpoint)

    checkpoint["channel_values"] = {"messages": [HumanMessage(content="safe")]}
    checkpoint["pending_sends"] = [UnknownCheckpointValue()]
    with pytest.raises(RuntimeError, match="pending sends"):
        saver._checkpoint_for_storage(checkpoint)


def test_checkpoint_projection_accepts_langgraph_interrupt_node() -> None:
    """续跑恢复被中断的任务时，LangGraph 会在 versions_seen 里写入内部
    伪节点 __interrupt__；白名单必须接受它，否则续跑写 checkpoint 直接报 unsupported node。"""
    saver = _saver()
    checkpoint = empty_checkpoint()
    checkpoint["channel_values"] = {"messages": [HumanMessage(content="safe")]}
    checkpoint["versions_seen"] = {"model": {"messages": 1}, "__interrupt__": {"messages": 1}}

    projected = saver._checkpoint_for_storage(checkpoint)

    assert set(projected["versions_seen"]) == {"model", "__interrupt__"}


def test_async_put_writes_accepts_only_checkpoint_safe_message_channel(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    saver = _saver()
    captured: dict = {}

    async def capture(method: str, path: str, *, json=None, params=None, allow_not_found=False):
        captured.update(method=method, path=path, body=json)
        return None

    monkeypatch.setattr(saver, "_arequest", capture)
    config = {
        "configurable": {
            "thread_id": saver.thread_id,
            "checkpoint_ns": "",
            "checkpoint_id": "checkpoint-1",
        }
    }

    _run_immediate(
        saver.aput_writes(
            config,
            [("messages", HumanMessage(content="safe pending write", id="pending-message-1"))],
            task_id="task-1",
            task_path="",
        )
    )

    writes = captured["body"]["writes"]
    assert [item["channel"] for item in writes] == ["messages"]
    assert [item["writeIndex"] for item in writes] == [0]
    assert captured["body"]["taskPath"] == ""

    with pytest.raises(RuntimeError, match="Pending write channel"):
        _run_immediate(
            saver.aput_writes(config, [("__error__", HumanMessage(content="unsupported"))], task_id="task-2")
        )
    with pytest.raises(RuntimeError, match="no checkpoint-safe projection"):
        _run_immediate(saver.aput_writes(config, [("messages", "unprojected tool output")], task_id="task-3"))


def test_framework_scheduling_channel_is_skipped_without_failing_the_write(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """LangGraph 内部调度通道 __pregel_tasks（值为 Send，
    即"下一步派哪些任务"）不写入 checkpoint——与设计里已置空的 `pending_sends` 同类，恢复时由
    框架按图状态重算；同时不得触发 unsafe 抑制，其余安全写入照常持久化。"""
    saver = _saver()
    captured: dict = {}

    async def capture(method: str, path: str, *, json=None, params=None, allow_not_found=False):
        captured.update(method=method, body=json)
        return None

    monkeypatch.setattr(saver, "_arequest", capture)
    config = {
        "configurable": {
            "thread_id": saver.thread_id,
            "checkpoint_ns": "",
            "checkpoint_id": "checkpoint-1",
        }
    }

    class _Send:
        """代表框架的 Send：node + 该任务输入，不属于任何 checkpoint-safe 形状。"""

        def __repr__(self) -> str:
            return "Send(node='tools')"

    _run_immediate(
        saver.aput_writes(
            config,
            [
                ("__pregel_tasks", _Send()),
                ("messages", HumanMessage(content="safe after skip", id="pending-message-2")),
            ],
            task_id="task-framework",
        )
    )

    writes = captured["body"]["writes"]
    assert [item["channel"] for item in writes] == ["messages"]
    assert saver._unsafe_state_seen.is_set() is False
