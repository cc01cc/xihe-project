"""Tests for xihe_agent.agent_runner.langgraph_runner."""

import asyncio
from datetime import UTC
from types import SimpleNamespace
from unittest.mock import AsyncMock, MagicMock, patch

import pytest
from _langgraph_runner_fixtures import FakeTool
from _langgraph_runner_fixtures import _reset_diagnostics_ledger as _reset_diagnostics_ledger

import xihe_agent.agent_runner.langgraph_runner as langgraph_runner_module
from xihe_agent.adapters.approval_tool import ApprovalAgentTool
from xihe_agent.adapters.sse_adapter import LangGraphEventAdapter
from xihe_agent.agent_runner import LangGraphRunner
from xihe_agent.agent_runner.credential_handoff import RunScopedCredentialHandoff
from xihe_agent.interfaces.agent_runner import AgentEvent, RunnerConfig
from xihe_agent.interfaces.context import AgentContext, ContextEpoch
from xihe_agent.interfaces.event_adapter import EventAdapter
from xihe_agent.interfaces.message import TextMessage
from xihe_agent.llm.base import create_llm


@pytest.mark.asyncio
async def test_runner_clears_run_handoff_in_finally(monkeypatch: pytest.MonkeyPatch) -> None:
    class _Model:
        handoff: RunScopedCredentialHandoff | None = None
        native_records: list[dict] = []

        def set_credential_handoff(self, handoff: RunScopedCredentialHandoff) -> None:
            self.handoff = handoff
            handoff.store("only-this-run", "private model content", secret_material="credential-canary")

    model = _Model()
    monkeypatch.setattr(langgraph_runner_module, "build_react_graph", lambda _model, _tools, **_kwargs: None)
    runner = langgraph_runner_module.LangGraphRunner(model_factory=lambda _name: model)
    config = RunnerConfig(
        model="fixture",
        system_prompt="fixture",
        tools=[],
        context=AgentContext.empty("session-fixture"),
    )

    events = [event async for event in runner.stream([], config)]

    assert any(event.type == "error" for event in events)
    assert model.handoff is not None
    assert model.handoff.pending_count == 0
    assert model.handoff.secrets_for_stream_filter() == ()


@pytest.mark.asyncio
async def test_langgraph_runner_stream_yields_agent_events():
    runner = LangGraphRunner(model_factory=lambda _model: create_llm())
    config = RunnerConfig(
        model="mock",
        system_prompt="test",
        tools=[FakeTool()],
    )
    messages = [TextMessage(role="human", content="Hello")]

    events = []
    async for event in runner.stream(messages, config):
        events.append(event)

    assert len(events) > 0
    assert all(isinstance(e, AgentEvent) for e in events)
    token_events = [e for e in events if e.type == "token"]
    assert len(token_events) > 0


@pytest.mark.asyncio
async def test_template_context_does_not_inject_hidden_runner_system_messages(monkeypatch):
    captured = {}

    class FakeAgent:
        async def astream_events(self, inputs, version, **kwargs):
            captured["messages"] = inputs["messages"]
            if False:
                yield {}

    monkeypatch.setattr(langgraph_runner_module, "build_react_graph", lambda _model, tools, **_kwargs: FakeAgent())
    context = AgentContext("session", epoch=ContextEpoch(
        "epoch", "hash", ["unselected summary"], l1_status="ok", l1_rendered="unselected L1",
        env_status="ok", env_platform="unselected env",
    ))
    runner = LangGraphRunner(model_factory=lambda _model: object())
    async for _ in runner.stream(
        [TextMessage("system", "selected component"), TextMessage("human", "current prompt")],
        RunnerConfig(model="fake", system_prompt="HIDDEN-LEGACY-PROMPT", tools=[], context=context, template_context=True),
    ):
        pass
    system_contents = [message.content for message in captured["messages"] if message.type == "system"]
    assert system_contents == ["selected component"]
    assert "HIDDEN-LEGACY-PROMPT" not in system_contents


