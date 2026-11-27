"""LangGraph-based AgentRunner implementation."""

import asyncio
import hashlib
import json
from collections.abc import AsyncIterator, Callable, Sequence
from dataclasses import dataclass, field, replace
from datetime import UTC, datetime
from typing import Any, Literal
from uuid import uuid4

from langchain.agents.middleware import InputAgentState
from langchain_core.messages import (
    AIMessage,
    AnyMessage,
    HumanMessage,
    SystemMessage,
    ToolMessage,
)
from langchain_core.tools import BaseTool
from loguru import logger

from xihe_agent.adapters.approval_tool import APPROVAL_EVENT_SINK_KEY, ApprovalTerminalError
from xihe_agent.adapters.sse_adapter import LangGraphEventAdapter
from xihe_agent.adapters.user_question_tool import USER_QUESTION_EVENT_SINK_KEY
from xihe_agent.agent_runner.conditional_faces import attach_conditional_faces, detach_conditional_faces
from xihe_agent.agent_runner.credential_handoff import RunScopedCredentialHandoff
from xihe_agent.agent_runner.graph_builder import build_react_graph
from xihe_agent.agent_runner.guidance import GuidanceInjectionModel
from xihe_agent.agent_runner.tool_adapter import (
    EVENT_STORE_FAILURES_KEY,
    LCToolAdapter,
    _raise_if_event_store_failed,
    _record_event_store_failure,
    _run_correlation,
    bound_tool_preview,
)
from xihe_agent.context.compaction import render_fact_stub
from xihe_agent.context.loop_detection import LOOP_WINDOW_KEY, NO_PROGRESS_SIGNAL_KEY, LoopObservationWindow
from xihe_agent.interfaces.agent_runner import AgentEvent, AgentRunner, RunBudget, RunnerConfig
from xihe_agent.interfaces.context import AgentContext, bound_tool_arguments
from xihe_agent.interfaces.event import Event
from xihe_agent.interfaces.event_adapter import EventAdapter
from xihe_agent.interfaces.event_store import EventStore
from xihe_agent.interfaces.message import Message, TextMessage
from xihe_agent.interfaces.tool import ACQUIRE_CREDENTIAL_TOOL_NAME, BaseAgentTool
from xihe_agent.interfaces.usage import RunUsage
from xihe_agent.llm.api_request import ApiRequestError
from xihe_agent.llm.error_classification import CONTEXT_OVERFLOW, classify_provider_exception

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
MASK_PLACEHOLDER = "[old tool result cleared]"
TOOL_RESULT_MASK_CHARS = 2000
KEEP_RECENT_TAIL = 10
# Fixed (non-sliding) cumulative chars of tool-result content to keep.
# Configurable via context-policy.pruneWindowChars (T1.6); this is the code default.
DEFAULT_PRUNE_WINDOW_CHARS = 80_000


@dataclass
class PruneTombstone:
    """PLAN-0341 Q3 freeze: durable record of a pruned tool result."""

    content_hash: str
    size: int
    head: str
    tail: str
    reason: str
    tool_call_id: str = ""
    # PLAN-0416 T2.2: origin event sequence — the precise prune target;
    # content_hash stays only for legacy replay readers.
    sequence: int = 0
    pruned: bool = True

    def to_payload(self) -> dict[str, Any]:
        return {
            "tool_call_id": self.tool_call_id,
            "sequence": self.sequence,
            "content_hash": self.content_hash,
            "size": self.size,
            "head": self.head,
            "tail": self.tail,
            "pruned": self.pruned,
            "reason": self.reason,
        }


@dataclass
class PruneResult:
    messages: list[Message]
    tombstones: list[PruneTombstone] = field(default_factory=list)


def _content_head_tail(content: str, limit: int = 120) -> tuple[str, str]:
    if len(content) <= limit:
        return content, ""
    return content[:limit], content[-limit:]


