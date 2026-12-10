"""task-2274: Wave 3 parent/child join on the Agent side.

These tests use the real LangGraph API (``create_agent`` + ``astream_events`` +
``Command(update)``) so the pause/injection shape is proven, not simulated. They also pin
the CP contract fixture and the fail-closed continuation validation.
"""

from __future__ import annotations

import json
from pathlib import Path
from types import SimpleNamespace
from typing import Any

import pytest
from langchain.agents import create_agent
from langchain_core.language_models.chat_models import BaseChatModel
from langchain_core.messages import AIMessage, HumanMessage, ToolMessage
from langchain_core.outputs import ChatGeneration, ChatResult
from langchain_core.tools import tool
from langgraph.checkpoint.memory import InMemorySaver
from run_lease_support import make_run_lease

from xihe_agent.agent_runner.checkpoint_saver import CpAgentCheckpointSaver
from xihe_agent.agent_runner.checkpoint_types import (
    FRAMEWORK_SCHEDULING_CHANNELS,
    SAFE_REACT_CONTROL_CHANNELS,
    SAFE_REACT_NODE_NAMES,
    CheckpointUnsafeStateError,
)
from xihe_agent.agent_runner.langgraph_runner import LangGraphRunner
from xihe_agent.agent_runner.spawn_join import (
    SPAWN_AGENT_CHECKPOINT_SAFE_SCHEMA,
    SPAWN_BARRIER_NODE_NAME,
    SPAWN_TOOL_NAME,
    SpawnJoinBarrier,
    SpawnJoinError,
    checkpoint_safe_child_result,
    pending_spawn_results,
    validate_child_results,
)
from xihe_agent.api.chat_helpers import _validate_continuation
from xihe_agent.interfaces.agent_runner import RunnerConfig
from xihe_agent.interfaces.context import AgentContext
from xihe_agent.interfaces.message import TextMessage
from xihe_agent.interfaces.tool import (
    CHECKPOINT_SAFE_OUTPUT_PREFIX,
    CHECKPOINT_SAFE_OUTPUT_SCHEMA_KEY,
    CHECKPOINT_SAFE_OUTPUT_SUFFIX,
    BaseAgentTool,
    ToolSpec,
    unwrap_checkpoint_safe_tool_output,
)

SOURCE_RUN = "11111111-1111-4111-8111-111111111111"
LINEAGE = "22222222-2222-4222-8222-222222222222"
BRANCH = "33333333-3333-4333-8333-333333333333"
THREAD = "44444444-4444-4444-8444-444444444444"
CHILD_SESSION = "55555555-5555-4555-8555-555555555555"
CHILD_RUN = "66666666-6666-4666-8666-666666666666"
FIXTURE = Path(__file__).resolve().parents[1] / "fixtures" / "wave3-spawn-join-contract.json"


class _ScriptedModel(BaseChatModel):
    responses: list[AIMessage]
    seen: list[list[str]] = []

    @property
    def _llm_type(self) -> str:
        return "scripted"

    def bind_tools(self, tools: Any, **kwargs: Any) -> _ScriptedModel:
        return self

    def _generate(self, messages: list[Any], stop: Any = None, run_manager: Any = None, **kwargs: Any):
        self.seen.append([type(message).__name__ for message in messages])
        return ChatResult(generations=[ChatGeneration(message=self.responses.pop(0))])


class _SpawnTool(BaseAgentTool):
    def __init__(self, ack: dict[str, Any] | None = None) -> None:
        self.calls = 0
        self.ack = ack or {
            "sessionId": CHILD_SESSION,
            "runId": CHILD_RUN,
            "principalId": "77777777-7777-4777-8777-777777777777",
            "workspaceId": "88888888-8888-4888-8888-888888888888",
        }

    @property
    def spec(self) -> ToolSpec:
        return ToolSpec(
            name="spawn_agent",
            description="spawn a child agent",
            input_schema={"type": "object", "properties": {"prompt": {"type": "string"}}},
            requires_originating_tool_call_id=True,
        )

    async def execute(self, input: dict[str, Any], context: AgentContext) -> dict[str, Any]:
        self.calls += 1
        return {"content": json.dumps(self.ack), "is_error": False}