@pytest.mark.asyncio
async def test_langgraph_runner_uses_custom_event_adapter():
    class CustomAdapter(EventAdapter):
        def translate(self, raw_event: dict):
            if raw_event.get("event") == "on_chat_model_stream":
                return AgentEvent(type="token", data={"content": "custom"})
            return None

    runner = LangGraphRunner(
        model_factory=lambda _model: create_llm(),
        event_adapter=CustomAdapter(),
    )
    config = RunnerConfig(model="mock", system_prompt="test", tools=[])
    messages = [TextMessage(role="human", content="Hello")]

    events = []
    async for event in runner.stream(messages, config):
        events.append(event)

    assert all(e.type == "token" and e.data.get("content") == "custom" for e in events if e.type != "usage")
    assert any(e.type == "usage" for e in events)


@pytest.mark.asyncio
async def test_langgraph_runner_default_adapter_is_langgraph_adapter():
    runner = LangGraphRunner(model_factory=lambda _model: create_llm())
    assert isinstance(runner._event_adapter, LangGraphEventAdapter)


@pytest.mark.asyncio
async def test_prompt_event_uses_timezone_aware_utc_timestamp():
    event_store = MagicMock()
    event_store.append = AsyncMock()
    runner = LangGraphRunner(
        model_factory=lambda _model: create_llm(),
        event_store=event_store,
    )

    await runner._append_prompt_admitted(
        [TextMessage(role="human", content="Hello")],
        AgentContext.empty("session-1"),
    )

    event = event_store.append.await_args.args[0]
    assert event.created_at.tzinfo is UTC
    assert event.created_at.utcoffset().total_seconds() == 0


@pytest.mark.asyncio
async def test_stream_template_admits_only_current_prompt_not_history(monkeypatch):
    event_store = MagicMock()
    event_store.append = AsyncMock()

    class EmptyAgent:
        async def astream_events(self, _inputs, version, **kwargs):
            assert version == "v2"
            if False:
                yield {}

    monkeypatch.setattr(langgraph_runner_module, "build_react_graph", lambda _model, tools, **_kwargs: EmptyAgent())
    runner = LangGraphRunner(
        model_factory=lambda _model: object(),
        event_store=event_store,
    )
    async for _ in runner.stream(
        [TextMessage("human", "historical user turn"), TextMessage("human", "current prompt")],
        RunnerConfig(
            model="fake", system_prompt="", tools=[], context=AgentContext("session-1"),
            template_context=True, admitted_prompt="current prompt",
        ),
    ):
        pass

    admitted = [call.args[0] for call in event_store.append.await_args_list if call.args[0].type == "prompt.admitted"]
    assert [event.payload["message"]["content"] for event in admitted] == ["current prompt"]


@pytest.mark.asyncio
async def test_stream_legacy_without_admitted_prompt_preserves_message_behavior(monkeypatch):
    event_store = MagicMock()
    event_store.append = AsyncMock()

    class EmptyAgent:
        async def astream_events(self, _inputs, version, **kwargs):
            if False:
                yield {}

    monkeypatch.setattr(langgraph_runner_module, "build_react_graph", lambda _model, tools, **_kwargs: EmptyAgent())
    runner = LangGraphRunner(model_factory=lambda _model: object(), event_store=event_store)
    async for _ in runner.stream(
        [TextMessage("human", "legacy historical turn"), TextMessage("human", "legacy current turn")],
        RunnerConfig(model="fake", system_prompt="legacy baseline", tools=[], context=AgentContext("session-legacy")),
    ):
        pass
    admitted = [call.args[0] for call in event_store.append.await_args_list if call.args[0].type == "prompt.admitted"]
    assert [event.payload["message"]["content"] for event in admitted] == [
        "legacy historical turn", "legacy current turn",
    ]