def _align_truncation_start(history: Sequence[Message], limit: int) -> int:
    """Window start that never orphans a tool result (T1.2 fuse rule)."""
    start = max(0, len(history) - limit)
    # Walk back while the slice would begin on a tool message so its preceding
    # call (adjacency pair) stays inside the window.
    while start > 0 and start < len(history) and history[start].role == "tool":
        start -= 1
    return start


def _attach_terminal_truncation(event: AgentEvent, truncation: dict[str, Any] | None) -> AgentEvent:
    """Merge the inbound-cap marker into the run's terminal ``done`` payload (BL-289).

    The marker is computed once by ``api/chat.py`` (the production truncation point) and travels on
    ``RunnerConfig.agent_context_truncation``; the runner must not recompute it. Only ``done`` is
    touched — the envelope and every other event keep their exact shape, and a run that did not
    truncate keeps the key absent (never an all-zero object).
    """
    if truncation is None or event.type != "done":
        return event
    data = {**event.data, "agentContextTruncation": truncation}
    return AgentEvent(type="done", data=data)


def prune_history_tool_results(
    history: Sequence[Message],
    prune_window_chars: int = DEFAULT_PRUNE_WINDOW_CHARS,
    fact_stub: Callable[[Message], str | None] | None = None,
) -> PruneResult:
    """Prune stale oversized/duplicate/window-overflow tool results.

    Returns the pruned view plus tombstones for every pruned result so the
    operation is a durable, replayable fact (PLAN-0341 I5).

    task-110: fact_stub, when given, is appended to the placeholder for a masked
    result that carried facts (approval ids / file paths) worth keeping verbatim.
    With None the mask is exactly MASK_PLACEHOLDER — pre-task-110 behaviour.
    """
    size = len(history)
    if size <= KEEP_RECENT_TAIL:
        return PruneResult(messages=list(history))
    window_start = size - KEEP_RECENT_TAIL
    seen_contents: set[str] = set()
    # Index → reason. Oldest eligible tool results are pruned first when the
    # cumulative kept size exceeds the fixed prune window.
    prune_reasons: dict[int, str] = {}
    kept_tool_chars = 0
    for i, msg in enumerate(history):
        native_records = getattr(msg, "native_records", None)
        if (msg.role != "tool" and native_records is None) or i >= window_start:
            continue
        duplicated = msg.content in seen_contents
        content_size = (
            len(json.dumps(native_records, ensure_ascii=False)) if native_records is not None else len(msg.content)
        )
        oversized = content_size > TOOL_RESULT_MASK_CHARS
        if duplicated:
            prune_reasons[i] = "duplicate"
        elif oversized:
            prune_reasons[i] = "oversized"
        else:
            kept_tool_chars += content_size
            if kept_tool_chars > prune_window_chars:
                prune_reasons[i] = "window"
        seen_contents.add(msg.content)
    if not prune_reasons:
        return PruneResult(messages=list(history))
    tombstones: list[PruneTombstone] = []
    result: list[Message] = []
    for i, msg in enumerate(history):
        if i in prune_reasons:
            digest = hashlib.sha256(msg.content.encode("utf-8", errors="replace")).hexdigest()
            head, tail = _content_head_tail(msg.content)
            tool_call_id = getattr(msg, "tool_call_id", "") or ""
            tombstones.append(
                PruneTombstone(
                    content_hash=digest,
                    size=len(msg.content),
                    head=head,
                    tail=tail,
                    reason=prune_reasons[i],
                    tool_call_id=tool_call_id,
                    sequence=int(getattr(msg, "origin_sequence", 0) or 0),
                )
            )
            # PLAN-0381 contract §8: mask swaps content only — pairing fields
            # (id/name/status/degraded) survive so V9 keeps pairs intact.
            if getattr(msg, "native_records", None) is not None:
                continue
            masked_content = MASK_PLACEHOLDER
            if fact_stub is not None:
                stub = fact_stub(msg)
                if stub:
                    masked_content = f"{MASK_PLACEHOLDER}\n{stub}"
            if isinstance(msg, TextMessage):
                result.append(replace(msg, content=masked_content))
            else:
                result.append(TextMessage(role="tool", content=masked_content))
        else:
            result.append(msg)
    return PruneResult(messages=result, tombstones=tombstones)