class _PlainTool(BaseAgentTool):
    def __init__(self, name: str) -> None:
        self.name = name
        self.calls = 0

    @property
    def spec(self) -> ToolSpec:
        return ToolSpec(
            name=self.name,
            description=self.name,
            input_schema={"type": "object", "properties": {"path": {"type": "string"}}},
        )

    async def execute(self, input: dict[str, Any], context: AgentContext) -> dict[str, Any]:
        self.calls += 1
        return {"content": "ok", "is_error": False}


class _RefusedSpawnTool(_SpawnTool):
    async def execute(self, input: dict[str, Any], context: AgentContext) -> dict[str, Any]:
        self.calls += 1
        return {
            "content": "Tool error: DELEGATION_LIMIT_EXCEEDED",
            "is_error": True,
            "refusal_code": "DELEGATION_LIMIT_EXCEEDED",
        }


class _Saver(InMemorySaver):
    def __init__(self) -> None:
        super().__init__()
        self.thread_id = THREAD
        self.lineage_id = LINEAGE
        self.trace_metadata = {"sourceRunId": SOURCE_RUN, "branchId": BRANCH}
        self.preflight_calls: list[dict[str, Any]] = []

    async def preflight_completed_tool_calls(self, **kwargs: Any) -> None:
        self.preflight_calls.append(kwargs)


class _ProjectingSaver(_Saver):
    """In-memory saver that applies the CP checkpoint projection on every write.

    This mirrors ``CpAgentCheckpointSaver.put``: an unsafe projection is skipped instead of
    stored. It lets the pause/resume test prove the whole chain works under CP semantics
    (including the framework scheduling channel), not just against a permissive saver.
    """

    def __init__(self) -> None:
        super().__init__()
        self.projection = _saver_for_projection()
        self.unsafe = False
        self.last_error = ""

    async def aput(self, config: Any, checkpoint: Any, metadata: Any, new_versions: Any) -> Any:
        try:
            projected = self.projection._checkpoint_for_storage(checkpoint)
        except CheckpointUnsafeStateError as exc:
            self.unsafe = True
            channels = [(key, type(value).__name__) for key, value in (checkpoint.get("channel_values") or {}).items()]
            self.last_error = f"{type(exc).__name__}: {exc}; channels={channels}"
            configurable = dict(config.get("configurable") or {})
            configurable["checkpoint_id"] = str(checkpoint["id"])
            return {"configurable": configurable}
        return await super().aput(config, projected, metadata, new_versions)

    async def aput_writes(self, config: Any, writes: Any, task_id: str, task_path: str = "") -> None:
        try:
            for channel, value in writes:
                if channel in FRAMEWORK_SCHEDULING_CHANNELS:
                    continue
                self.projection._require_checkpoint_safe_write_channel(channel, value)
        except CheckpointUnsafeStateError as exc:
            self.unsafe = True
            shape = [
                (
                    channel,
                    type(value).__name__,
                    [type(item).__name__ for item in value] if isinstance(value, list) else None,
                )
                for channel, value in writes
            ]
            self.last_error = f"{type(exc).__name__}: {exc}; writes={shape}"
            return None
        return await super().aput_writes(config, writes, task_id, task_path)


class _Store:
    def __init__(self) -> None:
        self.events: list[Any] = []

    async def append(self, event: Any) -> SimpleNamespace:
        self.events.append(event)
        return SimpleNamespace(sequence=len(self.events))


def _runner_config(
    saver: _Saver,
    store: _Store,
    *,
    tools: list[BaseAgentTool] | None = None,
    continuation: dict[str, Any] | None = None,
    admitted_prompt: str | None = "delegate",
) -> RunnerConfig:
    context = AgentContext.empty("session-1")
    context.metadata.update({"runId": SOURCE_RUN, "workspaceId": "workspace-1"})
    return RunnerConfig(
        model="test-model",
        system_prompt="",
        tools=tools or [_SpawnTool()],
        context=context,
        branch_id="",
        template_context=True,
        admitted_prompt=admitted_prompt,
        continuation=continuation,
        checkpoint_saver=saver,
    )


def _latest_config() -> dict[str, Any]:
    return {"configurable": {"thread_id": THREAD, "checkpoint_ns": ""}}


@tool
async def _probe_tool(prompt: str) -> str:
    """Read-only probe used only to compute a state snapshot from the shared saver."""
    return "{}"


