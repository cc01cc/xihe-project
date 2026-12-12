"""Support helpers mixed into `LangGraphRunner`.

History pruning, provider message mapping, system-message assembly and raw
event translation live here. `langgraph_runner` re-exports these names so
imports and monkeypatch targets keep resolving through the runner module.
"""

from __future__ import annotations

import hashlib
import json
from collections.abc import Callable, Sequence
from dataclasses import dataclass, field, replace
from datetime import UTC, datetime
from typing import Any, Literal

from langchain_core.messages import AIMessage, AnyMessage, HumanMessage, SystemMessage, ToolMessage
from loguru import logger

from xihe_agent import event_keys as event_key
from xihe_agent.agent_runner.tool_adapter import _record_event_store_failure, _run_correlation, bound_tool_preview
from xihe_agent.interfaces.agent_runner import AgentEvent, RunnerConfig
from xihe_agent.interfaces.context import AgentContext, bound_tool_arguments
from xihe_agent.interfaces.event import Event
from xihe_agent.interfaces.message import Message, TextMessage
from xihe_agent.interfaces.usage import RunUsage

# Prune policy: only history outside the keep-recent tail is eligible, and an
# eligible tool message is pruned when it duplicates an earlier result byte for
# byte, exceeds TOOL_RESULT_MASK_CHARS, or falls outside the fixed cumulative
# window. The window is a non-sliding character budget of kept tool-result
# content; the model config `pruneWindowChars` overrides the default below.
MASK_PLACEHOLDER = "[old tool result cleared]"


TOOL_RESULT_MASK_CHARS = 2000


KEEP_RECENT_TAIL = 10


DEFAULT_PRUNE_WINDOW_CHARS = 80_000


@dataclass
class PruneTombstone:
    """Durable record of one pruned tool result."""

    content_hash: str
    size: int
    head: str
    tail: str
    reason: str
    tool_call_id: str = ""
    # The origin event sequence is the precise prune target; content_hash stays for
    # replay readers that identify a result by its content instead.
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
    """Window start that never orphans a tool result."""
    start = max(0, len(history) - limit)
    # Walk back while the slice would begin on a tool message so its preceding
    # call (adjacency pair) stays inside the window.
    while start > 0 and start < len(history) and history[start].role == "tool":
        start -= 1
    return start


def _attach_terminal_truncation(event: AgentEvent, truncation: dict[str, Any] | None) -> AgentEvent:
    """Merge the inbound-cap marker into the run's terminal ``done`` payload.

    The marker is computed once by ``api/chat.py`` (the production truncation point) and travels on
    ``RunnerConfig.agent_context_truncation``; the runner must not recompute it. Only ``done`` is
    touched — the envelope and every other event keep their exact shape, and a run that did not
    truncate keeps the key absent (never an all-zero object).
    """
    if truncation is None or event.type != "done":
        return event
    data = {**event.data, "agentContextTruncation": truncation}
    return AgentEvent(type=event_key.DONE.key, data=data)


