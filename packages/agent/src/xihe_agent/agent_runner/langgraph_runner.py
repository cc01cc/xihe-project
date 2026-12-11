"""LangGraph-based AgentRunner implementation."""

import asyncio
from collections.abc import AsyncIterator, Sequence
from datetime import UTC, datetime
from typing import Any
from uuid import uuid4

from langchain.agents.middleware import InputAgentState
from langchain_core.messages import (
    AnyMessage,
)
from langchain_core.tools import BaseTool
from langgraph.types import Command
from loguru import logger

from xihe_agent import event_keys as event_key
from xihe_agent.adapters.approval_tool import APPROVAL_EVENT_SINK_KEY, ApprovalTerminalError
from xihe_agent.adapters.sse_adapter import LangGraphEventAdapter
from xihe_agent.adapters.user_question_tool import USER_QUESTION_EVENT_SINK_KEY
from xihe_agent.agent_runner.conditional_faces import attach_conditional_faces, detach_conditional_faces
from xihe_agent.agent_runner.credential_handoff import RunScopedCredentialHandoff
from xihe_agent.agent_runner.graph_builder import build_react_graph
from xihe_agent.agent_runner.guidance import GuidanceInjectionModel
from xihe_agent.agent_runner.langgraph_support import (
    DEFAULT_PRUNE_WINDOW_CHARS,
    KEEP_RECENT_TAIL,  # noqa: F401  re-export
    MASK_PLACEHOLDER,  # noqa: F401  re-export
    MISSING_TOOL_RESULT_CONTENT,  # noqa: F401  re-export
    TOOL_RESULT_MASK_CHARS,  # noqa: F401  re-export
    LangGraphRunnerSupport,
    PruneResult,  # noqa: F401  re-export
    PruneTombstone,  # noqa: F401  re-export
    _align_truncation_start,
    _attach_terminal_truncation,
    _content_head_tail,  # noqa: F401  re-export
    _langchain_tool_status,  # noqa: F401  re-export
    _mask_history_tool_results,  # noqa: F401  re-export
    _render_env_block,  # noqa: F401  re-export
    prune_history_tool_results,
    to_langchain_messages,
)
from xihe_agent.agent_runner.spawn_join import (
    SPAWN_BARRIER_NODE_NAME,
    SPAWN_TOOL_NAME,
    SpawnJoinBarrier,
    SpawnJoinError,
    _checkpoint_unavailable,
    plan_child_result_messages,
    validate_child_results,
)
from xihe_agent.agent_runner.tool_adapter import (
    EVENT_STORE_FAILURES_KEY,
    LCToolAdapter,
    _raise_if_event_store_failed,
    _record_event_store_failure,
    _run_correlation,
)
from xihe_agent.context.compaction import render_fact_stub
from xihe_agent.context.loop_detection import LOOP_WINDOW_KEY, NO_PROGRESS_SIGNAL_KEY, LoopObservationWindow
from xihe_agent.interfaces.agent_runner import AgentEvent, AgentRunner, RunBudget, RunnerConfig
from xihe_agent.interfaces.context import AgentContext
from xihe_agent.interfaces.event import Event
from xihe_agent.interfaces.event_adapter import EventAdapter
from xihe_agent.interfaces.event_store import EventStore
from xihe_agent.interfaces.message import Message, TextMessage
from xihe_agent.interfaces.tool import BaseAgentTool
from xihe_agent.interfaces.usage import RunUsage
from xihe_agent.llm.api_request import ApiRequestError
from xihe_agent.llm.error_classification import CONTEXT_OVERFLOW, classify_provider_exception

# PLAN-0381 contract §7: the runner uses the shared history mapper under its
# established private name; this alias is the only production caller.
_to_langchain_messages = to_langchain_messages

