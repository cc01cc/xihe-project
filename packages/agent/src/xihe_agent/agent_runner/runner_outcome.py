"""Post-stream outcomes for `LangGraphRunner.stream`: barrier finish, errors, terminals.

Each function returns the events the runner should yield instead of yielding itself, so
the stream method keeps one yield point per phase and the ordering stays readable.
`langgraph_runner` re-exports these names.
"""

from __future__ import annotations

from datetime import UTC, datetime
from typing import Any

from loguru import logger

from xihe_agent import event_keys as event_key
from xihe_agent.adapters.approval_tool import APPROVAL_EVENT_SINK_KEY, ApprovalTerminalError
from xihe_agent.adapters.user_question_tool import USER_QUESTION_EVENT_SINK_KEY
from xihe_agent.agent_runner.conditional_faces import detach_conditional_faces
from xihe_agent.agent_runner.spawn_join import SPAWN_BARRIER_NODE_NAME, _checkpoint_unavailable
from xihe_agent.agent_runner.tool_adapter import (
    EVENT_STORE_FAILURES_KEY,
    _record_event_store_failure,
    _run_correlation,
)
from xihe_agent.context.loop_detection import LOOP_WINDOW_KEY, NO_PROGRESS_SIGNAL_KEY
from xihe_agent.interfaces.agent_runner import AgentEvent, RunnerConfig
from xihe_agent.interfaces.context import AgentContext
from xihe_agent.interfaces.event import Event
from xihe_agent.interfaces.usage import RunUsage
from xihe_agent.llm.api_request import ApiRequestError
from xihe_agent.llm.error_classification import CONTEXT_OVERFLOW, classify_provider_exception


async def finish_after_barrier(
    *,
    agent: Any,
    config: RunnerConfig,
    context: AgentContext,
    stream_config: dict[str, Any],
    done_event: AgentEvent | None,
    spawn_barrier: bool,
    cancelled: bool,
    failed: bool,
    budget_dimension: str,
) -> tuple[AgentEvent | None, bool]:
    """Resolve the end of a spawn-capable stream.

    Returns ``(event_to_yield, suspended)``. Without a spawn barrier (or after a
    cancellation/failure/budget stop) the held terminal event is simply released; a
    barrier checkpoint parks the run instead, so no terminal is emitted.
    """
    if not spawn_barrier or cancelled or failed or budget_dimension or context.metadata.get(NO_PROGRESS_SIGNAL_KEY):
        return done_event, False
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
        return done_event, False
    snapshot = await agent.aget_state(latest_config)
    next_nodes = tuple(snapshot.next or ()) if snapshot is not None else ()
    if next_nodes == (SPAWN_BARRIER_NODE_NAME,):
        logger.info(
            "LangGraph run suspended after spawn_agent: runId={}",
            context.metadata.get("runId"),
        )
        return None, True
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
    return done_event, False


def error_event_for_approval(exc: ApprovalTerminalError) -> AgentEvent:
    """Approval gate terminations are structured terminal outcomes, not stream failures."""
    logger.info("LangGraph stream terminated by approval gate: code={}", exc.code)
    return AgentEvent(type=event_key.ERROR.key, data={"error": str(exc), "code": exc.code})


def error_event_for_api_request(exc: ApiRequestError, context: AgentContext) -> AgentEvent:
    """A classified ApiRequestError keeps its code, retryability and redacted detail."""
    # opt(exception=True) attaches the `raise ... from` cause chain
    # (a classified ApiRequestError never includes provider body or
    # credentials); the code alone cannot distinguish stream truncation
    # from a pre-send failure.
    logger.opt(exception=True).warning("API request failed code={}", exc.code)
    context.metadata.pop(EVENT_STORE_FAILURES_KEY, None)
    # Retryability is part of the classification, not a constant;
    # CONTEXT_OVERFLOW reaches here as a retryable ApiRequestError.
    error_data: dict[str, Any] = {"error": exc.code, "code": exc.terminal_code, "retryable": exc.retryable}
    if exc.detail:
        error_data["detail"] = exc.detail
    return AgentEvent(type=event_key.ERROR.key, data=error_data)