async def _snapshot(saver: _Saver) -> Any:
    probe = create_agent(
        _ScriptedModel(responses=[]),
        [_probe_tool],
        middleware=[SpawnJoinBarrier(saver)],
        checkpointer=saver,
    )
    return await probe.aget_state(_latest_config())


def _continuation(checkpoint_id: str, child_results: list[dict[str, Any]]) -> dict[str, Any]:
    return {
        "mode": "resume_pending",
        "sourceRunId": SOURCE_RUN,
        "continuationRunId": SOURCE_RUN,
        "lineageId": LINEAGE,
        "threadId": THREAD,
        "checkpointId": checkpoint_id,
        "eventSequence": 0,
        "branchId": BRANCH,
        "completedToolCallIds": [],
        "childResults": child_results,
    }


def _child_result(tool_call_id: str, *, state: str = "succeeded") -> dict[str, Any]:
    return {
        "toolCallId": tool_call_id,
        "childSessionId": CHILD_SESSION,
        "childRunId": CHILD_RUN,
        "state": state,
        "summary": "child says hi",
        "errorCode": None,
        "truncated": False,
    }


def _ack_tool_call_id(saver: _Saver, messages: list[Any]) -> str:
    tool_messages = [message for message in messages if isinstance(message, ToolMessage)]
    assert len(tool_messages) == 1
    body = unwrap_checkpoint_safe_tool_output(tool_messages[0].content)
    assert body is not None
    return json.loads(body)["toolCallId"]


async def _run(runner: LangGraphRunner, messages: list[Any], config: RunnerConfig) -> list[Any]:
    return [event async for event in runner.stream(messages, config)]


# --- pause + resume against the real graph API -----------------------------


async def test_spawn_pause_then_resume_replaces_by_message_id() -> None:
    model = _ScriptedModel(
        responses=[
            AIMessage(
                content="delegating",
                tool_calls=[{"name": "spawn_agent", "args": {"prompt": "read"}, "id": "call_spawn_1"}],
            ),
            AIMessage(content="final answer"),
        ]
    )
    spawn = _SpawnTool()
    saver = _Saver()
    store = _Store()
    runner = LangGraphRunner(model_factory=lambda _model: model, event_store=store)

    first = await _run(
        runner,
        [TextMessage(role="human", content="delegate")],
        _runner_config(saver, store, tools=[spawn]),
    )
    assert "done" not in [event.type for event in first]
    assert spawn.calls == 1
    assert not any(event.type == "assistant.responded" for event in store.events)

    snapshot = await _snapshot(saver)
    assert tuple(snapshot.next) == (SPAWN_BARRIER_NODE_NAME,)
    before = list(snapshot.values["messages"])
    assert [type(message).__name__ for message in before] == ["HumanMessage", "AIMessage", "ToolMessage"]
    tool_call_id = _ack_tool_call_id(saver, before)
    original = before[-1]
    assert isinstance(original, ToolMessage)
    assert original.tool_call_id == "call_spawn_1"

    checkpoint_id = snapshot.config["configurable"]["checkpoint_id"]
    result = _child_result(tool_call_id)
    resumed = await _run(
        runner,
        [],
        _runner_config(
            saver,
            store,
            tools=[spawn],
            continuation=_continuation(checkpoint_id, [result]),
            admitted_prompt=None,
        ),
    )
    assert "done" in [event.type for event in resumed]
    assert spawn.calls == 1
    assert len(model.seen) == 2
    resumed_messages = model.seen[-1]
    assert resumed_messages.count("ToolMessage") == 1

    after = list((await _snapshot(saver)).values["messages"])
    assert len(after) == len(before) + 1
    replaced = [message for message in after if isinstance(message, ToolMessage)]
    assert len(replaced) == 1
    assert replaced[0].id == original.id
    assert replaced[0].tool_call_id == "call_spawn_1"
    body = unwrap_checkpoint_safe_tool_output(replaced[0].content)
    assert body is not None
    assert json.loads(body)["summary"] == "child says hi"