@pytest.mark.asyncio
async def test_runner_fans_in_approval_event_before_blocked_tool_completes(monkeypatch):
    approval_tool = ApprovalAgentTool(timeout_seconds=1)

    class FakeAgent:
        def __init__(self, tools):
            self.tools = tools

        def astream_events(self, _inputs, version, **kwargs):
            assert version == "v2"
            adapted_tool = self.tools[0]

            async def events():
                yield {
                    "event": "on_tool_start",
                    "name": "request_approval",
                    "data": {"input": {"action": "delete file"}},
                    "run_id": "tool-run",
                }
                # G3-a: request_approval now declares a checkpoint-safe schema, so
                # the adapter requires the framework-injected originating
                # tool_call_id (production: InjectedToolCallId via _build_args_schema).
                request_task = asyncio.create_task(
                    adapted_tool._arun(action="delete file", tool_call_id="approval-origin-call")
                )
                while not approval_tool.pending_payloads:
                    await asyncio.sleep(0)
                result = await request_task
                yield {
                    "event": "on_tool_end",
                    "name": "request_approval",
                    "data": {"output": result},
                    "run_id": "tool-run",
                }
                yield {"event": "on_chain_end", "name": "LangGraph", "data": {}, "run_id": "graph-run"}

            return events()

    monkeypatch.setattr(
        langgraph_runner_module,
        "build_react_graph",
        lambda _model, tools, **_kwargs: FakeAgent(tools),
    )
    runner = LangGraphRunner(model_factory=lambda _model: object())
    context = AgentContext.empty("session-1")
    context.metadata.update({"runId": "run-1", "sessionId": "session-1", "workspaceId": "workspace-1"})

    received = []
    async for event in runner.stream(
        [TextMessage(role="human", content="delete the file")],
        RunnerConfig(model="fake", system_prompt="", tools=[approval_tool], context=context),
    ):
        received.append(event)
        if event.type == "approval_request":
            approval_tool.resolve_approval(event.data["requestId"], True)

    types = [event.type for event in received]
    # 审批原语的 tool_call/tool_result 事件被抑制（其正规记录 =
    # 审批项），只保留 approval_request 事件本身；"先于工具放行"的语义由
    # approval_request 出现即代表阻塞成立来保证。
    assert "approval_request" in types
    assert "tool_result" not in types
    assert received[types.index("approval_request")].data["runId"] == "run-1"


def test_system_messages_inject_baseline_and_append_epoch_summary():
    """Baseline is never compressed; summary appends."""
    runner = LangGraphRunner(model_factory=lambda _model: create_llm())
    config = RunnerConfig(model="mock", system_prompt="BASELINE-INSTRUCTIONS", tools=[])
    context = AgentContext(
        aggregate_id="session-1",
        epoch=ContextEpoch(
            epoch_id="epoch-1",
            baseline_hash="hash-1",
            system_messages=["Conversation summary of compacted history:", "SUMMARY"],
        ),
    )

    messages = runner._build_system_messages(config, context)

    assert [m.content for m in messages] == [
        "BASELINE-INSTRUCTIONS",
        # L1b env always present (semi-trusted facts).
        next(m.content for m in messages if "Workspace environment" in m.content),
        "Conversation summary of compacted history:",
        "SUMMARY",
    ]


def test_system_messages_without_epoch_only_baseline():
    runner = LangGraphRunner(model_factory=lambda _model: create_llm())
    config = RunnerConfig(model="mock", system_prompt="BASELINE", tools=[])

    messages = runner._build_system_messages(config, AgentContext.empty("s"))

    assert messages[0].content == "BASELINE"
    assert any("Workspace environment" in m.content for m in messages)


