"""Pre-stream assembly for `LangGraphRunner.stream`: run mode, model/tools, history, inputs.

Everything here runs before the event loop starts, so it owns no generator and no event
ordering. `langgraph_runner` re-exports these names; the graph build itself stays in the
runner module because tests substitute it there.
"""

from __future__ import annotations

from collections.abc import Sequence
from typing import Any

from langchain.agents.middleware import InputAgentState
from langchain_core.messages import AnyMessage
from langchain_core.tools import BaseTool
from langgraph.types import Command
from loguru import logger

from xihe_agent.agent_runner.guidance import GuidanceInjectionModel
from xihe_agent.agent_runner.langgraph_support import (
    DEFAULT_PRUNE_WINDOW_CHARS,
    _align_truncation_start,
    prune_history_tool_results,
    to_langchain_messages,
)
from xihe_agent.agent_runner.spawn_join import (
    SPAWN_BARRIER_NODE_NAME,
    SpawnJoinError,
    plan_child_result_messages,
    validate_child_results,
)
from xihe_agent.context.compaction import render_fact_stub
from xihe_agent.interfaces.agent_runner import RunBudget, RunnerConfig
from xihe_agent.interfaces.context import AgentContext
from xihe_agent.interfaces.message import Message

# Assembly-layer fuse only; prune is the real governance. Truncation must never
# orphan a tool result: when the window start lands on a tool message, walk back
# so the preceding call stays paired, and the graph never assembles an unbounded
# list. `inbound_limits.truncate_for_run` (called by `api/chat.py` before the
# runner) is the governance cap: count plus bytes over the whole inbound history,
# newest kept, warned and reported on the terminal payload. The fuse is
# intentionally tighter (20) and therefore binds the runner's own history first;
# the inbound cap still binds what the process materialised and what
# `native_history(...)` puts in the provider body. Order: prune, inbound cap,
# this fuse, token budget. If the fuse ever becomes redundant, retire it here
# rather than lowering the governance cap.
ASSEMBLY_FUSE_LIMIT = 20

# The runner uses the shared history mapper under its own private alias; this is
# the only production caller.
_to_langchain_messages = to_langchain_messages


def _validate_continuation_lineage(saver: Any, continuation: dict[str, Any]) -> Any:
    """The checkpoint must be the one CP admitted: thread, lineage and trace lineage."""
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
    return preflight


def _validate_prompt_mode(continuation_mode: str, config: RunnerConfig) -> None:
    """A resume resumes; it never gains a user turn (and vice versa)."""
    if continuation_mode == "resume_pending" and config.admitted_prompt is not None:
        raise RuntimeError("resume_pending cannot append a user prompt")
    if continuation_mode == "append_user_turn" and not config.admitted_prompt:
        raise RuntimeError("append_user_turn requires one admitted user prompt")


async def resolve_run_mode(
    config: RunnerConfig,
    context: AgentContext,
    continuation: dict[str, Any] | None,
) -> tuple[str | None, list[dict[str, Any]] | None]:
    """Validate the CP branch/continuation envelope before any prompt is assembled.

    Returns the continuation mode and the validated child results. Every mismatch
    fails closed: a config/context branch mismatch must not silently build a prompt
    from a different path, and the checkpoint preflight runs before the graph.
    """
    # The prompt is assembled only from the branch CP gave this run: a
    # config/context branch mismatch fails closed instead of silently building
    # a prompt from a different path.
    config_branch = (getattr(config, "branch_id", "") or "").strip()
    context_branch = (context.branch_id or "").strip()
    if config_branch and context_branch and config_branch != context_branch:
        raise RuntimeError(f"runner branch {config_branch} does not match the CP-given context branch {context_branch}")
    if continuation is None:
        return None, None
    if not isinstance(continuation, dict):
        raise RuntimeError("continuation metadata is invalid")
    continuation_mode = continuation.get("mode")
    if continuation_mode not in {"resume_pending", "append_user_turn"}:
        raise RuntimeError("continuation mode is invalid")
    saver = config.checkpoint_saver
    preflight = _validate_continuation_lineage(saver, continuation)
    await preflight(
        checkpoint_id=continuation.get("checkpointId"),
        completed_tool_call_ids=continuation.get("completedToolCallIds", []),
        event_sequence=continuation.get("eventSequence"),
    )
    _validate_prompt_mode(continuation_mode, config)
    child_results: list[dict[str, Any]] | None = None
    if continuation_mode == "resume_pending" and "childResults" in continuation:
        try:
            child_results = validate_child_results(continuation.get("childResults"))
        except SpawnJoinError as exc:
            raise RuntimeError("continuation childResults are invalid") from exc
    return continuation_mode, child_results


def prepare_model_and_tools(
    *,
    runner: Any,
    config: RunnerConfig,
    context: AgentContext,
    credential_handoff: Any,
    run_tool_faces: list[Any],
) -> tuple[Any, list[BaseTool]]:
    """Build the model (guidance-wrapped when wired) and the adapted tool table."""
    model = runner._model_factory(config.model)
    # Wrap the model with Guidance pre-injection when a consumer is wired (chat
    # dispatch with a runId). The wrapper's invocation moment IS the consumption
    # point: the previous tool batch fully resolved and this planning step has
    # not produced anything yet.
    if config.guidance is not None:
        model = GuidanceInjectionModel(consumer=config.guidance, inner=model)
    handoff_setter = getattr(model, "set_credential_handoff", None)
    if callable(handoff_setter):
        handoff_setter(credential_handoff)
    tools = [runner._adapt_tool(tool, context, credential_handoff) for tool in run_tool_faces]
    # Observable on purpose: when the model reports "I have no tools", this line
    # is the only reading that separates "tools never entered the table" from
    # "tools entered but the model did not call them" — the two fixes are
    # opposite.
    logger.info(
        "[LIFECYCLE] service=agent event=run_tool_table runId={} count={} names={}",
        context.metadata.get("runId"),
        len(run_tool_faces),
        ",".join(sorted(tool.spec.name for tool in run_tool_faces)),
    )
    return model, tools


