"""Context event application: fold CP events into the run's context state.

`apply_event` here owns the dispatch and the run-id bookkeeping; the per-event bodies
live in `context_apply_events` and are mixed in. `context.py` re-exports these names, so
existing import paths keep resolving.
"""

from __future__ import annotations

import hashlib
from dataclasses import replace
from typing import TYPE_CHECKING, Any, cast

from xihe_agent.interfaces.context_apply_events import (
    QUESTION_EVENTS,
    TASKPLAN_EVENTS,
    AgentContextEventHandlers,
)
from xihe_agent.interfaces.context_epoch import (
    ContextEpoch,
    ContextSource,
    _derive_l1_status,
    _epoch_has_content,
    message_from_dict,
)
from xihe_agent.interfaces.event import Event
from xihe_agent.interfaces.message import TextMessage

if TYPE_CHECKING:  # the runtime class is the re-export host; only the name is needed here
    from xihe_agent.interfaces.context import AgentContext


class AgentContextApplyMixin(AgentContextEventHandlers):
    """Methods moved out of AgentContext.

    The host class (`AgentContext`) declares the fields below; this mixin only
    reads them, so they are restated here as the mixin's own attribute surface
    (a same-name annotation on the concrete class wins at runtime).
    """

    # Host fields (annotation only).
    aggregate_id: str
    branch_id: str
    epoch: ContextEpoch | None

    def set_latest_sequence(self, sequence: int) -> AgentContext:
        raise NotImplementedError

    def clear_runtime_state(self) -> AgentContext:
        raise NotImplementedError
    latest_sequence: int
    messages: list[TextMessage]
    metadata: dict[str, Any]
    runtime_state: dict[str, Any]
    # Host-private counters.
    _blocked_native_runs: Any
    _message_run_ids: Any
    _native_replaced_hashes: Any
    _native_replaced_occurrences: Any

    def __init__(self, *args: Any, **kwargs: Any) -> None:
        # Never instantiated on its own: the concrete class provides __init__.
        raise NotImplementedError

    def _apply_prune_tombstones(self, payload: dict[str, Any]) -> None:
        tombstones = payload.get("tombstones") or []
        if not tombstones:
            return
        pruned_hashes = {t["content_hash"] for t in tombstones if isinstance(t, dict) and t.get("content_hash")}
        targets = [
            (
                t["sequence"] if type(t.get("sequence")) is int and t["sequence"] > 0 else 0,
                str(t.get("tool_call_id") or ""),
            )
            for t in tombstones
            if isinstance(t, dict)
        ]
        precise = any(sequence or call_id for sequence, call_id in targets)
        if not precise and not pruned_hashes:
            return

        def occurrence_hit(sequence: int, call_id: str) -> bool:
            # A known event sequence is authoritative. Preserve each tuple:
            # reusing a tool-call id in another Run must not widen this target.
            return any(
                sequence == target_sequence and (not target_call_id or call_id == target_call_id)
                if target_sequence
                else bool(target_call_id and call_id == target_call_id)
                for target_sequence, target_call_id in targets
            )

        def hit(message: TextMessage) -> bool:
            if precise:
                return occurrence_hit(message.origin_sequence, message.tool_call_id) or any(
                    occurrence_hit(sequence, call_id)
                    for sequence, call_id in self._native_replaced_occurrences.get(id(message), set())
                )
            digest = hashlib.sha256(message.content.encode("utf-8", errors="replace")).hexdigest()
            return digest in pruned_hashes or bool(self._native_replaced_hashes.get(id(message), set()) & pruned_hashes)

        placeholder = "[old tool result cleared]"
        retained: list[TextMessage] = []
        for message in self.messages:
            if not precise and message.native_records is None and message.role != "tool":
                retained.append(message)
                continue
            if not hit(message):
                retained.append(message)
                continue
            run_id = self._message_run_ids.get(id(message))
            if run_id:
                self._blocked_native_runs.add(run_id)
            if message.native_records is not None or message.role != "tool":
                continue
            if not message.content.strip() or message.content.startswith("[old tool result"):
                retained.append(message)
            else:
                retained.append(replace(message, content=placeholder, pruned=True))
        self.messages = retained

    def _apply_source_changed(self, payload: dict[str, Any]) -> None:
        status = payload.get("status", "updated")
        # Canonical l1_status — the explicit key wins; unmarked
        # events derive (created/updated→ok, failed/missing/unavailable direct).
        l1_status = _derive_l1_status(payload, status)
        prev = self.epoch or ContextEpoch(epoch_id="", baseline_hash="", system_messages=[])
        if l1_status in ("failed", "missing", "unavailable"):
            # Fail-closed family: clear the slot WITH its state mark and
            # drop the ``sources`` array too — replay must never fall back
            # to it unmarked. Env facts survive the clear.
            self.epoch = ContextEpoch(
                epoch_id=prev.epoch_id,
                baseline_hash="",
                system_messages=prev.system_messages,
                sources=[],
                source_hash="",
                summary_hash=prev.summary_hash,
                l1_rendered="",
                l1_status=l1_status,
                l1_root_id=str(payload.get("root_id") or payload.get("working_root_id")
                              or prev.l1_root_id or ""),
                env_branch=prev.env_branch,
                env_head=prev.env_head,
                env_is_repository=prev.env_is_repository,
                env_status=prev.env_status,
                env_observed_at=prev.env_observed_at,
                env_cwd=prev.env_cwd,
                env_platform=prev.env_platform,
                env_shell=prev.env_shell,
                env_roots=prev.env_roots,
            )
            self.metadata["context_sources"] = {
                "status": status,
                "source_hash": "",
            }
            return
        sources = [
            ContextSource(
                key=s.get("key", ""),
                source_type=s.get("source_type", "agents_md"),
                content=s.get("content", ""),
                content_hash=s.get("content_hash", ""),
            )
            for s in payload.get("sources", [])
            if isinstance(s, dict)
        ]
        source_hash = payload.get("source_hash", payload.get("baseline_hash", ""))
        self.epoch = ContextEpoch(
            epoch_id=prev.epoch_id,
            baseline_hash=source_hash,
            system_messages=prev.system_messages,
            sources=sources,
            source_hash=source_hash,
            summary_hash=prev.summary_hash,
            l1_rendered=payload.get("rendered_text", ""),
            l1_status=l1_status,
            l1_root_id=str(payload.get("root_id") or payload.get("working_root_id")
                          or prev.l1_root_id or ""),
            env_branch=prev.env_branch,
            env_head=prev.env_head,
            env_is_repository=prev.env_is_repository,
            env_status=prev.env_status,
            env_observed_at=prev.env_observed_at,
            env_cwd=prev.env_cwd,
            env_platform=prev.env_platform,
            env_shell=prev.env_shell,
            env_roots=prev.env_roots,
        )
        self.metadata["context_sources"] = {
            "status": status,
            "source_hash": source_hash,
        }

    def apply_event(self, event: Event) -> AgentContext:
        """Apply a domain event to reconstruct this context snapshot."""
        self.set_latest_sequence(event.sequence)
        payload = event.payload
        event_type = event.type
        before_messages = {id(message) for message in self.messages}
        run_id = str(payload.get("runId") or event.correlation_id or "")

        if event_type == "session.created":
            self.metadata.setdefault("workspace_id", payload.get("workspace_id"))
            self.metadata.setdefault("user_id", payload.get("user_id"))
            if payload.get("epoch_id"):
                self.epoch = ContextEpoch(
                    epoch_id=payload["epoch_id"],
                    baseline_hash=payload.get("baseline_hash", ""),
                    system_messages=payload.get("system_messages", []),
                )
        elif event_type == "prompt.admitted":
            self._add_message_from_payload(payload, "human")
        elif event_type == "llm.token":
            self._add_message_from_payload(payload, "ai")
        elif event_type == "assistant.responded":
            # Durable assistant reply; applied identically to llm.token so snapshots
            # reconstruct the same conversation either way.
            self._apply_assistant_responded(payload, run_id, event.sequence)
        elif event_type == "tool.result":
            # Pairing fields + shape-based result read.
            self._add_tool_result_message(payload)
        elif event_type == "tool.called":
            # Assistant tool-call declaration joins history
            # (contract §6 merge rule) — runtime_state keeps its existing shape.
            self._apply_tool_called_event(payload)
        elif event_type == "context.source_changed":
            # Replace the L1 half of the epoch; never append into messages.
            self._apply_source_changed(payload)
        elif event_type in ("epoch.started", "epoch.replaced"):
            self._apply_epoch_event(payload)
        elif event_type == "runtime.state_cleared":
            self.clear_runtime_state()
        elif event_type == "session.forked":
            self._apply_session_forked(payload)
        elif event_type in ("compaction.applied", "compaction.manual_applied"):
            self._apply_compaction_event(payload)
        elif event_type == "context.prune":
            # Anti-resurrection — replace matching tool results
            # with the placeholder so replay cannot restore pruned content.
            self._apply_prune_tombstones(payload)
        elif event_type == "context.env_updated":
            self._apply_env_updated(payload)
        elif event_type in TASKPLAN_EVENTS:
            self._apply_taskplan_event(event_type, payload)
        elif event_type in QUESTION_EVENTS:
            self._apply_question_event(event_type, payload)
        for message in self.messages:
            if id(message) not in before_messages and run_id:
                self._message_run_ids[id(message)] = run_id
        live_ids = {id(message) for message in self.messages}
        self._message_run_ids = {key: value for key, value in self._message_run_ids.items() if key in live_ids}
        self._native_replaced_hashes = {
            key: value for key, value in self._native_replaced_hashes.items() if key in live_ids
        }
        self._native_replaced_occurrences = {
            key: value for key, value in self._native_replaced_occurrences.items() if key in live_ids
        }
        return cast("AgentContext", self)

    @classmethod
    def from_snapshot(cls, snapshot: dict[str, Any]) -> AgentContext:
        # `cls` is the concrete `AgentContext` at runtime; mypy only sees this
        # mixin here, so the construction site is typed through `Any`.
        host: Any = cls
        ctx: Any = host(
            aggregate_id=snapshot["aggregate_id"],
            latest_sequence=snapshot.get("latest_sequence", 0),
            runtime_state=snapshot.get("runtime_state", {}),
            metadata=snapshot.get("metadata", {}),
            branch_id=snapshot.get("branch_id", "") or "",
        )
        for raw in snapshot.get("messages", []):
            ctx.messages.append(message_from_dict(raw))
        epoch_raw = snapshot.get("epoch")
        # See _epoch_has_content — an all-empty epoch object is
        # CP's placeholder, not a baseline, and must not become a ContextEpoch.
        if epoch_raw and _epoch_has_content(epoch_raw):
            raw_env_roots = epoch_raw.get("env_roots")
            env_roots = (
                {
                    str(root_id): dict(facts)
                    for root_id, facts in raw_env_roots.items()
                    if isinstance(root_id, str) and isinstance(facts, dict)
                }
                if isinstance(raw_env_roots, dict)
                else {}
            )
            ctx.epoch = ContextEpoch(
                epoch_id=epoch_raw.get("epoch_id", ""),
                baseline_hash=epoch_raw.get("baseline_hash", epoch_raw.get("source_hash", "")),
                system_messages=epoch_raw.get("system_messages", []),
                sources=[
                    ContextSource(
                        key=s.get("key", ""),
                        source_type=s.get("source_type", "agents_md"),
                        content=s.get("content", ""),
                        content_hash=s.get("content_hash", ""),
                    )
                    for s in epoch_raw.get("sources", epoch_raw.get("l1_sources", []))
                    if isinstance(s, dict) and s.get("key")
                ],
                source_hash=epoch_raw.get("source_hash", ""),
                summary_hash=epoch_raw.get("summary_hash", ""),
                l1_rendered=epoch_raw.get("l1_rendered", ""),
                # Env/source state + Runtime facts round-trip
                # (absent keys keep the ""/None defaults → inference from absence).
                # The three env fields round-trip too: both codec ends read and write
                # them (current-state §2).
                env_branch=epoch_raw.get("env_branch", ""),
                env_head=epoch_raw.get("env_head", ""),
                env_is_repository=bool(epoch_raw.get("env_is_repository", False)),
                l1_status=epoch_raw.get("l1_status", ""),
                env_status=epoch_raw.get("env_status", ""),
                env_observed_at=epoch_raw.get("env_observed_at") or "",
                env_cwd=epoch_raw.get("env_cwd"),
                env_platform=epoch_raw.get("env_platform"),
                env_shell=epoch_raw.get("env_shell"),
                l1_root_id=str(epoch_raw.get("l1_root_id", "") or ""),
                env_roots=env_roots,
            )
        return ctx

    def _epoch_to_dict(self) -> dict[str, Any]:
        if self.epoch is None:
            return {}
        epoch = self.epoch
        out: dict[str, Any] = {
            "epoch_id": epoch.epoch_id,
            "baseline_hash": epoch.baseline_hash,
            "system_messages": epoch.system_messages,
            "source_hash": epoch.source_hash,
            "summary_hash": epoch.summary_hash,
            "l1_rendered": epoch.l1_rendered,
            "sources": [
                {
                    "key": s.key,
                    "source_type": s.source_type,
                    "content": s.content,
                    "content_hash": s.content_hash,
                }
                for s in epoch.sources
            ],
            "l1_sources": [
                {
                    "key": s.key,
                    "source_type": s.source_type,
                    "content": s.content,
                    "content_hash": s.content_hash,
                }
                for s in epoch.sources
            ],
        }
        # Emit only non-default state/fact keys so an absent key
        # round-trips as absent (inference from absence depends on it).
        if epoch.env_branch:
            out["env_branch"] = epoch.env_branch
        if epoch.env_head:
            out["env_head"] = epoch.env_head
        if epoch.env_is_repository:
            out["env_is_repository"] = True
        if epoch.l1_status:
            out["l1_status"] = epoch.l1_status
        if epoch.l1_root_id:
            out["l1_root_id"] = epoch.l1_root_id
        if epoch.env_status:
            out["env_status"] = epoch.env_status
        if epoch.env_observed_at:
            out["env_observed_at"] = epoch.env_observed_at
        if epoch.env_cwd is not None:
            out["env_cwd"] = epoch.env_cwd
        if epoch.env_platform is not None:
            out["env_platform"] = epoch.env_platform
        if epoch.env_shell is not None:
            out["env_shell"] = epoch.env_shell
        if epoch.env_roots:
            out["env_roots"] = epoch.env_roots
        return out