def test_system_messages_warn_when_baseline_missing_with_summary():
    runner = LangGraphRunner(model_factory=lambda _model: create_llm())
    config = RunnerConfig(model="mock", system_prompt="", tools=[])
    context = AgentContext.empty("s").set_epoch(
        ContextEpoch(epoch_id="e", baseline_hash="h", system_messages=["SUMMARY"])
    )

    with patch.object(langgraph_runner_module.logger, "warning") as warn:
        messages = runner._build_system_messages(config, context)

    contents = [m.content for m in messages]
    assert "SUMMARY" in contents
    assert any("Workspace environment" in c for c in contents)
    assert warn.called


# ── provider transport telemetry 合流（sink queue → SSE 流） ───────────────────


def _end_snapshot(next_nodes: tuple[str, ...], *, step: int, checkpoint_id: str) -> SimpleNamespace:
    return SimpleNamespace(
        next=next_nodes,
        values={"messages": []},
        metadata={"step": step},
        config={"configurable": {"checkpoint_id": checkpoint_id}},
    )


class _GraphEndAgent:
    """Fake graph that ends normally and serves canned `aget_state` reads."""

    def __init__(self, states: list[SimpleNamespace]) -> None:
        self._states = states
        self.reads = 0

    def astream_events(self, _inputs, version, **kwargs):
        async def events():
            yield {"event": "on_chain_end", "name": "LangGraph", "data": {}, "run_id": "graph-run"}

        return events()

    async def aget_state(self, _config):
        self.reads += 1
        return self._states[min(self.reads - 1, len(self._states) - 1)]


@pytest.mark.asyncio
async def test_runner_completes_when_checkpoint_store_refused_state(monkeypatch):
    """真跑 c14fb4d1：tool_search 之后 saver 拒绝 checkpoint，旧状态仍是 next=("model",)。"""

    agent = _GraphEndAgent([_end_snapshot(("model",), step=1, checkpoint_id="cp-prerun")])
    monkeypatch.setattr(langgraph_runner_module, "build_react_graph", lambda _model, _tools, **_kwargs: agent)
    runner = LangGraphRunner(model_factory=lambda _name: object())
    config = RunnerConfig(
        model="fake",
        system_prompt="",
        tools=[FakeTool("spawn_agent")],
        checkpoint_saver=SimpleNamespace(thread_id="thread-1", _unsafe_state_seen=asyncio.Event()),
    )
    config.checkpoint_saver._unsafe_state_seen.set()

    events = [event async for event in runner.stream([TextMessage("human", "hi")], config)]

    assert agent.reads == 0
    assert not [event for event in events if event.type == "error"]
    assert len([event for event in events if event.type == "done"]) == 1


@pytest.mark.asyncio
async def test_runner_fails_closed_when_checkpoint_stays_parked(monkeypatch):
    """checkpoint 可写却停在非 barrier 节点：仍然必须失败。"""

    agent = _GraphEndAgent([_end_snapshot(("tools",), step=1, checkpoint_id="cp-parked")])
    monkeypatch.setattr(langgraph_runner_module, "build_react_graph", lambda _model, _tools, **_kwargs: agent)
    runner = LangGraphRunner(model_factory=lambda _name: object())
    config = RunnerConfig(
        model="fake",
        system_prompt="",
        tools=[FakeTool("spawn_agent")],
        checkpoint_saver=SimpleNamespace(thread_id="thread-1", _unsafe_state_seen=asyncio.Event()),
    )

    events = [event async for event in runner.stream([TextMessage("human", "hi")], config)]

    assert [event for event in events if event.type == "error"]
    assert not [event for event in events if event.type == "done"]


@pytest.mark.asyncio
async def test_runner_keeps_spawn_barrier_as_suspension(monkeypatch):
    """真 spawn 挂起仍是 suspended，不能被当成正常结束。"""

    agent = _GraphEndAgent(
        [_end_snapshot(("spawn_barrier.before_model",), step=2, checkpoint_id="cp-barrier")]
    )
    monkeypatch.setattr(langgraph_runner_module, "build_react_graph", lambda _model, _tools, **_kwargs: agent)
    runner = LangGraphRunner(model_factory=lambda _name: object())
    config = RunnerConfig(
        model="fake",
        system_prompt="",
        tools=[FakeTool("spawn_agent")],
        checkpoint_saver=SimpleNamespace(thread_id="thread-1", _unsafe_state_seen=asyncio.Event()),
    )

    events = [event async for event in runner.stream([TextMessage("human", "hi")], config)]

    assert not [event for event in events if event.type == "error"]
    assert not [event for event in events if event.type == "done"]