# Back-compat alias used by existing unit tests (PLAN-294 surface).
def _mask_history_tool_results(history: Sequence[Message]) -> list[Message]:
    return prune_history_tool_results(history).messages


class LangGraphRunner(AgentRunner):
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
        # approval 是控制流原语（事件被抑制），generate_image 是本地执行工具。
        self._event_adapter = event_adapter or LangGraphEventAdapter(
            local_tool_names={"request_approval", "ask_user", "generate_image"}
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
            await publish_human_wait(AgentEvent(type="approval_request", data=payload))

        async def publish_user_question(payload: dict[str, Any]) -> None:
            # BL-303 naming: AgentEvent types must be `domain_past_verb`; the durable question
            # itself stays in `user_questions` (V128) — only this event name changed.
            await publish_human_wait(AgentEvent(type="session_question_asked", data=payload))

        context.metadata[APPROVAL_EVENT_SINK_KEY] = publish_approval
        context.metadata[USER_QUESTION_EVENT_SINK_KEY] = publish_user_question
        # task-82 (D-1884): the CP-owned conditional faces are granted here only as a safety
        # net for callers that hand the runner their own table; api/chat.py attaches the same
        # faces at the assembly point, which is the table the provider request is built from.
        # attach_conditional_faces deduplicates by spec name, so the two call sites cannot
        # double-list a face and the graph table can never again be wider than the request.
        run_tool_faces: list[BaseAgentTool] = attach_conditional_faces(context, config.tools)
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
        elif any(tool.spec.name == ACQUIRE_CREDENTIAL_TOOL_NAME for tool in config.tools):
            raise RuntimeError("credential delivery requires a Run-scoped model handoff")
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
        agent = build_react_graph(model, tools, checkpointer=config.checkpoint_saver)

        inputs: InputAgentState | None = {"messages": langchain_messages}
        if continuation_mode == "resume_pending":
            inputs = None
        seen_tool_ids: set[str] = set()
        cancel_event = config.cancel_event
        cancelled = False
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

        try:
            if agent is None:
                raise RuntimeError("failed to build the LangGraph agent graph")
            raw_stream = agent.astream_events(inputs, version="v2", config=stream_config).__aiter__()
            # ensure_future accepts the Awaitable returned by __anext__ (typeshed
            # types it as Awaitable, not Coroutine; asyncio still schedules it).
            raw_task: asyncio.Future[Any] = asyncio.ensure_future(raw_stream.__anext__())
            human_wait_task = asyncio.create_task(human_wait_events.get())
            transport_task = asyncio.create_task(transport_events.get()) if transport_events is not None else None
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
                            yield _attach_terminal_truncation(event, config.agent_context_truncation)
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
        except ApprovalTerminalError as e:
            failed = True
            # Approval gate terminations (rejected/expired) are structured
            # terminal outcomes, not stream failures: propagate the code so the
            # SSE relay can emit error(APPROVAL_REJECTED|APPROVAL_EXPIRED).
            logger.info("LangGraph stream terminated by approval gate: code={}", e.code)
            yield AgentEvent(type="error", data={"error": str(e), "code": e.code})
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
            yield AgentEvent(type="error", data=error_data)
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
                    type="error",
                    data={"error": overflow.detail, "code": overflow.code, "retryable": overflow.retryable},
                )
            else:
                # loguru 只认 opt(exception=...)/exception=，旧的 exc_info=e 不进 stacktrace
                # （record.exception 恒为 null），违反「每个 catch 必须有日志 + stacktrace」。
                logger.opt(exception=e).error("LangGraph stream failed")
                # PLAN-0410 T2.3: this error already surfaces as the terminal
                # outcome — drop the failure ledger so the post-run check below
                # does not re-raise a duplicate of the same failure.
                context.metadata.pop(EVENT_STORE_FAILURES_KEY, None)
                yield AgentEvent(type="error", data={"error": str(e)})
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
                            type="assistant.responded",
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
                    yield AgentEvent(type="error", data=error_data)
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
                    type="error",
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
                    type="error",
                    data={
                        "error": f"No progress detected ({no_progress_signal})",
                        "code": "RUN_NO_PROGRESS",
                        "signal": no_progress_signal,
                        "retryable": False,
                    },
                )
            if cancelled:
                yield AgentEvent(
                    type="error",
                    data={"error": "Run cancelled", "code": "cancelled"},
                )
            yield AgentEvent(type="usage", data=usage.to_event_payload())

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

    async def _append_prompt_admitted(self, messages: Sequence[Message], context: AgentContext) -> None:
        if self._event_store is None:
            return
        for message in messages:
            try:
                persisted = await self._event_store.append(
                    Event(
                        aggregate_id=context.aggregate_id,
                        sequence=0,
                        type="prompt.admitted",
                        payload={"message": {"role": message.role, "content": message.content}},
                        created_at=datetime.now(UTC),
                        # PLAN-0410 T2.3/spec §7: prompt.admitted MUST carry the
                        # durable run correlation — its sequence is the User
                        # anchor cursor, and an uncorrelated row is explicitly
                        # unanchorable (409), never a silent root guess.
                        correlation_id=_run_correlation(context),
                    )
                )
                if isinstance(getattr(persisted, "sequence", None), int):
                    context.set_latest_sequence(max(context.latest_sequence, persisted.sequence))
            except Exception as e:
                logger.error("Failed to append prompt.admitted event: {}", e, exc_info=True)
                _record_event_store_failure(context, "prompt.admitted", e)
                raise

    async def _append_prune_event(self, context: AgentContext, tombstones: list[PruneTombstone]) -> None:
        """PLAN-0341 T1.2/I5: eventize prune as durable tombstones."""
        if self._event_store is None or not tombstones:
            return
        try:
            persisted = await self._event_store.append(
                Event(
                    aggregate_id=context.aggregate_id,
                    sequence=0,
                    type="context.prune",
                    payload={
                        "tombstones": [t.to_payload() for t in tombstones],
                        "pruned_count": len(tombstones),
                        "runId": context.metadata.get("runId"),
                    },
                    created_at=datetime.now(UTC),
                    # PLAN-0410 T2.3: tombstones follow their Run's branch.
                    correlation_id=_run_correlation(context),
                )
            )
            if isinstance(getattr(persisted, "sequence", None), int):
                context.set_latest_sequence(max(context.latest_sequence, persisted.sequence))
            logger.info(
                "Prune applied: count={} reasons={}",
                len(tombstones),
                [t.reason for t in tombstones],
            )
        except Exception as e:
            # Not in the spec §4 required set, but never silent: observable
            # error with stacktrace (anti-resurrection facts may be missing).
            logger.error("Failed to append context.prune event: {}", e, exc_info=True)

    def _build_system_messages(
        self,
        config: RunnerConfig,
        context: AgentContext,
    ) -> list[SystemMessage]:
        """PLAN-0307 #28/G5 + PLAN-0340 #19/#32: L0 → L1 → SUM.

        L1 lives in epoch.l1_rendered (or derived from sources) and must not
        depend on history truncation. SUM remains epoch.system_messages.
        """
        messages: list[SystemMessage] = []
        summaries = list(context.epoch.system_messages) if context.epoch and context.epoch.system_messages else []
        if config.system_prompt:
            messages.append(SystemMessage(content=config.system_prompt))
        elif summaries:
            logger.warning(
                "Baseline system prompt missing while compaction summary present; "
                "injecting summary only (PLAN-0307 decision #28)"
            )

        l1_text = ""
        if context.epoch:
            # PLAN-0382 Q2=A (spec §3): the fail-closed family never injects —
            # neither rendered text nor the legacy `sources` fallback may feed
            # the model without an ok state (BL-48: no unmarked fallback).
            # "" (legacy key-absent) with content stays injectable: upgrades
            # must not blank every pre-0382 session's L1.
            l1_status = getattr(context.epoch, "l1_status", "")
            if l1_status not in ("failed", "unavailable", "missing"):
                l1_text = context.epoch.l1_rendered or ""
                if not l1_text and context.epoch.sources:
                    parts = []
                    for source in context.epoch.sources:
                        if source.key.upper().startswith("AGENTS"):
                            parts.append(source.content)
                    l1_text = "\n\n".join(p for p in parts if p)
        if l1_text:
            messages.append(SystemMessage(content=l1_text))

        env_text = _render_env_block(context.epoch)
        if env_text:
            messages.append(SystemMessage(content=env_text))

        for text in summaries:
            messages.append(SystemMessage(content=text))
        return messages

    def _adapt_tool(
        self,
        tool: BaseAgentTool,
        context: AgentContext,
        credential_handoff: RunScopedCredentialHandoff | None = None,
    ) -> BaseTool:
        return LCToolAdapter(tool, context, self._event_store, credential_handoff)

    def _translate_raw_event(
        self,
        raw_event: dict[str, Any],
        seen_tool_ids: set[str],
        usage: RunUsage | None = None,
    ) -> list[AgentEvent]:
        translated = self._event_adapter.translate(raw_event)
        if translated is None:
            return []
        events = [translated] if isinstance(translated, AgentEvent) else translated

        if usage:
            for event in events:
                if event.type == "tool_call":
                    usage.record_tool_call()
                elif event.type == "tool_result":
                    usage.record_tool_result()
                elif event.type == "token":
                    usage.record_turn()
                elif event.type == "llm_usage":
                    charge = usage.record_llm_usage(
                        input_tokens=event.data.get("inputTokens", 0),
                        output_tokens=event.data.get("outputTokens", 0),
                        # None (key absent) is NOT 0: it means "the provider reports
                        # no cache counter" -> record_llm_usage charges the full input.
                        cache_read_tokens=event.data.get("cacheReadInputTokens"),
                    )
                    # task-101 (B) per-call audit: the provider numbers, the charge
                    # this call added, and running charge vs real total.
                    logger.info(
                        "Run budget accounting: accounting={} input={} cacheRead={} output={} charge={} budgetConsumed={} realTotal={}",
                        usage.budget_accounting,
                        event.data.get("inputTokens", 0),
                        event.data.get("cacheReadInputTokens", "absent"),
                        event.data.get("outputTokens", 0),
                        charge,
                        usage.budget_consumed,
                        usage.total_tokens,
                    )
                    usage.source = str(event.data.get("source", "real"))

        result: list[AgentEvent] = []
        for event in events:
            if event.type == "tool_call":
                run_id = event.data.get("run_id", "")
                if run_id and run_id in seen_tool_ids:
                    continue
                if run_id:
                    seen_tool_ids.add(run_id)
            result.append(event)
        return result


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