async def test_non_spawn_tool_batch_continues_without_child_results() -> None:
    model = _ScriptedModel(
        responses=[
            AIMessage(
                content="reading",
                tool_calls=[{"name": "read_file", "args": {"path": "README.md"}, "id": "call_read_1"}],
            ),
            AIMessage(content="done reading"),
        ]
    )
    reader = _PlainTool("read_file")
    saver = _Saver()
    store = _Store()
    runner = LangGraphRunner(model_factory=lambda _model: model, event_store=store)
    # The graph table includes a spawn face, so the static breakpoint is on; a read-only
    # batch must still continue without any childResults.
    config = _runner_config(saver, store, tools=[reader, _SpawnTool()])

    events = await _run(runner, [TextMessage(role="human", content="read")], config)

    assert "done" in [event.type for event in events]
    assert reader.calls == 1
    snapshot = await _snapshot(saver)
    assert tuple(snapshot.next) == ()


async def test_refused_spawn_does_not_suspend_the_parent() -> None:
    model = _ScriptedModel(
        responses=[
            AIMessage(
                content="delegating",
                tool_calls=[{"name": "spawn_agent", "args": {"prompt": "read"}, "id": "call_spawn_1"}],
            ),
            AIMessage(content="delegation refused; answering directly"),
        ]
    )
    spawn = _RefusedSpawnTool()
    saver = _Saver()
    store = _Store()
    runner = LangGraphRunner(model_factory=lambda _model: model, event_store=store)

    events = await _run(
        runner, [TextMessage(role="human", content="delegate")], _runner_config(saver, store, tools=[spawn])
    )

    assert "done" in [event.type for event in events]
    assert spawn.calls == 1
    assert len(model.seen) == 2
    assert tuple((await _snapshot(saver)).next) == ()


async def test_spawn_pause_and_resume_survive_cp_projection() -> None:
    model = _ScriptedModel(
        responses=[
            AIMessage(
                content="delegating",
                tool_calls=[{"name": "spawn_agent", "args": {"prompt": "read"}, "id": "call_spawn_1"}],
            ),
            AIMessage(content="final answer"),
        ]
    )
    spawn = _SpawnTool()
    saver = _ProjectingSaver()
    store = _Store()
    runner = LangGraphRunner(model_factory=lambda _model: model, event_store=store)

    await _run(runner, [TextMessage(role="human", content="delegate")], _runner_config(saver, store, tools=[spawn]))
    assert saver.unsafe is False, saver.last_error
    snapshot = await _snapshot(saver)
    assert tuple(snapshot.next) == (SPAWN_BARRIER_NODE_NAME,)
    tool_call_id = _ack_tool_call_id(saver, list(snapshot.values["messages"]))

    resumed = await _run(
        runner,
        [],
        _runner_config(
            saver,
            store,
            tools=[spawn],
            continuation=_continuation(snapshot.config["configurable"]["checkpoint_id"], [_child_result(tool_call_id)]),
            admitted_prompt=None,
        ),
    )
    assert "done" in [event.type for event in resumed]
    assert spawn.calls == 1
    after = list((await _snapshot(saver)).values["messages"])
    assert len(after) == 4
    replaced = [message for message in after if isinstance(message, ToolMessage)]
    assert len(replaced) == 1
    body = unwrap_checkpoint_safe_tool_output(replaced[0].content)
    assert body is not None
    assert json.loads(body)["summary"] == "child says hi"


# --- fail closed on the wrong checkpoint or the wrong ids ------------------


async def _post_tools_snapshot(saver: _Saver, store: _Store) -> tuple[str, str]:
    model = _ScriptedModel(
        responses=[
            AIMessage(
                content="delegating",
                tool_calls=[{"name": "spawn_agent", "args": {"prompt": "read"}, "id": "call_spawn_1"}],
            )
        ]
    )
    runner = LangGraphRunner(model_factory=lambda _model: model, event_store=store)
    spawn = _SpawnTool()
    await _run(
        runner,
        [TextMessage(role="human", content="delegate")],
        _runner_config(saver, store, tools=[spawn]),
    )
    snapshot = await _snapshot(saver)
    return snapshot.config["configurable"]["checkpoint_id"], _ack_tool_call_id(saver, list(snapshot.values["messages"]))


