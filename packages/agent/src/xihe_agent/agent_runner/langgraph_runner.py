"""LangGraph-based AgentRunner implementation."""

import asyncio
from collections.abc import AsyncIterator
from datetime import UTC, datetime
from typing import Any
from uuid import uuid4

from langchain_core.tools import BaseTool
from loguru import logger

from xihe_agent import event_keys as event_key
from xihe_agent.adapters.approval_tool import APPROVAL_EVENT_SINK_KEY, ApprovalTerminalError
from xihe_agent.adapters.sse_adapter import LangGraphEventAdapter
from xihe_agent.adapters.user_question_tool import USER_QUESTION_EVENT_SINK_KEY
from xihe_agent.agent_runner.conditional_faces import attach_conditional_faces
from xihe_agent.agent_runner.credential_handoff import RunScopedCredentialHandoff
from xihe_agent.agent_runner.graph_builder import build_react_graph
from xihe_agent.agent_runner.langgraph_support import (
    DEFAULT_PRUNE_WINDOW_CHARS,  # noqa: F401  re-export
    KEEP_RECENT_TAIL,  # noqa: F401  re-export
    MASK_PLACEHOLDER,  # noqa: F401  re-export
    MISSING_TOOL_RESULT_CONTENT,  # noqa: F401  re-export
    TOOL_RESULT_MASK_CHARS,  # noqa: F401  re-export
    LangGraphRunnerSupport,
    PruneResult,  # noqa: F401  re-export
    PruneTombstone,  # noqa: F401  re-export
    _align_truncation_start,  # noqa: F401  re-export
    _attach_terminal_truncation,
    _content_head_tail,  # noqa: F401  re-export
    _langchain_tool_status,  # noqa: F401  re-export
    _mask_history_tool_results,  # noqa: F401  re-export
    _render_env_block,  # noqa: F401  re-export
    prune_history_tool_results,  # noqa: F401  re-export
    to_langchain_messages,  # noqa: F401  re-export
)
from xihe_agent.agent_runner.runner_budget import _budget_charge, _exceeded_budget_dimension
from xihe_agent.agent_runner.runner_outcome import (
    budget_terminal_events,
    error_event_for_api_request,
    error_event_for_approval,
    error_event_for_exception,
    finish_after_barrier,
    persist_assistant_reply,
    release_run_bindings,
    should_persist_assistant_reply,
)
from xihe_agent.agent_runner.runner_setup import (
    ASSEMBLY_FUSE_LIMIT,  # noqa: F401  re-export
    _to_langchain_messages,  # noqa: F401  re-export
    assemble_history,
    build_stream_plan,
    prepare_model_and_tools,
    resolve_run_mode,
)
from xihe_agent.agent_runner.spawn_join import (
    SPAWN_BARRIER_NODE_NAME,  # noqa: F401  re-export
    SPAWN_TOOL_NAME,
    SpawnJoinBarrier,
    SpawnJoinError,  # noqa: F401  re-export
    _checkpoint_unavailable,  # noqa: F401  re-export
    plan_child_result_messages,  # noqa: F401  re-export
    validate_child_results,  # noqa: F401  re-export
)
from xihe_agent.agent_runner.tool_adapter import (
    EVENT_STORE_FAILURES_KEY,  # noqa: F401  re-export
    LCToolAdapter,
    _raise_if_event_store_failed,
    _record_event_store_failure,  # noqa: F401  re-export
    _run_correlation,  # noqa: F401  re-export
)
from xihe_agent.context.loop_detection import LOOP_WINDOW_KEY, NO_PROGRESS_SIGNAL_KEY, LoopObservationWindow
from xihe_agent.interfaces.agent_runner import AgentEvent, AgentRunner, RunBudget, RunnerConfig
from xihe_agent.interfaces.context import AgentContext
from xihe_agent.interfaces.event_adapter import EventAdapter
from xihe_agent.interfaces.event_store import EventStore
from xihe_agent.interfaces.message import Message, TextMessage
from xihe_agent.interfaces.tool import BaseAgentTool
from xihe_agent.interfaces.usage import RunUsage
from xihe_agent.llm.api_request import ApiRequestError