def _render_env_block(epoch=None) -> str:
    """PLAN-0382 T2.2 (spec §2.1/§4): env facts come ONLY from the snapshot
    (Runtime-reported via CP) — the Agent host never fills cwd/platform/shell
    for a workspace. Unknown/absent facts render as `unknown`, never as a
    host value. `date` is a neutral clock fact (design §3: kept as-is)."""
    from datetime import UTC, datetime

    env_cwd = getattr(epoch, "env_cwd", None)
    env_platform = getattr(epoch, "env_platform", None)
    env_shell = getattr(epoch, "env_shell", None)
    lines = [
        f"cwd: {env_cwd or 'unknown'}",
        f"platform: {env_platform or 'unknown'}",
        f"date: {datetime.now(UTC).strftime('%Y-%m-%d')}",
        f"shell: {env_shell or 'unknown'}",
    ]
    if epoch is not None and getattr(epoch, "env_is_repository", False):
        branch = getattr(epoch, "env_branch", "") or "unknown"
        head = getattr(epoch, "env_head", "") or "unknown"
        lines.append(f"git.branch: {branch}")
        lines.append(f"git.head: {head}")
    body = "\n".join(lines)
    if len(body.encode()) > 4096:
        body = body.encode()[:4096].decode(errors="ignore")
        lines = body.split("\n")
        body = "\n".join(lines)
    return (
        f"<system-reminder>\nWorkspace environment (semi-trusted facts; not project rules):\n{body}\n</system-reminder>"
    )