async def test_pre_tools_checkpoint_is_rejected() -> None:
    model = _ScriptedModel(
        responses=[
            AIMessage(
                content="delegating",
                tool_calls=[{"name": "spawn_agent", "args": {"prompt": "read"}, "id": "call_spawn_1"}],
            )
        ]
    )
    saver = _Saver()
    store = _Store()

    @tool
    async def spawn_agent(prompt: str) -> str:
        """spawn"""
        return "ack"

    graph = create_agent(model, [spawn_agent], checkpointer=saver, interrupt_before=["tools"])
    async for _event in graph.astream_events(
        {"messages": [HumanMessage("delegate")]}, version="v2", config=_latest_config()
    ):
        pass
    snapshot = await _snapshot(saver)
    assert tuple(snapshot.next) == ("tools",)

    runner = LangGraphRunner(model_factory=lambda _model: model, event_store=store)
    with pytest.raises(RuntimeError, match="post-tools checkpoint"):
        await _run(
            runner,
            [],
            _runner_config(
                saver,
                store,
                continuation=_continuation(
                    snapshot.config["configurable"]["checkpoint_id"],
                    [_child_result("aaaaaaaa-1111-4111-8111-111111111111")],
                ),
                admitted_prompt=None,
            ),
        )


async def test_completed_checkpoint_is_rejected() -> None:
    model = _ScriptedModel(
        responses=[
            AIMessage(
                content="delegating",
                tool_calls=[{"name": "spawn_agent", "args": {"prompt": "read"}, "id": "call_spawn_1"}],
            ),
            AIMessage(content="final"),
        ]
    )
    saver = _Saver()
    store = _Store()

    @tool
    async def spawn_agent(prompt: str) -> str:
        """spawn"""
        return "ack"

    graph = create_agent(model, [spawn_agent], checkpointer=saver)
    async for _event in graph.astream_events(
        {"messages": [HumanMessage("delegate")]}, version="v2", config=_latest_config()
    ):
        pass
    snapshot = await _snapshot(saver)
    assert tuple(snapshot.next) == ()

    runner = LangGraphRunner(model_factory=lambda _model: model, event_store=store)
    with pytest.raises(RuntimeError, match="post-tools checkpoint"):
        await _run(
            runner,
            [],
            _runner_config(
                saver,
                store,
                continuation=_continuation(
                    snapshot.config["configurable"]["checkpoint_id"],
                    [_child_result("aaaaaaaa-1111-4111-8111-111111111111")],
                ),
                admitted_prompt=None,
            ),
        )


async def test_unknown_tool_call_id_is_rejected() -> None:
    saver = _Saver()
    store = _Store()
    checkpoint_id, _tool_call_id = await _post_tools_snapshot(saver, store)
    runner = LangGraphRunner(model_factory=lambda _model: _ScriptedModel(responses=[]), event_store=store)
    with pytest.raises(RuntimeError, match="do not match the checkpoint"):
        await _run(
            runner,
            [],
            _runner_config(
                saver,
                store,
                continuation=_continuation(checkpoint_id, [_child_result("99999999-9999-4999-8999-999999999999")]),
                admitted_prompt=None,
            ),
        )


async def test_count_mismatch_is_rejected() -> None:
    saver = _Saver()
    store = _Store()
    checkpoint_id, tool_call_id = await _post_tools_snapshot(saver, store)
    extra = dict(_child_result(tool_call_id))
    extra["toolCallId"] = "99999999-9999-4999-8999-999999999999"
    extra["childRunId"] = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    runner = LangGraphRunner(model_factory=lambda _model: _ScriptedModel(responses=[]), event_store=store)
    with pytest.raises(RuntimeError, match="do not match the checkpoint"):
        await _run(
            runner,
            [],
            _runner_config(
                saver,
                store,
                continuation=_continuation(checkpoint_id, [_child_result(tool_call_id), extra]),
                admitted_prompt=None,
            ),
        )


async def test_duplicate_tool_call_id_is_rejected() -> None:
    saver = _Saver()
    store = _Store()
    checkpoint_id, tool_call_id = await _post_tools_snapshot(saver, store)
    duplicate = dict(_child_result(tool_call_id))
    duplicate["childRunId"] = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    runner = LangGraphRunner(model_factory=lambda _model: _ScriptedModel(responses=[]), event_store=store)
    with pytest.raises(RuntimeError, match="childResults"):
        await _run(
            runner,
            [],
            _runner_config(
                saver,
                store,
                continuation=_continuation(checkpoint_id, [_child_result(tool_call_id), duplicate]),
                admitted_prompt=None,
            ),
        )


# --- envelope + fixture contract ------------------------------------------