@pytest.mark.asyncio
async def test_runner_fans_transport_events_into_stream_before_done(monkeypatch):
    transport_events: asyncio.Queue[AgentEvent] = asyncio.Queue()

    class FakeAgent:
        def astream_events(self, _inputs, version, **kwargs):
            assert version == "v2"

            async def events():
                # The sender's collector fills the queue mid-run; progress and
                # the terminal summary arrive as one burst.
                transport_events.put_nowait(
                    AgentEvent(type="transport_progress", data={"stage": "attempt_started", "seq": 1})
                )
                transport_events.put_nowait(
                    AgentEvent(type="transport_progress", data={"stage": "attempt_finished", "seq": 1})
                )
                transport_events.put_nowait(
                    AgentEvent(type="transport_attempt", data={"outcome": "success", "seq": 1})
                )
                yield {"event": "on_chain_end", "name": "LangGraph", "data": {}, "run_id": "graph-run"}

            return events()

    monkeypatch.setattr(langgraph_runner_module, "build_react_graph", lambda _model, tools, **_kwargs: FakeAgent())
    runner = LangGraphRunner(model_factory=lambda _model: object())

    received: list[AgentEvent] = []
    async for event in runner.stream(
        [TextMessage(role="human", content="hi")],
        RunnerConfig(model="fake", system_prompt="", tools=[], transport_events=transport_events),
    ):
        received.append(event)

    types = [event.type for event in received]
    assert types.count("transport_progress") == 2
    assert types.count("transport_attempt") == 1
    assert types.count("done") == 1
    # The attempt terminal fans in ahead of the run-closing raw events.
    assert types.index("transport_attempt") < types.index("done")
    assert types.index("transport_attempt") < types.index("usage")
    # Ordering inside the burst is preserved end-to-end.
    assert types.index("transport_progress") < types.index("transport_attempt")


@pytest.mark.asyncio
async def test_runner_flushes_pending_transport_events_on_cancel(monkeypatch):
    transport_events: asyncio.Queue[AgentEvent] = asyncio.Queue()
    cancel_event = asyncio.Event()

    class FakeAgent:
        def astream_events(self, _inputs, version, **kwargs):
            async def events():
                # The in-flight attempt aborts; its terminal lands while the raw
                # stream is still being torn down by the cancellation.
                transport_events.put_nowait(
                    AgentEvent(type="transport_attempt", data={"outcome": "aborted", "seq": 1})
                )
                cancel_event.set()
                await asyncio.sleep(5)
                raise AssertionError("cancel_event must interrupt the run")  # pragma: no cover
                yield {}  # pragma: no cover  (keeps this an async generator)

            return events()

    monkeypatch.setattr(langgraph_runner_module, "build_react_graph", lambda _model, tools, **_kwargs: FakeAgent())
    runner = LangGraphRunner(model_factory=lambda _model: object())

    received: list[AgentEvent] = []
    async for event in runner.stream(
        [TextMessage(role="human", content="hi")],
        RunnerConfig(
            model="fake",
            system_prompt="",
            tools=[],
            cancel_event=cancel_event,
            transport_events=transport_events,
        ),
    ):
        received.append(event)

    types = [event.type for event in received]
    assert types.count("transport_attempt") == 1
    assert any(event.type == "error" and event.data.get("code") == "cancelled" for event in received)
    # The flushed attempt terminal precedes the run-closing error/usage events.
    assert types.index("transport_attempt") < types.index("error")
    assert types.index("transport_attempt") < types.index("usage")