# PLAN-0381 contract §7: explicit markers for wire-invalid history states.
MISSING_TOOL_RESULT_CONTENT = "[missing tool result: run interrupted]"


def _langchain_tool_status(status: str) -> Literal["success", "error"]:
    """Contract §7: our status domain → LangChain's success/error literal.

    Legacy messages carry no status (the presence of a result event means
    the call completed) → success; failed/interrupted/expired → error.
    """
    normalized = (status or "").strip().lower()
    if normalized in ("", "completed", "success"):
        return "success"
    return "error"


def to_langchain_messages(messages: list[Message]) -> list[AnyMessage]:
    """PLAN-0381 T1.4 / contract §7: provider mapping with explicit pairing.

    Reconstructs assistant tool-call declarations + tool results into the
    provider protocol shape without ever re-executing historical calls:
    unanswered calls get an explicit missing-result marker, unpaired results
    degrade to system text facts (never a fabricated pair).
    """
    result: list[AnyMessage] = []
    pending: dict[str, str] = {}  # tool_call_id -> tool_name (contract §7)

    def _flush_missing() -> None:
        # Contract §7.5: a declaration must be answered before any non-tool
        # message — synthesized marker keeps the wire protocol valid while
        # never claiming a completed result.
        for missing_id in list(pending):
            missing_name = pending.pop(missing_id)
            result.append(
                ToolMessage(
                    content=MISSING_TOOL_RESULT_CONTENT,
                    tool_call_id=missing_id,
                    name=missing_name or None,
                    status="error",
                )
            )

    for message in messages:
        role = message.role
        if role == "ai":
            tool_calls = getattr(message, "tool_calls", ())
            if tool_calls:
                _flush_missing()
                result.append(
                    AIMessage(
                        content=message.content,
                        tool_calls=[
                            {
                                "name": ref.tool_name,
                                "args": bound_tool_arguments(ref.arguments),
                                "id": ref.call_id,
                            }
                            for ref in tool_calls
                        ],
                    )
                )
                for ref in tool_calls:
                    pending[ref.call_id] = ref.tool_name
                continue
            _flush_missing()
            result.append(AIMessage(content=message.content))
            continue
        if role == "tool":
            call_id = getattr(message, "tool_call_id", "") or ""
            tool_name = getattr(message, "tool_name", "") or "unknown"
            if call_id and call_id in pending:
                pending.pop(call_id, None)
                # Frozen #1 历史回放条款（review P1-2）：回放进模型前统一 4096
                # 界。本函数只塑造回放前缀——当前轮 ToolMessage 由 LangGraph
                # 自建、不经过这里，因此当轮诊断块/jit 不受影响。
                content, _ = bound_tool_preview(message.content, None)
                result.append(
                    ToolMessage(
                        content=content,
                        tool_call_id=call_id,
                        name=getattr(message, "tool_name", "") or None,
                        status=_langchain_tool_status(getattr(message, "status", "")),
                    )
                )
                continue
            # Contract §7.4: no declaration (legacy/fork/compaction-split) —
            # degrade to a text fact, never a fabricated pair. 先组装降级事实
            # 再整体加界（标签前缀计入 4096 预算）。
            logger.warning("Degrading unpaired tool result to a text fact: toolCallId={!r}", call_id)
            degraded, _ = bound_tool_preview(f"[unpaired tool result: {tool_name}] {message.content}", None)
            result.append(SystemMessage(content=degraded))
            continue
        # human / system / plain ai: flush pending declarations first (§7.5)
        _flush_missing()
        if role == "system":
            result.append(SystemMessage(content=message.content))
        elif role == "human":
            result.append(HumanMessage(content=message.content))
        else:
            result.append(AIMessage(content=message.content))
    _flush_missing()
    return result


# Back-compat alias: existing call sites and tests import the private name.
_to_langchain_messages = to_langchain_messages