class LangGraphRunner(LangGraphRunnerSupport, AgentRunner):
    """AgentRunner backed by LangGraph `create_react_agent`."""

    def __init__(
        self,
        model_factory,
        event_store: EventStore | None = None,
        event_adapter: EventAdapter | None = None,
    ):
        self._model_factory = model_factory
        self._event_store = event_store
        # Names of locally executed (non-gateway-routed) tools, which is what the
        # event origin check keys on. approval and ask_user are control-flow
        # primitives; image generation runs entirely in CP and has no local face.
        self._event_adapter = event_adapter or LangGraphEventAdapter(
            local_tool_names={"request_approval", "ask_user"}
        )

    async def stream(
        self,
        messages: list[Message],
        config: RunnerConfig,
    ) -> AsyncIterator[AgentEvent]:
        context = config.context or AgentContext.empty(aggregate_id=str(uuid4()))
        continuation = config.continuation
        continuation_mode, child_results = await resolve_run_mode(config, context, continuation)
        prompt_events = (
            [TextMessage(role="human", content=config.admitted_prompt)]
            if config.admitted_prompt is not None
            else messages
        )
        if continuation_mode != "resume_pending":
            await self._append_prompt_admitted(prompt_events, context)

        usage = RunUsage(budget_accounting=(config.budget.budget_accounting if config.budget else "growth"))
        # Approvals and user questions are both human waits; they share the
        # pause/boundary mechanism below but keep their own event types and their own
        # waiters, so each sink only ever publishes its own canonical event and the
        # wait path never branches on "is this an approval".
        human_wait_events: asyncio.Queue[AgentEvent] = asyncio.Queue()

        async def publish_human_wait(event: AgentEvent) -> None:
            await human_wait_events.put(event)

        async def publish_approval(payload: dict[str, Any]) -> None:
            await publish_human_wait(
                AgentEvent(type=event_key.APPROVAL_REQUEST.key, data=payload)
            )

        async def publish_user_question(payload: dict[str, Any]) -> None:
            # AgentEvent types follow `domain_past_verb`; the durable question itself
            # stays in the user_questions table, so this name is only the event.
            await publish_human_wait(
                AgentEvent(type=event_key.SESSION_QUESTION_ASKED.key, data=payload)
            )

        context.metadata[APPROVAL_EVENT_SINK_KEY] = publish_approval
        context.metadata[USER_QUESTION_EVENT_SINK_KEY] = publish_user_question
        # CP-owned conditional faces are attached here as a safety net for callers
        # that hand the runner their own table; api/chat.py attaches the same faces
        # at the assembly point, which is the table the provider request is built
        # from. attach_conditional_faces deduplicates by spec name, so the two call
        # sites cannot double-list a face and the graph table can never be wider
        # than the request.
        run_tool_faces: list[BaseAgentTool] = attach_conditional_faces(context, config.tools)
        # A spawn-capable run installs the before-model barrier so a successful spawn
        # pauses the parent after its tool batch. Without a checkpoint saver there is
        # nothing to resume, so such a run keeps its normal shape instead of parking
        # itself un-resumably.
        spawn_barrier = (
            config.checkpoint_saver is not None
            and any(face.spec.name == SPAWN_TOOL_NAME for face in run_tool_faces)
        )
        # Provider transport telemetry arrives on the caller-owned queue (the
        # model's collector sink is bound at construction); the loop below fans it
        # into the same ordered event stream. ``transport_task`` is pre-bound so the
        # terminal flush never trips over an early failure.
        transport_events = config.transport_events
        transport_task: asyncio.Task[AgentEvent] | None = None
        # Per-Run observation window: CP-resolved thresholds and exempt set. Tier-1
        # admission happens in the tool adapter; tier-2 returns through
        # NO_PROGRESS_SIGNAL_KEY.
        context.metadata[LOOP_WINDOW_KEY] = LoopObservationWindow(config.loop, config.loop_exempt_tools)

        credential_handoff = RunScopedCredentialHandoff()
        model, tools = prepare_model_and_tools(
            runner=self,
            config=config,
            context=context,
            credential_handoff=credential_handoff,
            run_tool_faces=run_tool_faces,
        )
        langchain_messages = await assemble_history(
            runner=self, config=config, context=context, messages=messages
        )

        # The chat runner builds its graph through `graph_builder`, the single owner
        # of `create_react_agent`; no name or system_prompt is passed so graph
        # behavior stays unchanged. The call stays in this module on purpose: the
        # test lanes substitute `build_react_graph` here.
        agent = build_react_graph(
            model,
            tools,
            checkpointer=config.checkpoint_saver,
            middleware=[SpawnJoinBarrier(config.checkpoint_saver)] if spawn_barrier else None,
        )

        # Cumulative budget (CP-resolved; 0 = dimension off).
        budget = config.budget or RunBudget()
        budget_dimension = ""
        llm_calls = 0
        paused_seconds = 0.0
        pause_started_at: datetime | None = None
        budget_started_at = datetime.now(UTC)
        inputs, stream_config = await build_stream_plan(
            agent=agent,
            config=config,
            budget=budget,
            langchain_messages=langchain_messages,
            continuation=continuation,
            continuation_mode=continuation_mode,
            child_results=child_results,
        )
        seen_tool_ids: set[str] = set()
        cancel_event = config.cancel_event
        cancelled = False
        suspended = False
        failed = False
        assistant_parts: list[str] = []

        # One pass: the spawn barrier pauses inside the graph (before the next model call);
        # there is no runner-side re-entry to a static breakpoint.
        pass_inputs: Any = inputs
        pass_config = stream_config
        try:
            if agent is None:
                raise RuntimeError("failed to build the LangGraph agent graph")
            while True:
                done_event: AgentEvent | None = None
                raw_stream = agent.astream_events(pass_inputs, version="v2", config=pass_config).__aiter__()
                # ensure_future accepts the Awaitable returned by __anext__ (typeshed
                # types it as Awaitable, not Coroutine; asyncio still schedules it).
                raw_task: asyncio.Future[Any] = asyncio.ensure_future(raw_stream.__anext__())
                human_wait_task = asyncio.create_task(human_wait_events.get())
                transport_task = (
                    asyncio.create_task(transport_events.get()) if transport_events is not None else None
                )
                cancel_wait_task: asyncio.Task[bool] | None = (
                    asyncio.create_task(cancel_event.wait()) if cancel_event is not None else None
                )
                try:
                    while True:
                        wait_set: set[asyncio.Future[Any]] = {raw_task, human_wait_task}
                        if transport_task is not None:
                            wait_set.add(transport_task)
                        if cancel_wait_task is not None:
                            wait_set.add(cancel_wait_task)
                        completed, _ = await asyncio.wait(
                            wait_set,
                            return_when=asyncio.FIRST_COMPLETED,
                        )
                        # Cancel wins over in-flight tokens and tools, so a hung MCP
                        # tool or stream cannot keep the run alive.
                        if cancel_wait_task is not None and cancel_wait_task in completed:
                            cancelled = True
                            logger.info("LangGraph stream cancelled via cancel_event")
                            break
                        if human_wait_task in completed:
                            # The elapsed clock pauses while we wait for a human: the
                            # canonical approval_request and session_question_asked
                            # events arrive through this queue, not the raw stream.
                            pause_started_at = datetime.now(UTC)
                            # A human wait is an intervention boundary: consecutive
                            # counters reset (window history is kept), so an approved
                            # silent retry never counts as a repeat.
                            human_wait_event = human_wait_task.result()
                            window = context.metadata.get(LOOP_WINDOW_KEY)
                            if isinstance(window, LoopObservationWindow):
                                window.mark_boundary(human_wait_event.type)
                            yield human_wait_event
                            human_wait_task = asyncio.create_task(human_wait_events.get())
                        if transport_task is not None and transport_task in completed:
                            # Fan the telemetry in as it happens, and drain the burst
                            # (progress and terminal summary arrive back-to-back) so the
                            # attempt terminal stays ahead of the raw events that follow
                            # the model step (usage/done).
                            yield transport_task.result()
                            if transport_events is not None:
                                while not transport_events.empty():
                                    yield transport_events.get_nowait()
                                transport_task = asyncio.create_task(transport_events.get())
                        if raw_task in completed:
                            try:
                                raw_event = raw_task.result()
                            except StopAsyncIteration:
                                break
                            for event in self._translate_raw_event(raw_event, seen_tool_ids, usage):
                                if event.type == "token" and event.data.get("hint") != "reasoning":
                                    content = event.data.get("content")
                                    if isinstance(content, str):
                                        assistant_parts.append(content)
                                # Count, then check the budget. Approval and human waits
                                # pause the elapsed clock, because waiting for a person
                                # is not "running away".
                                now = datetime.now(UTC)
                                if pause_started_at is not None:
                                    # A raw event arrived → the human wait is over.
                                    paused_seconds += (now - pause_started_at).total_seconds()
                                    pause_started_at = None
                                if event.type == "llm_usage":
                                    # 1 turn = 1 LLM call. The counter advances when the
                                    # call's usage lands, not on the turn's first token,
                                    # so a max_turns check never fires mid-turn and
                                    # maxTokens sees the finalized total instead of a
                                    # pre-usage zero.
                                    llm_calls += 1
                                    budget_dimension = _exceeded_budget_dimension(
                                        budget,
                                        llm_calls=llm_calls,
                                        total_tokens=_budget_charge(usage),
                                        elapsed_seconds=(now - budget_started_at).total_seconds() - paused_seconds,
                                    )
                                elif event.type == "done":
                                    # The elapsed dimension can trip at the run's
                                    # natural end (no usage event needed).
                                    budget_dimension = _exceeded_budget_dimension(
                                        budget,
                                        llm_calls=llm_calls,
                                        total_tokens=_budget_charge(usage),
                                        elapsed_seconds=(now - budget_started_at).total_seconds() - paused_seconds,
                                    )
                                terminal_event = _attach_terminal_truncation(
                                    event, config.agent_context_truncation
                                )
                                if spawn_barrier and event.type == "done":
                                    # A static breakpoint still closes the root chain. Hold the
                                    # terminal event until the checkpoint says whether this was a
                                    # real end, a loop continuation, or a spawn suspension.
                                    done_event = terminal_event
                                    continue
                                yield terminal_event
                            if budget_dimension:
                                logger.info(
                                    "Run budget exhausted: dimension={} llmCalls={} budgetConsumed={} realTokens={} accounting={}",
                                    budget_dimension,
                                    llm_calls,
                                    usage.budget_consumed,
                                    usage.total_tokens,
                                    usage.budget_accounting,
                                )
                                break
                            if context.metadata.get(NO_PROGRESS_SIGNAL_KEY):
                                # Tier-2 escalation from the observation window: stop
                                # the stream. The finally block converges RUN_NO_PROGRESS
                                # through the same {stop, interrupt} error-event pipe, so
                                # no new state is introduced.
                                break
                            raw_task = asyncio.ensure_future(raw_stream.__anext__())
                finally:
                    for task in (raw_task, human_wait_task, cancel_wait_task, transport_task):
                        if task is not None and not task.done():
                            task.cancel()
                    join_tasks = [task for task in (raw_task, human_wait_task, transport_task) if task is not None]
                    await asyncio.gather(*join_tasks, return_exceptions=True)
                    if cancel_wait_task is not None:
                        await asyncio.gather(cancel_wait_task, return_exceptions=True)
                    aclose = getattr(raw_stream, "aclose", None)
                    if aclose is not None:
                        await aclose()

                done_event, still_suspended = await finish_after_barrier(
                    agent=agent,
                    config=config,
                    context=context,
                    stream_config=stream_config,
                    done_event=done_event,
                    spawn_barrier=spawn_barrier,
                    cancelled=cancelled,
                    failed=failed,
                    budget_dimension=budget_dimension,
                )
                suspended = suspended or still_suspended
                if done_event is not None:
                    yield done_event
                break
        except ApprovalTerminalError as e:
            failed = True
            yield error_event_for_approval(e)
        except ApiRequestError as e:
            failed = True
            yield error_event_for_api_request(e, context)
        except Exception as e:
            failed = True
            yield error_event_for_exception(e, context)
        finally:
            credential_handoff.clear()
            # Flush telemetry left over by teardown (for example the sender's aborted
            # terminal on cancel) so the CP durable relay always reads the attempt
            # terminal before usage/done close the stream. An event the pending fan-in
            # task already pulled is recovered from its result first; it is older than
            # anything still queued.
            if transport_events is not None:
                if transport_task is not None and transport_task.done() and not transport_task.cancelled():
                    yield transport_task.result()
                while not transport_events.empty():
                    yield transport_events.get_nowait()
            release_run_bindings(context)
            usage.finish()
            no_progress_signal = str(context.metadata.pop(NO_PROGRESS_SIGNAL_KEY, "") or "")
            if should_persist_assistant_reply(
                cancelled=cancelled,
                suspended=suspended,
                failed=failed,
                budget_dimension=budget_dimension,
                no_progress_signal=no_progress_signal,
                assistant_parts=assistant_parts,
                model=model,
                event_store=self._event_store,
            ):
                reply_event = await persist_assistant_reply(
                    event_store=self._event_store,
                    context=context,
                    model=model,
                    config=config,
                    assistant_parts=assistant_parts,
                )
                if reply_event is not None:
                    yield reply_event
            for terminal_event in budget_terminal_events(
                budget_dimension=budget_dimension,
                no_progress_signal=no_progress_signal,
                cancelled=cancelled,
                usage=usage,
            ):
                yield terminal_event

        # Required prompt/assistant/tool appends that failed (including ones a
        # downstream framework absorbed) converge the run to failure — never a
        # context-less success.
        _raise_if_event_store_failed(context)

    async def create_agent(
        self,
        tools: list[BaseAgentTool],
        config: RunnerConfig,
    ) -> str:
        return str(uuid4())

    def _adapt_tool(
        self,
        tool: BaseAgentTool,
        context: AgentContext,
        credential_handoff: RunScopedCredentialHandoff | None = None,
    ) -> BaseTool:
        return LCToolAdapter(tool, context, self._event_store, credential_handoff)