async def assemble_history(
    *,
    runner: Any,
    config: RunnerConfig,
    context: AgentContext,
    messages: Sequence[Message],
) -> list[AnyMessage | dict[str, Any]]:
    """Bound, prune and map the projection history plus the current turn's prompt."""
    # The projection snapshot is the canonical conversation history (CP already
    # applied compaction). The caller's `messages` list carries only the current
    # turn's prompt; historical turns come from the snapshot so multi-turn
    # context reaches the LLM.
    history: Sequence[Message] = [] if config.template_context else list(context.messages)
    # Assembly fuse only; the rule is to never orphan a tool result. The inbound
    # cap in api/chat.py is the governance layer, while this fuse is the binding
    # limit for the runner's own history (see the constant's comment).
    if len(history) > ASSEMBLY_FUSE_LIMIT:
        fuse_start = _align_truncation_start(history, ASSEMBLY_FUSE_LIMIT)
        logger.debug(
            "event=agent_history_fuse_applied kept={} dropped={} limit={}",
            len(history) - fuse_start,
            fuse_start,
            ASSEMBLY_FUSE_LIMIT,
        )
        history = history[fuse_start:]
    # Prune is the real shrinkage; tombstones are written as durable facts so a
    # replay cannot resurrect pruned content. `contextCompaction=off` is a real
    # rollback switch, so the assembly-fuse prune obeys it too. Both `budget` and
    # `overflow` prune here: ASSEMBLY_FUSE_LIMIT already bounded this list, so the
    # token trigger lives at the production truncation point in api/chat.py.
    prune_result = None
    if getattr(config, "compaction_mode", "overflow") != "off":
        prune_result = prune_history_tool_results(
            history,
            prune_window_chars=getattr(config, "prune_window_chars", DEFAULT_PRUNE_WINDOW_CHARS),
            fact_stub=render_fact_stub,
        )
        history = prune_result.messages
    if prune_result is not None and prune_result.tombstones:
        await runner._append_prune_event(context, prune_result.tombstones)
    assembled = list(messages) if config.template_context else [*history, *messages]

    system_messages = [] if config.template_context else runner._build_system_messages(config, context)
    langchain_messages: list[AnyMessage | dict[str, Any]] = [*system_messages]
    langchain_messages.extend(_to_langchain_messages(assembled))
    return langchain_messages


def stream_config_for(
    *,
    config: RunnerConfig,
    budget: RunBudget,
    continuation: dict[str, Any] | None,
) -> dict[str, Any]:
    """Stream config: budget recursion limit, checkpoint thread and resume checkpoint id."""
    stream_config: dict[str, Any] = {}
    # Keep our budget ahead of the framework's implicit super-step ceiling
    # (default 25 super-steps, roughly 12 LLM calls), so exhaustion converges to
    # a CP terminal instead of a GraphRecursionError.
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
    return stream_config


async def resume_plan(
    *,
    agent: Any,
    stream_config: dict[str, Any],
    continuation: dict[str, Any] | None,
    child_results: list[dict[str, Any]] | None,
) -> Command | None:
    """Resolve the spawn-join resume command from the checkpoint (fails before the graph)."""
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
            # Only the barrier checkpoint (after tools, before the next model
            # call) is a legal resume point; anything else would re-run tools
            # or append a stray result after an assistant turn.
            if next_nodes != (SPAWN_BARRIER_NODE_NAME,):
                raise RuntimeError("spawn join requires a post-tools checkpoint")
            # Validate before the graph runs: a malformed set must surface as a
            # request-level failure, not an error frame mid-stream.
            plan_child_result_messages(list((snapshot.values or {}).get("messages") or []), child_results)
            return Command(resume={"childResults": child_results})
        if next_nodes == (SPAWN_BARRIER_NODE_NAME,):
            raise RuntimeError("spawn join continuation requires childResults")
    except SpawnJoinError as exc:
        raise RuntimeError("spawn join childResults do not match the checkpoint") from exc
    return None


async def build_stream_plan(
    *,
    agent: Any,
    config: RunnerConfig,
    budget: RunBudget,
    langchain_messages: list[AnyMessage | dict[str, Any]],
    continuation: dict[str, Any] | None,
    continuation_mode: str | None,
    child_results: list[dict[str, Any]] | None,
) -> tuple[InputAgentState | Command | None, dict[str, Any]]:
    """The graph inputs and stream config for this run, including continuation resume."""
    inputs: InputAgentState | Command | None = {"messages": langchain_messages}
    if continuation_mode == "resume_pending":
        inputs = None
    stream_config = stream_config_for(config=config, budget=budget, continuation=continuation)
    if continuation_mode == "resume_pending":
        inputs = await resume_plan(
            agent=agent,
            stream_config=stream_config,
            continuation=continuation,
            child_results=child_results,
        )
    return inputs, stream_config