# PLAN-0341 T1.2: assembly-layer fuse only — prune is the real governance.
# Truncation must never orphan a tool result (window start lands on a tool
# message → walk back so the preceding call stays paired).
#
# BL-289 / PLAN-0670 M2c — **this is an assembly fuse, NOT the inbound governance cap.**
# `inbound_limits.truncate_for_run` (called by `api/chat.py` *before* the runner) is the governance
# cap: count + bytes over the whole inbound history, newest-kept, WARN'd and reported on the terminal
# payload. `ASSEMBLY_FUSE_LIMIT` bounds only the LangGraph message list the runner assembles, so the
# graph never assembles an unbounded list (and never orphans a tool result). It is intentionally
# tighter (20) and therefore binds the runner's own history first; the inbound cap still binds what
# the process materialised and what `native_history(...)` puts in the provider body (both happen
# before this point). Order: prune → inbound cap → this fuse → token budget. If the fuse ever
# becomes redundant, retire it here rather than lowering the governance cap.
ASSEMBLY_FUSE_LIMIT = 20

# PLAN-294 #17 / PLAN-0341 T1.2: cheapest-first prune of historical tool
# results. Rules (decision #30/#47/#60):
#   - only history OUTSIDE the keep-recent tail is eligible;
#   - eligible tool messages are pruned when byte-identical duplicates of an
#     earlier tool result, longer than TOOL_RESULT_MASK_CHARS, or outside the
#     fixed cumulative prune window (pruneWindowChars);
#   - tool call/result pairing is never broken (adjacency pairs).
# Fixed (non-sliding) cumulative chars of tool-result content to keep.
# Configurable via model-config.pruneWindowChars (T1.6); this is the code default.
# Back-compat alias used by existing unit tests (PLAN-294 surface).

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
        # PLAN-0326 决策 #9：本地（非网关路由）工具名集合——事件 origin 判别的依据。
        # approval / ask_user 是控制流原语；图像生成已收口到 CP，不再有本地执行面。
        self._event_adapter = event_adapter or LangGraphEventAdapter(
            local_tool_names={"request_approval", "ask_user"}
        )

    async def stream(
        self,
        messages: list[Message],
        config: RunnerConfig,
    ) -> AsyncIterator[AgentEvent]:
        context = config.context or AgentContext.empty(aggregate_id=str(uuid4()))
        # PLAN-0410 T2.3: the prompt is assembled ONLY from the branch CP gave
        # this run — a config/context branch mismatch fails closed instead of
        # silently building a prompt from a different path.
        config_branch = (getattr(config, "branch_id", "") or "").strip()
        context_branch = (context.branch_id or "").strip()
        if config_branch and context_branch and config_branch != context_branch:
            raise RuntimeError(
                f"runner branch {config_branch} does not match the CP-given context branch {context_branch}"
            )
        continuation = config.continuation
        continuation_mode: str | None = None
        child_results: list[dict[str, Any]] | None = None
        if continuation is not None:
            if not isinstance(continuation, dict):
                raise RuntimeError("continuation metadata is invalid")
            continuation_mode = continuation.get("mode")
            if continuation_mode not in {"resume_pending", "append_user_turn"}:
                raise RuntimeError("continuation mode is invalid")
            saver = config.checkpoint_saver
            preflight = getattr(saver, "preflight_completed_tool_calls", None)
            if not callable(preflight):
                raise RuntimeError("continuation checkpoint preflight is unavailable")
            trace = getattr(saver, "trace_metadata", {})
            if (
                getattr(saver, "thread_id", None) != continuation.get("threadId")
                or getattr(saver, "lineage_id", None) != continuation.get("lineageId")
                or not isinstance(trace, dict)
                or trace.get("sourceRunId") != continuation.get("sourceRunId")
                or trace.get("branchId") != continuation.get("branchId")
            ):
                raise RuntimeError("continuation checkpoint lineage does not match CP admission")
            await preflight(
                checkpoint_id=continuation.get("checkpointId"),
                completed_tool_call_ids=continuation.get("completedToolCallIds", []),
                event_sequence=continuation.get("eventSequence"),
            )
            if continuation_mode == "resume_pending" and config.admitted_prompt is not None:
                raise RuntimeError("resume_pending cannot append a user prompt")
            if continuation_mode == "append_user_turn" and not config.admitted_prompt:
                raise RuntimeError("append_user_turn requires one admitted user prompt")
            if continuation_mode == "resume_pending" and continuation is not None and "childResults" in continuation:
                try:
                    child_results = validate_child_results(continuation.get("childResults"))
                except SpawnJoinError as exc:
                    raise RuntimeError("continuation childResults are invalid") from exc
        prompt_events = (
            [TextMessage(role="human", content=config.admitted_prompt)]
            if config.admitted_prompt is not None
            else messages
        )
        if continuation_mode != "resume_pending":
            await self._append_prompt_admitted(prompt_events, context)

        usage = RunUsage(budget_accounting=(config.budget.budget_accounting if config.budget else "growth"))
        # PLAN-0660 M5-C: approvals and user questions are both human waits; they share the
        # pause/boundary mechanism below but keep their own event types and their own waiters
        # (each sink only ever publishes its own canonical event — no "is this an approval?"
        # branching anywhere in the wait path).
        human_wait_events: asyncio.Queue[AgentEvent] = asyncio.Queue()

        async def publish_human_wait(event: AgentEvent) -> None:
            await human_wait_events.put(event)

        async def publish_approval(payload: dict[str, Any]) -> None:
            await publish_human_wait(
                AgentEvent(type=event_key.APPROVAL_REQUEST.key, data=payload)
            )

        async def publish_user_question(payload: dict[str, Any]) -> None:
            # BL-303 naming: AgentEvent types must be `domain_past_verb`; the durable question
            # itself stays in `user_questions` (V128) — only this event name changed.
            await publish_human_wait(
                AgentEvent(type=event_key.SESSION_QUESTION_ASKED.key, data=payload)
            )

        context.metadata[APPROVAL_EVENT_SINK_KEY] = publish_approval
        context.metadata[USER_QUESTION_EVENT_SINK_KEY] = publish_user_question
        # task-82 (D-1884): the CP-owned conditional faces are granted here only as a safety
        # net for callers that hand the runner their own table; api/chat.py attaches the same
        # faces at the assembly point, which is the table the provider request is built from.
        # attach_conditional_faces deduplicates by spec name, so the two call sites cannot
        # double-list a face and the graph table can never again be wider than the request.
        run_tool_faces: list[BaseAgentTool] = attach_conditional_faces(context, config.tools)
        # task-2274: a spawn-capable run installs the before-model barrier so a successful
        # spawn pauses the parent after tools. Without a checkpoint saver there is nothing
        # to resume, so the run keeps its pre-2274 shape instead of stranding itself.
        spawn_barrier = (
            config.checkpoint_saver is not None
            and any(face.spec.name == SPAWN_TOOL_NAME for face in run_tool_faces)
        )
        # PLAN-0508: provider transport telemetry arrives on the caller-owned
        # queue (the model's collector sink is bound at construction); the loop
        # below fans it into the same ordered event stream. ``transport_task`` is
        # pre-bound so the terminal flush never trips over an early failure.
        transport_events = config.transport_events
        transport_task: asyncio.Task[AgentEvent] | None = None
        # PLAN-0493 T2.1/T2.2: per-Run observation window (CP-resolved thresholds
        # and exempt set; tier-1 admission in the tool adapter, tier-2 returns
        # through NO_PROGRESS_SIGNAL_KEY).
        context.metadata[LOOP_WINDOW_KEY] = LoopObservationWindow(config.loop, config.loop_exempt_tools)

        credential_handoff = RunScopedCredentialHandoff()
        model = self._model_factory(config.model)
        # PLAN-0529: wrap the model with Guidance pre-injection when a consumer
        # is wired (chat dispatch with a runId). The wrapper's invocation moment
        # IS the frozen consumption point: the previous tool batch fully
        # resolved and this planning step has not produced anything yet.
        if config.guidance is not None:
            model = GuidanceInjectionModel(consumer=config.guidance, inner=model)
        handoff_setter = getattr(model, "set_credential_handoff", None)
        if callable(handoff_setter):
            handoff_setter(credential_handoff)
        tools = [self._adapt_tool(t, context, credential_handoff) for t in run_tool_faces]
        # 可观测（task-40 §3 第二批）：模型报「我没有工具」时，这条读数是唯一能分清
        # 「工具没进表」与「工具进了表但模型没调」的东西 —— 两者的修法完全相反。
        logger.info(
            "[LIFECYCLE] service=agent event=run_tool_table runId={} count={} names={}",
            context.metadata.get("runId"),
            len(run_tool_faces),
            ",".join(sorted(t.spec.name for t in run_tool_faces)),
        )

        # PLAN-294 M1 (decision #1): the projection snapshot is the canonical
        # conversation history (compaction already applied by CP). The caller's
        # `messages` list carries only the current turn's prompt; historical
        # turns come from the snapshot so multi-turn context reaches the LLM.
        history: Sequence[Message] = [] if config.template_context else list(context.messages)
        # PLAN-0341 T1.2: assembly fuse only — never orphan a tool result.
        # Rule: the inbound cap (api/chat.py) is the governance layer; this fuse is
        # the binding limit for the runner's own history (see the constant's comment).
        if len(history) > ASSEMBLY_FUSE_LIMIT:
            fuse_start = _align_truncation_start(history, ASSEMBLY_FUSE_LIMIT)
            logger.debug(
                "event=agent_history_fuse_applied kept={} dropped={} limit={}",
                len(history) - fuse_start,
                fuse_start,
                ASSEMBLY_FUSE_LIMIT,
            )
            history = history[fuse_start:]
        # PLAN-0341 T1.2: prune is the real shrinkage; emit tombstones as
        # durable facts so replay cannot resurrect pruned content.
        # task-110: 'contextCompaction=off' is a real rollback switch, so the
        # assembly-fuse prune obeys it too. 'budget'/'overflow' both prune here:
        # ASSEMBLY_FUSE_LIMIT has already bounded this list, so the token trigger
        # lives at the production truncation point (api/chat.py).
        prune_result = None
        if getattr(config, "compaction_mode", "overflow") != "off":
            prune_result = prune_history_tool_results(
                history,
                prune_window_chars=getattr(config, "prune_window_chars", DEFAULT_PRUNE_WINDOW_CHARS),
                fact_stub=render_fact_stub,
            )
            history = prune_result.messages
        if prune_result is not None and prune_result.tombstones:
            await self._append_prune_event(context, prune_result.tombstones)
        assembled = list(messages) if config.template_context else [*history, *messages]

        system_messages = [] if config.template_context else self._build_system_messages(config, context)
        langchain_messages: list[AnyMessage | dict[str, Any]] = [*system_messages]
        langchain_messages.extend(_to_langchain_messages(assembled))

        # PLAN-0492 T1.2: the chat runner builds its graph through
        # `graph_builder` (the single owner of `create_react_agent`); no
        # name/system_prompt is passed so graph behavior stays identical.
        agent = build_react_graph(
            model,
            tools,
            checkpointer=config.checkpoint_saver,
            middleware=[SpawnJoinBarrier(config.checkpoint_saver)] if spawn_barrier else None,
        )

        inputs: InputAgentState | Command | None = {"messages": langchain_messages}
        if continuation_mode == "resume_pending":
            inputs = None
        seen_tool_ids: set[str] = set()
        cancel_event = config.cancel_event
        cancelled = False
        suspended = False
        failed = False
        assistant_parts: list[str] = []

        # PLAN-0492 T1.3: cumulative budget (CP-resolved; 0 = dimension off).
        budget = config.budget or RunBudget()
        budget_dimension = ""
        llm_calls = 0
        paused_seconds = 0.0
        pause_started_at: datetime | None = None
        budget_started_at = datetime.now(UTC)
        # PLAN-0492 decision #18: keep our budget ahead of the framework's
        # implicit super-step ceiling (default 25 super-steps ≈ 12 LLM calls),
        # so exhaustion converges to a CP terminal instead of GraphRecursionError.
        stream_config: dict[str, Any] = {}
        if budget.max_turns > 0:
            stream_config["recursion_limit"] = 2 * budget.max_turns + 4
        if config.checkpoint_saver is not None:
            thread_id = getattr(config.checkpoint_saver, "thread_id", None)
            if not isinstance(thread_id, str) or not thread_id:
                raise RuntimeError("checkpoint saver thread is unavailable")
            stream_config["configurable"] = {
                "thread_id": thread_id,
                "checkpoint_ns": "",
            }
        if continuation is not None:
            thread_id = getattr(config.checkpoint_saver, "thread_id", None)
            if not isinstance(thread_id, str) or thread_id != continuation.get("threadId"):
                raise RuntimeError("continuation checkpoint thread does not match the CP lineage")
            stream_config["configurable"]["checkpoint_id"] = continuation.get("checkpointId")

        if continuation_mode == "resume_pending":
            if continuation is None:
                raise RuntimeError("continuation metadata is unavailable")
            if agent is None:
                raise RuntimeError("failed to build the LangGraph agent graph")
            snapshot_config = {
                "configurable": {
                    "thread_id": stream_config["configurable"]["thread_id"],
                    "checkpoint_ns": "",
                    "checkpoint_id": continuation.get("checkpointId"),
                }
            }
            snapshot = await agent.aget_state(snapshot_config)
            if snapshot is None:
                raise RuntimeError("continuation checkpoint is unavailable")
            next_nodes = tuple(snapshot.next or ())
            try:
                if child_results is not None:
                    # G0-2b: only the barrier checkpoint (after tools, before the next model
                    # call) is a legal resume point. Anything else would re-run tools or
                    # append a stray result after an assistant turn.
                    if next_nodes != (SPAWN_BARRIER_NODE_NAME,):
                        raise RuntimeError("spawn join requires a post-tools checkpoint")
                    # Validate before the graph runs: a malformed set must surface as a
                    # request-level failure, not an error frame mid-stream.
                    plan_child_result_messages(list((snapshot.values or {}).get("messages") or []), child_results)
                    inputs = Command(resume={"childResults": child_results})
                elif next_nodes == (SPAWN_BARRIER_NODE_NAME,):
                    raise RuntimeError("spawn join continuation requires childResults")
            except SpawnJoinError as exc:
                raise RuntimeError("spawn join childResults do not match the checkpoint") from exc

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
                        # PLAN-290 M0.3: cancel wins over in-flight tokens/tools so a
                        # hung MCP tool or stream cannot keep the run alive.
                        if cancel_wait_task is not None and cancel_wait_task in completed:
                            cancelled = True
                            logger.info("LangGraph stream cancelled via cancel_event")
                            break
                        if human_wait_task in completed:
                            # PLAN-0492 T1.3: the elapsed clock pauses while we wait
                            # for a human (the canonical approval_request / session_question_asked
                            # events arrive through this queue, not the raw stream).
                            pause_started_at = datetime.now(UTC)
                            # PLAN-0493 T2.1: a human wait is an intervention boundary —
                            # consecutive counters reset (window history is kept), so an
                            # authorized/approved silent retry never counts as a repeat (V3).
                            human_wait_event = human_wait_task.result()
                            window = context.metadata.get(LOOP_WINDOW_KEY)
                            if isinstance(window, LoopObservationWindow):
                                window.mark_boundary(human_wait_event.type)
                            yield human_wait_event
                            human_wait_task = asyncio.create_task(human_wait_events.get())
                        if transport_task is not None and transport_task in completed:
                            # PLAN-0508: fan the telemetry in as it happens; drain the
                            # burst (progress + terminal summary arrive back-to-back)
                            # so the attempt terminal stays ahead of the raw events
                            # that follow the model step (usage/done).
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
                                # PLAN-0492 T1.3: count, then check the budget.
                                # Approval/human waits pause the elapsed clock
                                # (waiting for a person is not "running away").
                                now = datetime.now(UTC)
                                if pause_started_at is not None:
                                    # A raw event arrived → the human wait is over.
                                    paused_seconds += (now - pause_started_at).total_seconds()
                                    pause_started_at = None
                                if event.type == "llm_usage":
                                    # 1 turn = 1 LLM call (PLAN-0492 decision #15). The
                                    # counter advances when the call's usage lands — not
                                    # on the turn's first token — so a max_turns check
                                    # never fires mid-turn and maxTokens sees the
                                    # finalized total instead of a pre-usage zero.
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
                                # PLAN-0493 T2.1: tier-2 escalation from the
                                # observation window — stop the stream; the finally
                                # below converges RUN_NO_PROGRESS via the 0492
                                # {stop, interrupt} error-event pipe (no new state).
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

                if (
                    not spawn_barrier
                    or cancelled
                    or failed
                    or budget_dimension
                    or context.metadata.get(NO_PROGRESS_SIGNAL_KEY)
                ):
                    if done_event is not None:
                        yield done_event
                    break
                latest_config = {
                    "configurable": {
                        "thread_id": stream_config["configurable"]["thread_id"],
                        "checkpoint_ns": "",
                    }
                }
                if _checkpoint_unavailable(config.checkpoint_saver):
                    # The saver refused a checkpoint write for this run (a tool result or
                    # channel has no checkpoint-safe projection), so the store still holds
                    # the pre-run checkpoint. Reading it would report next=("model",) and
                    # turn a normally finished run into a false "parked mid-graph" failure
                    # (real run c14fb4d1 after tool_search). Without durable checkpoints the
                    # barrier already fails closed on a real spawn, so a finished stream is
                    # the whole truth this run can have.
                    logger.info(
                        "LangGraph run finished without durable checkpoints: runId={} reason=unsafe_state_seen",
                        context.metadata.get("runId"),
                    )
                    if done_event is not None:
                        yield done_event
                    break
                snapshot = await agent.aget_state(latest_config)
                next_nodes = tuple(snapshot.next or ()) if snapshot is not None else ()
                if next_nodes == (SPAWN_BARRIER_NODE_NAME,):
                    suspended = True
                    logger.info(
                        "LangGraph run suspended after spawn_agent: runId={}",
                        context.metadata.get("runId"),
                    )
                    break
                if next_nodes:
                    # Diagnostic for the end-of-stream state check: the node set alone does not
                    # say whether the graph is parked mid-tool-batch or on a middleware node.
                    last_message = ((snapshot.values or {}).get("messages") or [None])[-1]
                    logger.error(
                        "LangGraph ended with pending nodes: runId={} next={} lastType={} lastToolCalls={}",
                        context.metadata.get("runId"),
                        next_nodes,
                        type(last_message).__name__ if last_message is not None else None,
                        len(getattr(last_message, "tool_calls", None) or ()),
                    )
                    raise RuntimeError("LangGraph run stopped at an unsupported checkpoint")
                if done_event is not None:
                    yield done_event
                break
        except ApprovalTerminalError as e:
            failed = True
            # Approval gate terminations (rejected/expired) are structured
            # terminal outcomes, not stream failures: propagate the code so the
            # SSE relay can emit error(APPROVAL_REJECTED|APPROVAL_EXPIRED).
            logger.info("LangGraph stream terminated by approval gate: code={}", e.code)
            yield AgentEvent(type=event_key.ERROR.key, data={"error": str(e), "code": e.code})
        except ApiRequestError as e:
            failed = True
            # opt(exception=True) attaches the `raise ... from` cause chain
            # (classified ApiRequestError never includes provider body or
            # credentials); the code alone cannot distinguish stream truncation
            # from a pre-send failure (PLAN-0493 T0.2 diagnosis).
            logger.opt(exception=True).warning("API request failed code={}", e.code)
            context.metadata.pop(EVENT_STORE_FAILURES_KEY, None)
            # task-27/Q-45: retryability is part of the classification, not a constant;
            # CONTEXT_OVERFLOW reaches here as a retryable ApiRequestError.
            error_data: dict[str, Any] = {"error": e.code, "code": e.terminal_code, "retryable": e.retryable}
            if e.detail:
                error_data["detail"] = e.detail
            yield AgentEvent(type=event_key.ERROR.key, data=error_data)
        except Exception as e:
            failed = True
            # task-1232 / task-1203: the overflow shape is decided by the shared classifier, not by
            # a vendor exception class. Provider-side overflow must stay a structured terminal
            # outcome (PLAN-294 decision #10): the CP compaction gate consumes CONTEXT_OVERFLOW as
            # the reactive trigger and the retry passes the pre-run gate after compaction. Without
            # this branch the same provider body would surface as an uncaught-looking stream failure.
            overflow = classify_provider_exception(
                status_code=getattr(e, "status_code", None),
                message=str(e),
                error_type=type(e).__name__,
            )
            if overflow.code == CONTEXT_OVERFLOW:
                logger.info("LangGraph stream hit context window overflow: {}", overflow.detail)
                yield AgentEvent(
                    type=event_key.ERROR.key,
                    data={"error": overflow.detail, "code": overflow.code, "retryable": overflow.retryable},
                )
            else:
                # loguru 只认 opt(exception=...)/exception=，旧的 exc_info=e 不进 stacktrace
                # （record.exception 恒为 null），违反「每个 catch 必须有日志 + stacktrace」。
                logger.opt(exception=e).error("LangGraph stream failed")
                # PLAN-0410 T2.3: this error already surfaces as the terminal
                # outcome — drop the failure record so the post-run check below
                # does not re-raise a duplicate of the same failure.
                context.metadata.pop(EVENT_STORE_FAILURES_KEY, None)
                yield AgentEvent(type=event_key.ERROR.key, data={"error": str(e)})
        finally:
            credential_handoff.clear()
            # PLAN-0508: flush telemetry left over by teardown (e.g. the sender's
            # aborted terminal on cancel) so the CP durable relay always reads the
            # attempt terminal before usage/done close the stream. An event the
            # pending fan-in task already pulled is recovered from its result
            # first; it is older than anything still queued.
            if transport_events is not None:
                if transport_task is not None and transport_task.done() and not transport_task.cancelled():
                    yield transport_task.result()
                while not transport_events.empty():
                    yield transport_events.get_nowait()
            context.metadata.pop(APPROVAL_EVENT_SINK_KEY, None)
            context.metadata.pop(USER_QUESTION_EVENT_SINK_KEY, None)
            detach_conditional_faces(context)
            context.metadata.pop(LOOP_WINDOW_KEY, None)
            usage.finish()
            # PLAN-294 M1 (decisions #2/#6): persist the assistant reply into
            # the context event store — the UI-facing messages table (CP side)
            # and the event-sourced projection must share the same history.
            # Only successful, non-cancelled runs carry a durable reply; a
            # budget-exhausted run (PLAN-0492) or a no-progress run (PLAN-0493)
            # is a failure and must not leave a durable reply that makes it
            # look successful.
            no_progress_signal = str(context.metadata.pop(NO_PROGRESS_SIGNAL_KEY, "") or "")
            if (
                not cancelled
                and not suspended
                and not failed
                and not budget_dimension
                and not no_progress_signal
                and (assistant_parts or getattr(model, "native_records", None))
                and self._event_store is not None
            ):
                try:
                    message: dict[str, Any] = {"role": "ai", "content": "".join(assistant_parts)}
                    from xihe_agent.adapters.api_chat_model import ApiChatModel, durable_native_carrier

                    if isinstance(model, ApiChatModel):
                        message.update(durable_native_carrier(model, config.prune_window_chars))
                    persisted = await self._event_store.append(
                        Event(
                            aggregate_id=context.aggregate_id,
                            sequence=0,
                            type=event_key.ASSISTANT_RESPONDED.key,
                            payload={
                                "message": message,
                                "runId": context.metadata.get("runId"),
                            },
                            created_at=datetime.now(UTC),
                            correlation_id=_run_correlation(context),
                        )
                    )
                    if isinstance(getattr(persisted, "sequence", None), int):
                        context.set_latest_sequence(max(context.latest_sequence, persisted.sequence))
                except ApiRequestError as e:
                    logger.warning("Native history persistence rejected code={}", e.terminal_code)
                    error_data = {"error": e.terminal_code, "code": e.terminal_code, "retryable": False}
                    if e.detail:
                        error_data["detail"] = e.detail
                    yield AgentEvent(type=event_key.ERROR.key, data=error_data)
                except Exception as e:
                    # PLAN-0410 T2.3: required assistant event — recorded here,
                    # converged to a failing run by the post-run check below
                    # (raising inside `finally` would mask the original outcome
                    # and break GeneratorExit cleanup).
                    logger.error("Failed to append assistant.responded event: {}", e, exc_info=True)
                    _record_event_store_failure(context, "assistant.responded", e)
            if budget_dimension:
                # PLAN-0492 I1: converge to a CP `failed` terminal carrying the
                # exhausted dimension — never a silent stop or a local success.
                yield AgentEvent(
                    type=event_key.ERROR.key,
                    data={
                        "error": f"Run budget exhausted ({budget_dimension})",
                        "code": "RUN_BUDGET_EXHAUSTED",
                        "dimension": budget_dimension,
                        "retryable": False,
                    },
                )
            elif no_progress_signal:
                # PLAN-0493 I1: tier-2 converges through the same 0492 pipe —
                # a CP `failed` terminal carrying the trigger fact only (the
                # window internals and signatures never cross the wire).
                yield AgentEvent(
                    type=event_key.ERROR.key,
                    data={
                        "error": f"No progress detected ({no_progress_signal})",
                        "code": "RUN_NO_PROGRESS",
                        "signal": no_progress_signal,
                        "retryable": False,
                    },
                )
            if cancelled:
                yield AgentEvent(
                    type=event_key.ERROR.key,
                    data={"error": "Run cancelled", "code": "cancelled"},
                )
            yield AgentEvent(type=event_key.USAGE.key, data=usage.to_event_payload())

        # PLAN-0410 T2.3/spec §4: required prompt/assistant/tool appends that
        # failed (including ones a downstream framework absorbed) converge the
        # run to failure — never a context-less success.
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

def _budget_charge(usage: RunUsage) -> int:
    """task-101 (B): the number the tokens dimension is compared against.

    growth -> RunUsage.budget_consumed; cumulative -> RunUsage.total_tokens,
    byte for byte the pre-B rule (rollback switch). Both numbers are always
    recorded; only the comparison target moves.
    """
    if usage.budget_accounting == "cumulative":
        return usage.total_tokens
    return usage.budget_consumed


def _exceeded_budget_dimension(
    budget: RunBudget,
    *,
    llm_calls: int,
    total_tokens: int,
    elapsed_seconds: float,
) -> str:
    """PLAN-0492 T1.3: first exhausted dimension name, or ``""`` when within budget.

    Counting rules (decision #15): failures and retries count like any other
    event; approval/human waits are already excluded from ``elapsed_seconds``
    by the caller. A zero budget disables that dimension (observation-only).
    """
    if budget.max_turns > 0 and llm_calls >= budget.max_turns:
        return "turns"
    if budget.max_elapsed_seconds > 0 and elapsed_seconds >= budget.max_elapsed_seconds:
        return "elapsed"
    if budget.max_tokens > 0 and total_tokens >= budget.max_tokens:
        return "tokens"
    return ""