def test_continuation_accepts_optional_child_results() -> None:
    fixture = json.loads(FIXTURE.read_text(encoding="utf-8"))
    raw = _continuation("checkpoint-1", fixture["continuationChildResults"])
    parsed = _validate_continuation(raw, run_id=SOURCE_RUN, content="")
    assert parsed is not None
    assert [result["toolCallId"] for result in parsed["childResults"]] == [
        "aaaaaaaa-1111-4111-8111-111111111111",
        "dddddddd-4444-4444-8444-444444444444",
    ]
    assert parsed["childResults"][1]["errorCode"] == "RUN_BUDGET_EXHAUSTED"


def test_continuation_rejects_child_results_outside_resume_pending() -> None:
    raw = _continuation("checkpoint-1", [_child_result("aaaaaaaa-1111-4111-8111-111111111111")])
    raw["mode"] = "append_user_turn"
    with pytest.raises(ValueError):
        _validate_continuation(raw, run_id=SOURCE_RUN, content="hello")


def test_continuation_rejects_unknown_fields() -> None:
    raw = _continuation("checkpoint-1", [_child_result("aaaaaaaa-1111-4111-8111-111111111111")])
    raw["spawnJoin"] = {}
    with pytest.raises(ValueError):
        _validate_continuation(raw, run_id=SOURCE_RUN, content="")


@pytest.mark.parametrize(
    "mutate",
    [
        lambda result: result.update({"extra": 1}),
        lambda result: result.update({"toolCallId": "not-a-uuid"}),
        lambda result: result.update({"toolCallId": "AAAAAAAA-1111-4111-8111-111111111111"}),
        lambda result: result.update({"state": "running"}),
        lambda result: result.update({"summary": "x" * 4001}),
        lambda result: result.update({"truncated": "false"}),
        lambda result: result.update({"errorCode": "lower_case"}),
    ],
)
def test_child_result_validation_fails_closed(mutate: Any) -> None:
    result = _child_result("aaaaaaaa-1111-4111-8111-111111111111")
    mutate(result)
    with pytest.raises(SpawnJoinError):
        validate_child_results([result])


def test_fixture_replacement_body_matches_expected() -> None:
    fixture = json.loads(FIXTURE.read_text(encoding="utf-8"))
    normalized = validate_child_results(fixture["continuationChildResults"])
    assert normalized[0] == fixture["expectedReplacement"]
    assert normalized[0]["errorCode"] is None
    assert normalized[1]["truncated"] is True


def test_spawn_ack_is_checkpoint_safe() -> None:
    assert SPAWN_AGENT_CHECKPOINT_SAFE_SCHEMA.version == "xihe.spawn-agent.v1"
    assert SPAWN_AGENT_CHECKPOINT_SAFE_SCHEMA.output_schema["additionalProperties"] is False


def test_barrier_node_name_matches_checkpoint_allowlist() -> None:
    assert f"{SpawnJoinBarrier.name}.before_model" == SPAWN_BARRIER_NODE_NAME
    assert SPAWN_BARRIER_NODE_NAME in SAFE_REACT_NODE_NAMES
    assert f"branch:to:{SPAWN_BARRIER_NODE_NAME}" in SAFE_REACT_CONTROL_CHANNELS


def _saver_for_projection() -> CpAgentCheckpointSaver:
    return CpAgentCheckpointSaver(
        cp_url="http://cp.invalid",
        run_lease=make_run_lease(run_id="run-fixture", session_id="session-fixture", workspace_id="ws-1"),
        session_id="session-1",
        user_id="user-1",
        workspace_id="workspace-1",
        checkpoint_safe_schemas={SPAWN_TOOL_NAME: SPAWN_AGENT_CHECKPOINT_SAFE_SCHEMA},
    )


def _checkpoint_with_tool_message(message: ToolMessage) -> dict[str, Any]:
    return {
        "v": 2,
        "id": "checkpoint-1",
        "ts": "2026-12-11T00:00:00Z",
        "channel_values": {
            "messages": [
                HumanMessage(content="delegate", id="m-human"),
                AIMessage(
                    content="",
                    tool_calls=[{"name": SPAWN_TOOL_NAME, "args": {"prompt": "read"}, "id": "call_1"}],
                    id="m-ai",
                ),
                message,
            ],
            "__pregel_tasks": [],
        },
        "channel_versions": {"messages": "1", "__pregel_tasks": "1"},
        "versions_seen": {},
    }