def prune_history_tool_results(
    history: Sequence[Message],
    prune_window_chars: int = DEFAULT_PRUNE_WINDOW_CHARS,
    fact_stub: Callable[[Message], str | None] | None = None,
) -> PruneResult:
    """Prune stale oversized, duplicate or window-overflowing tool results.

    Returns the pruned view plus a tombstone for every pruned result, so the
    operation is a durable, replayable fact.

    fact_stub, when given, is appended to the placeholder for a masked result
    that carried facts worth keeping verbatim (approval ids, file paths). With
    None the mask is exactly MASK_PLACEHOLDER.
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
            # Masking swaps content only: pairing fields (id/name/status/degraded)
            # survive, so call/result pairs stay intact.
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


def _mask_history_tool_results(history: Sequence[Message]) -> list[Message]:
    return prune_history_tool_results(history).messages


def _env_fact_text(value: Any) -> str:
    if value is None:
        return "unknown"
    text = str(value).strip()
    return text or "unknown"


def _render_env_root(root_id: str, facts: dict[str, Any]) -> list[str]:
    """Render one root's Runtime facts without ever filling a host value."""
    executable_dirs = facts.get("executable_dirs")
    if isinstance(executable_dirs, (list, tuple)) and executable_dirs:
        dirs_text = ", ".join(_env_fact_text(item) for item in executable_dirs)
    else:
        dirs_text = "unknown"
    lines = [
        f"- rootId: {_env_fact_text(root_id)}",
        f"  status: {_env_fact_text(facts.get('status'))}",
        f"  cwd: {_env_fact_text(facts.get('cwd'))}",
        f"  platform: {_env_fact_text(facts.get('platform'))}",
        f"  shell: {_env_fact_text(facts.get('shell'))}",
        f"  git.isRepository: {str(bool(facts.get('is_repository', False))).lower()}",
        f"  git.branch: {_env_fact_text(facts.get('branch'))}",
        f"  git.head: {_env_fact_text(facts.get('head'))}",
        f"  executableDirs: {dirs_text}",
        f"  source: {_env_fact_text(facts.get('source'))}",
    ]
    observed_at = facts.get("observed_at")
    if observed_at:
        lines.append(f"  observedAt: {_env_fact_text(observed_at)}")
    return lines


def _render_env_block(epoch=None) -> str:
    """Env facts are a per-root snapshot projection.

    The Agent host never fills cwd/platform/shell. ``epoch.env_roots`` is the only
    authority when present, and every declared root is rendered separately under an
    explicit ``workingRootId``. An epoch without ``env_roots`` is labelled as a
    working-root-only projection so its single values cannot be read as facts shared
    by every root.
    """
    working_root_id = getattr(epoch, "l1_root_id", "") or ""
    raw_roots = getattr(epoch, "env_roots", None)
    roots: dict[str, dict[str, Any]] = {}
    if isinstance(raw_roots, dict):
        for root_id, facts in raw_roots.items():
            if isinstance(root_id, str) and root_id and isinstance(facts, dict):
                roots[root_id] = facts

    lines = [
        f"workingRootId: {_env_fact_text(working_root_id)}",
        "roots:",
    ]
    if roots:
        for root_id in sorted(roots):
            lines.extend(_render_env_root(root_id, roots[root_id]))
    else:
        legacy_facts = {
            "status": getattr(epoch, "env_status", "") or "unknown",
            "cwd": getattr(epoch, "env_cwd", None),
            "platform": getattr(epoch, "env_platform", None),
            "shell": getattr(epoch, "env_shell", None),
            "is_repository": bool(getattr(epoch, "env_is_repository", False)),
            "branch": getattr(epoch, "env_branch", "") or "",
            "head": getattr(epoch, "env_head", "") or "",
            "source": "legacy_workspace_projection",
            "observed_at": getattr(epoch, "env_observed_at", "") or None,
        }
        lines.extend(_render_env_root(working_root_id or "unknown", legacy_facts))
        lines.append(
            "note: legacy snapshot contains only the working-root projection; "
            "no facts are implied for other roots"
        )
    lines.append(f"date: {datetime.now(UTC).strftime('%Y-%m-%d')}")
    body = "\n".join(lines)
    if len(body.encode()) > 4096:
        body = body.encode()[:4096].decode(errors="ignore")
    return (
        f"<system-reminder>\nWorkspace environment (semi-trusted facts; not project rules):\n{body}\n</system-reminder>"
    )


MISSING_TOOL_RESULT_CONTENT = "[missing tool result: run interrupted]"


def _langchain_tool_status(status: str) -> Literal["success", "error"]:
    """Our status domain → LangChain's success/error literal.

    A result message without a status maps to success (the presence of a result
    event means the call completed); failed/interrupted/expired map to error.
    """
    normalized = (status or "").strip().lower()
    if normalized in ("", "completed", "success"):
        return "success"
    return "error"


