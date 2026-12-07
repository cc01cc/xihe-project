"""Support module split out of `langgraph_runner.py` (task-1335).

Moved verbatim; the original module re-exports these names so existing
imports keep resolving.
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

MASK_PLACEHOLDER = "[old tool result cleared]"


TOOL_RESULT_MASK_CHARS = 2000


KEEP_RECENT_TAIL = 10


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
    return AgentEvent(type=event_key.DONE.key, data=data)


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
    """PLAN-0382 T2.2 + task-2090: env facts are a per-root snapshot projection.

    The Agent host never fills cwd/platform/shell. ``epoch.env_roots`` is the only
    authority when present, and every declared root is rendered separately under an
    explicit ``workingRootId``. Legacy epochs (no ``env_roots``) are labelled as a
    working-root-only projection so their single values cannot be read as facts shared
    by every root. ``date`` is a neutral clock fact (design §3).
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


class LangGraphRunnerSupport:
    """Methods moved out of LangGraphRunner."""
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
                    type=event_key.CONTEXT_PRUNE.key,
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