def test_cp_checkpoint_projection_accepts_child_result_content() -> None:
    result = validate_child_results([_child_result("aaaaaaaa-1111-4111-8111-111111111111")])[0]
    message = ToolMessage(
        content=checkpoint_safe_child_result(result),
        tool_call_id="call_1",
        name=SPAWN_TOOL_NAME,
        id="m-tool",
        additional_kwargs={CHECKPOINT_SAFE_OUTPUT_SCHEMA_KEY: SPAWN_AGENT_CHECKPOINT_SAFE_SCHEMA.version},
        status="success",
    )
    projected = _saver_for_projection()._checkpoint_for_storage(_checkpoint_with_tool_message(message))
    stored = projected["channel_values"]["messages"][2]
    assert stored.id == "m-tool"
    body = unwrap_checkpoint_safe_tool_output(stored.content)
    assert body is not None
    assert json.loads(body)["state"] == "succeeded"


def test_cp_checkpoint_projection_accepts_spawn_ack_with_entity_refs() -> None:
    ack = {
        "sessionId": CHILD_SESSION,
        "runId": CHILD_RUN,
        "principalId": "77777777-7777-4777-8777-777777777777",
        "workspaceId": "88888888-8888-4888-8888-888888888888",
        "toolCallId": "aaaaaaaa-1111-4111-8111-111111111111",
        "entityRefs": [
            {
                "kind": "session",
                "id": CHILD_SESSION,
                "workspaceId": "88888888-8888-4888-8888-888888888888",
                "label": "child",
            }
        ],
    }
    body = json.dumps(ack, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    message = ToolMessage(
        content=f"{CHECKPOINT_SAFE_OUTPUT_PREFIX}{body}{CHECKPOINT_SAFE_OUTPUT_SUFFIX}",
        tool_call_id="call_1",
        name=SPAWN_TOOL_NAME,
        id="m-tool",
        additional_kwargs={CHECKPOINT_SAFE_OUTPUT_SCHEMA_KEY: SPAWN_AGENT_CHECKPOINT_SAFE_SCHEMA.version},
        status="success",
    )
    projected = _saver_for_projection()._checkpoint_for_storage(_checkpoint_with_tool_message(message))
    stored = projected["channel_values"]["messages"][2]
    stored_body = unwrap_checkpoint_safe_tool_output(stored.content)
    assert stored_body is not None
    assert json.loads(stored_body)["toolCallId"] == ack["toolCallId"]


def test_cp_checkpoint_projection_rejects_plain_spawn_result() -> None:
    message = ToolMessage(
        content="child session created",
        tool_call_id="call_1",
        name=SPAWN_TOOL_NAME,
        id="m-tool",
    )
    with pytest.raises(CheckpointUnsafeStateError):
        _saver_for_projection()._checkpoint_for_storage(_checkpoint_with_tool_message(message))


def test_cp_checkpoint_projection_drops_framework_schedule_tasks() -> None:
    result = validate_child_results([_child_result("aaaaaaaa-1111-4111-8111-111111111111")])[0]
    message = ToolMessage(
        content=checkpoint_safe_child_result(result),
        tool_call_id="call_1",
        name=SPAWN_TOOL_NAME,
        id="m-tool",
        additional_kwargs={CHECKPOINT_SAFE_OUTPUT_SCHEMA_KEY: SPAWN_AGENT_CHECKPOINT_SAFE_SCHEMA.version},
        status="success",
    )
    checkpoint = _checkpoint_with_tool_message(message)
    checkpoint["channel_values"]["__pregel_tasks"] = [object()]
    projected = _saver_for_projection()._checkpoint_for_storage(checkpoint)
    assert "__pregel_tasks" not in projected["channel_values"]
    assert "__pregel_tasks" not in projected["channel_versions"]


def test_pending_spawn_requires_a_result_for_every_spawn_call() -> None:
    ai = AIMessage(
        content="",
        tool_calls=[{"name": "spawn_agent", "args": {"prompt": "x"}, "id": "call_spawn_1"}],
    )
    with pytest.raises(SpawnJoinError, match="missing"):
        pending_spawn_results([HumanMessage("hi"), ai])