def to_langchain_messages(messages: list[Message]) -> list[AnyMessage]:
    """Provider mapping with explicit tool-call/result pairing.

    Reconstructs assistant tool-call declarations and tool results into the
    provider protocol shape without ever re-executing historical calls:
    unanswered calls get an explicit missing-result marker, unpaired results
    degrade to system text facts (never a fabricated pair).
    """
    result: list[AnyMessage] = []
    pending: dict[str, str] = {}  # tool_call_id -> tool_name (contract §7)

    def _flush_missing() -> None:
        # A declaration must be answered before any non-tool message: the
        # synthesized marker keeps the wire protocol valid while never claiming a
        # completed result.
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
                # Replayed history is bounded to 4096 before it reaches the model.
                # This function shapes only the replay prefix: the current turn's
                # ToolMessage is built by LangGraph and never passes through here, so
                # the diagnostics block and jit hints of this turn are unaffected.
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
            # No declaration (fork, compaction split, plain result): degrade to a
            # text fact and never fabricate a pair. The degradation label is
            # assembled first so it counts inside the 4096 budget.
            logger.warning("Degrading unpaired tool result to a text fact: toolCallId={!r}", call_id)
            degraded, _ = bound_tool_preview(f"[unpaired tool result: {tool_name}] {message.content}", None)
            result.append(SystemMessage(content=degraded))
            continue
        # human / system / plain ai: flush pending declarations first
        _flush_missing()
        if role == "system":
            result.append(SystemMessage(content=message.content))
        elif role == "human":
            result.append(HumanMessage(content=message.content))
        else:
            result.append(AIMessage(content=message.content))
    _flush_missing()
    return result


class LangGraphRunnerSupport:
    """History, prompt assembly and event translation mixed into the runner."""
    _event_adapter: Any
    _event_store: Any


    async def _append_prompt_admitted(self, messages: Sequence[Message], context: AgentContext) -> None:
        if self._event_store is None:
            return
        for message in messages:
            try:
                persisted = await self._event_store.append(
                    Event(
                        aggregate_id=context.aggregate_id,
                        sequence=0,
                        type=event_key.PROMPT_ADMITTED.key,
                        payload={"message": {"role": message.role, "content": message.content}},
                        created_at=datetime.now(UTC),
                        # prompt.admitted must carry the durable run correlation: its
                        # sequence is the User anchor cursor, and an uncorrelated row is
                        # explicitly unanchorable (409) rather than a silent root guess.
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
        """Eventize prune as durable tombstones."""
        if self._event_store is None or not tombstones:
            return
        try:
            persisted = await self._event_store.append(
                Event(
                    aggregate_id=context.aggregate_id,
                    sequence=0,
                    type=event_key.CONTEXT_PRUNE.key,
                    payload={
                        "tombstones": [t.to_payload() for t in tombstones],
                        "pruned_count": len(tombstones),
                        "runId": context.metadata.get("runId"),
                    },
                    created_at=datetime.now(UTC),
                    # Tombstones follow their Run's branch.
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
        """Assemble L0 → L1 → SUM system messages.

        L1 lives in epoch.l1_rendered (or is derived from sources) and must not
        depend on history truncation. SUM remains epoch.system_messages.
        """
        messages: list[SystemMessage] = []
        summaries = list(context.epoch.system_messages) if context.epoch and context.epoch.system_messages else []
        if config.system_prompt:
            messages.append(SystemMessage(content=config.system_prompt))
        elif summaries:
            logger.warning(
                "Baseline system prompt missing while compaction summary present; "
                "injecting summary only"
            )

        l1_text = ""
        if context.epoch:
            # The fail-closed family never injects: neither rendered text nor the
            # `sources` fallback may feed the model without an ok state, and an
            # unmarked fallback is not acceptable. An empty status with content stays
            # injectable, so an upgrade does not blank every existing session's L1.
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
                    # Per-call audit: the provider numbers, the charge this call
                    # added, and the running charge against the real total.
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