def error_event_for_exception(exc: Exception, context: AgentContext) -> AgentEvent:
    """Map an unclassified exception to a structured terminal (overflow stays retryable)."""
    # The overflow shape is decided by the shared classifier, not by a vendor
    # exception class. Provider-side overflow must stay a structured terminal
    # outcome: the CP compaction gate consumes CONTEXT_OVERFLOW as the reactive
    # trigger and the retry then passes the pre-run gate after compaction.
    # Without this branch the same provider body would surface as an
    # uncaught-looking stream failure.
    overflow = classify_provider_exception(
        status_code=getattr(exc, "status_code", None),
        message=str(exc),
        error_type=type(exc).__name__,
    )
    if overflow.code == CONTEXT_OVERFLOW:
        logger.info("LangGraph stream hit context window overflow: {}", overflow.detail)
        return AgentEvent(
            type=event_key.ERROR.key,
            data={"error": overflow.detail, "code": overflow.code, "retryable": overflow.retryable},
        )
    # loguru only honours opt(exception=...) or exception=; a plain
    # exc_info=e never reaches the stacktrace, which would violate the
    # rule that every catch logs with a stacktrace.
    logger.opt(exception=exc).error("LangGraph stream failed")
    # This error already surfaces as the terminal outcome, so drop the
    # failure record and let the post-run check below avoid re-raising a
    # duplicate of the same failure.
    context.metadata.pop(EVENT_STORE_FAILURES_KEY, None)
    return AgentEvent(type=event_key.ERROR.key, data={"error": str(exc)})


def release_run_bindings(context: AgentContext) -> None:
    """Detach the run-scoped sinks and faces from the context snapshot."""
    context.metadata.pop(APPROVAL_EVENT_SINK_KEY, None)
    context.metadata.pop(USER_QUESTION_EVENT_SINK_KEY, None)
    detach_conditional_faces(context)
    context.metadata.pop(LOOP_WINDOW_KEY, None)


def should_persist_assistant_reply(
    *,
    cancelled: bool,
    suspended: bool,
    failed: bool,
    budget_dimension: str,
    no_progress_signal: str,
    assistant_parts: list[str],
    model: Any,
    event_store: Any,
) -> bool:
    """Only a successful, non-cancelled run leaves a durable assistant reply."""
    # Persist the assistant reply into the context event store, so the
    # UI-facing messages table (CP side) and the event-sourced projection
    # share one history. A budget-exhausted or no-progress run is a failure and
    # must not leave a durable reply that makes it look successful.
    if cancelled or suspended or failed or budget_dimension or no_progress_signal:
        return False
    if not (assistant_parts or getattr(model, "native_records", None)):
        return False
    return event_store is not None


async def persist_assistant_reply(
    *,
    event_store: Any,
    context: AgentContext,
    model: Any,
    config: RunnerConfig,
    assistant_parts: list[str],
) -> AgentEvent | None:
    """Append ``assistant.responded``; returns an error event only when CP rejects it."""
    try:
        message: dict[str, Any] = {"role": "ai", "content": "".join(assistant_parts)}
        from xihe_agent.adapters.api_chat_model import ApiChatModel, durable_native_carrier

        if isinstance(model, ApiChatModel):
            message.update(durable_native_carrier(model, config.prune_window_chars))
        persisted = await event_store.append(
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
    except ApiRequestError as exc:
        logger.warning("Native history persistence rejected code={}", exc.terminal_code)
        error_data = {"error": exc.terminal_code, "code": exc.terminal_code, "retryable": False}
        if exc.detail:
            error_data["detail"] = exc.detail
        return AgentEvent(type=event_key.ERROR.key, data=error_data)
    except Exception as exc:
        # A required assistant event: recorded here and converged to a
        # failing run by the post-run check. Raising inside `finally`
        # would mask the original outcome and break GeneratorExit cleanup.
        logger.error("Failed to append assistant.responded event: {}", exc, exc_info=True)
        _record_event_store_failure(context, "assistant.responded", exc)
    return None


def budget_terminal_events(
    *,
    budget_dimension: str,
    no_progress_signal: str,
    cancelled: bool,
    usage: RunUsage,
) -> list[AgentEvent]:
    """The run's failure terminals, then the usage event that always closes the stream."""
    events: list[AgentEvent] = []
    if budget_dimension:
        # Converge to a CP `failed` terminal carrying the exhausted dimension —
        # never a silent stop or a local success.
        events.append(
            AgentEvent(
                type=event_key.ERROR.key,
                data={
                    "error": f"Run budget exhausted ({budget_dimension})",
                    "code": "RUN_BUDGET_EXHAUSTED",
                    "dimension": budget_dimension,
                    "retryable": False,
                },
            )
        )
    elif no_progress_signal:
        # Tier-2 converges through the same error-event pipe: a CP `failed`
        # terminal carrying the trigger fact only, never the window internals
        # or signatures.
        events.append(
            AgentEvent(
                type=event_key.ERROR.key,
                data={
                    "error": f"No progress detected ({no_progress_signal})",
                    "code": "RUN_NO_PROGRESS",
                    "signal": no_progress_signal,
                    "retryable": False,
                },
            )
        )
    if cancelled:
        events.append(AgentEvent(type=event_key.ERROR.key, data={"error": "Run cancelled", "code": "cancelled"}))
    events.append(AgentEvent(type=event_key.USAGE.key, data=usage.to_event_payload()))
    return events
