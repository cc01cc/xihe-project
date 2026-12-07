"""Context projection abstraction.

`AgentContext` is the read-only snapshot that the Agent consumes. It is produced
by CP's `ContextProjectionService` from the Event Store and returned via the
`/snapshot` endpoint.
"""

from abc import ABC, abstractmethod
from dataclasses import dataclass, field, replace
from typing import Any

from xihe_agent.interfaces.context_apply import (
    AgentContextApplyMixin,
)
from xihe_agent.interfaces.context_epoch import (
    _ARG_PREFIX_CHARS,  # noqa: F401  re-exported
    _EPOCH_LIST_KEYS,  # noqa: F401  re-exported
    _EPOCH_TEXT_KEYS,  # noqa: F401  re-exported
    _JSON_PREVIEW_SUFFIX,  # noqa: F401  re-exported
    ARG_LIMIT,  # noqa: F401  re-exported
    JSON_PREVIEW_LIMIT,  # noqa: F401  re-exported
    ContextEpoch,
    ContextSource,
    ContextSourceType,  # noqa: F401  re-exported
    ParsedToolResult,  # noqa: F401  re-exported
    _bounded_json_preview,  # noqa: F401  re-exported
    _derive_l1_status,  # noqa: F401  re-exported
    _epoch_has_content,  # noqa: F401  re-exported
    _fit_marker_payload,  # noqa: F401  re-exported
    _pairing_field,
    _result_whitelist,  # noqa: F401  re-exported
    _snapshot_message,
    bound_tool_arguments,  # noqa: F401  re-exported
    compact_json,  # noqa: F401  re-exported
    message_from_dict,
    parse_tool_result,  # noqa: F401  re-exported
)
from xihe_agent.interfaces.event import Event
from xihe_agent.interfaces.message import TextMessage


# PLAN-0381 T1.1/T1.5 (frozen cross-language contract: evidence/m1-contract.md
# §3–§4). CP's ContextProjectionService mirrors these helpers — markers and
# limits must stay byte-identical for the same input.
@dataclass
class AgentContext(AgentContextApplyMixin):
    """Snapshot of a session context, projected from domain events."""

    aggregate_id: str
    latest_sequence: int = 0
    # Snapshot history is always concrete TextMessage (see message_from_dict
    # and every append site); the concrete type exposes tool-history fields
    # that builder/runner code reads without extra narrowing.
    messages: list[TextMessage] = field(default_factory=list)
    epoch: ContextEpoch | None = None
    runtime_state: dict[str, Any] = field(default_factory=dict)
    metadata: dict[str, Any] = field(default_factory=dict)
    _message_run_ids: dict[int, str] = field(default_factory=dict, repr=False)
    _native_replaced_hashes: dict[int, set[str]] = field(default_factory=dict, repr=False)
    _native_replaced_occurrences: dict[int, set[tuple[int, str]]] = field(default_factory=dict, repr=False)
    _blocked_native_runs: set[str] = field(default_factory=set, repr=False)
    # PLAN-0410 T2.3: the branch CP resolved for this snapshot ("" when the
    # snapshot predates branch awareness). The Agent never fills this itself.
    branch_id: str = ""

    def add_message(self, message: TextMessage) -> "AgentContext":
        self.messages.append(message)
        return self

    def set_epoch(self, epoch: ContextEpoch) -> "AgentContext":
        self.epoch = epoch
        return self

    def clear_runtime_state(self) -> "AgentContext":
        self.runtime_state.clear()
        return self

    def apply_event(self, event: Event) -> "AgentContext":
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
            # PLAN-294 M1: durable assistant reply (decision #2/#6). Applied
            # identically to llm.token so snapshots reconstruct the same
            # conversation either way.
            raw_message = payload.get("message")
            if isinstance(raw_message, dict) and any(
                key in raw_message for key in ("apiTypeId", "apiTypeVersion", "nativeRecords")
            ):
                native_message = replace(message_from_dict(raw_message), origin_sequence=event.sequence)
                if not run_id:
                    raise ValueError("Native history requires existing Run identity")
                import hashlib

                replaced_messages = [
                    message
                    for message in self.messages
                    if message.role in {"ai", "tool"} and self._message_run_ids.get(id(message)) == run_id
                ]
                occurrences = {(message.origin_sequence, message.tool_call_id) for message in replaced_messages}
                for message in replaced_messages:
                    occurrences.update(self._native_replaced_occurrences.get(id(message), set()))
                self._native_replaced_hashes[id(native_message)] = {
                    hashlib.sha256(message.content.encode("utf-8", errors="replace")).hexdigest()
                    for message in self.messages
                    if message.role in {"ai", "tool"} and self._message_run_ids.get(id(message)) == run_id
                }
                for message in replaced_messages:
                    self._native_replaced_hashes[id(native_message)].update(
                        self._native_replaced_hashes.get(id(message), set())
                    )
                self.messages = [
                    message
                    for message in self.messages
                    if message.role not in {"ai", "tool"} or self._message_run_ids.get(id(message)) != run_id
                ]
                if any(message.pruned for message in replaced_messages):
                    self._blocked_native_runs.add(run_id)
                if run_id not in self._blocked_native_runs:
                    self.messages.append(native_message)
                    self._native_replaced_occurrences[id(native_message)] = occurrences
            else:
                self._add_message_from_payload(payload, "ai")
        elif event_type == "tool.result":
            # PLAN-0381 T1.1/T1.5: pairing fields + shape-based result read.
            self._add_tool_result_message(payload)
        elif event_type == "tool.called":
            # PLAN-0381 T1.1: assistant tool-call declaration joins history
            # (contract §6 merge rule) — runtime_state keeps its legacy shape.
            self.runtime_state.setdefault("tool_calls", []).append(
                {
                    "call_id": _pairing_field(payload, "toolCallId", "call_id") or None,
                    "tool_name": _pairing_field(payload, "toolName", "tool_name") or None,
                    "tool_input": payload.get("arguments", payload.get("tool_input", {})),
                }
            )
            self._apply_tool_called(payload)
        elif event_type == "context.source_changed":
            # PLAN-0340: replace L1 half of epoch; never append into messages.
            self._apply_source_changed(payload)
        elif event_type in ("epoch.started", "epoch.replaced"):
            # PLAN-0382 T2.1: a new epoch keeps the observed env/source state
            # (CP setEpoch passthrough honors payload keys, else previous).
            prev_epoch = self.epoch
            self.epoch = ContextEpoch(
                epoch_id=payload.get("epoch_id", ""),
                baseline_hash=payload.get("baseline_hash", ""),
                system_messages=payload.get("system_messages", []),
                sources=[
                    ContextSource(
                        key=s["key"],
                        source_type=s.get("source_type", "agents_md"),
                        content=str(s.get("content") or ""),
                        content_hash=str(s.get("content_hash") or ""),
                    )
                    for s in payload.get("sources", [])
                    if isinstance(s, dict)
                ],
                source_hash=payload.get("source_hash", payload.get("baseline_hash", "")),
                summary_hash=payload.get("summary_hash", ""),
                l1_rendered=payload.get("l1_rendered", ""),
                l1_status=payload.get("l1_status", prev_epoch.l1_status if prev_epoch else ""),
                l1_root_id=payload.get(
                    "l1_root_id", prev_epoch.l1_root_id if prev_epoch else ""
                ),
                env_branch=prev_epoch.env_branch if prev_epoch else "",
                env_head=prev_epoch.env_head if prev_epoch else "",
                env_is_repository=prev_epoch.env_is_repository if prev_epoch else False,
                env_status=payload.get("env_status", prev_epoch.env_status if prev_epoch else ""),
                env_observed_at=payload.get("env_observed_at", prev_epoch.env_observed_at if prev_epoch else ""),
                env_cwd=payload.get("env_cwd", prev_epoch.env_cwd if prev_epoch else None),
                env_platform=payload.get("env_platform", prev_epoch.env_platform if prev_epoch else None),
                env_shell=payload.get("env_shell", prev_epoch.env_shell if prev_epoch else None),
                env_roots=(
                    {
                        str(root_id): dict(facts)
                        for root_id, facts in payload.get("env_roots", {}).items()
                        if isinstance(root_id, str) and isinstance(facts, dict)
                    }
                    if isinstance(payload.get("env_roots"), dict)
                    else (prev_epoch.env_roots if prev_epoch else {})
                ),
            )
        elif event_type == "runtime.state_cleared":
            self.clear_runtime_state()
        elif event_type == "session.forked":
            forked_from: dict[str, str] = {}
            if payload.get("source_session_id"):
                forked_from["source_session_id"] = payload["source_session_id"]
            if payload.get("anchor_message_id"):
                forked_from["anchor_message_id"] = payload["anchor_message_id"]
            self.metadata["forked_from"] = forked_from
            if "summary_seed" in payload:
                self._apply_fork_seed(payload)
        elif event_type in ("compaction.applied", "compaction.manual_applied"):
            # PLAN-0341 T1.4 (V4): summary lives only in epoch.system_messages
            # (SUM). messages is truncated to the keep-recent tail — never
            # receives the summary (no double-write).
            # PLAN-0410 D7-B1=C: manual compaction writes the branch-targeted
            # type but applies identically — both types carry the same payload.
            keep_from = max(0, len(self.messages) - 10)
            self._blocked_native_runs.update(
                self._message_run_ids[id(message)]
                for message in self.messages[:keep_from]
                if id(message) in self._message_run_ids and message.role in {"ai", "tool"}
            )
            self.messages = list(self.messages[keep_from:])
            prev = self.epoch or ContextEpoch(epoch_id="", baseline_hash="", system_messages=[])
            self.epoch = ContextEpoch(
                epoch_id=payload.get("contextEpoch", prev.epoch_id),
                baseline_hash=prev.baseline_hash,
                system_messages=[
                    "Conversation summary of compacted history:",
                    payload.get("summary", ""),
                ],
                sources=prev.sources,
                source_hash=prev.source_hash,
                summary_hash=payload.get("summaryHash", ""),
                l1_rendered=prev.l1_rendered,
                # PLAN-0382 T2.1: compaction must not drop env/source state
                # (mirrors CP applyCompaction — replay parity, current-state §2).
                l1_status=prev.l1_status,
                l1_root_id=prev.l1_root_id,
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
        elif event_type == "context.prune":
            # PLAN-0341 T1.2: anti-resurrection — replace matching tool results
            # with the placeholder so replay cannot restore pruned content.
            self._apply_prune_tombstones(payload)
        elif event_type == "context.env_updated":
            prev = self.epoch or ContextEpoch(epoch_id="", baseline_hash="", system_messages=[])
            env_roots = dict(prev.env_roots)
            if isinstance(payload.get("env_roots"), dict):
                env_roots = {
                    str(root_id): dict(facts)
                    for root_id, facts in payload["env_roots"].items()
                    if isinstance(root_id, str) and isinstance(facts, dict)
                }
            root_id = str(payload.get("root_id") or "")
            working_root_id = str(payload.get("working_root_id") or "")
            working_projection = (
                not root_id or not working_root_id or root_id == working_root_id
            )
            self.epoch = ContextEpoch(
                epoch_id=prev.epoch_id,
                baseline_hash=prev.baseline_hash,
                system_messages=prev.system_messages,
                sources=prev.sources,
                source_hash=prev.source_hash,
                summary_hash=prev.summary_hash,
                l1_rendered=prev.l1_rendered,
                env_branch=payload.get("branch", prev.env_branch)
                if working_projection else prev.env_branch,
                env_head=payload.get("head", prev.env_head)
                if working_projection else prev.env_head,
                env_is_repository=bool(payload.get("is_repository", prev.env_is_repository))
                if working_projection else prev.env_is_repository,
                # PLAN-0382: new keys copy-on-present (mirror CP applyEnvUpdated);
                # legacy events preserve the previous state/fact values.
                l1_status=prev.l1_status,
                l1_root_id=prev.l1_root_id,
                env_status=payload.get("env_status", prev.env_status)
                if working_projection else prev.env_status,
                env_observed_at=payload.get("env_observed_at", prev.env_observed_at)
                if working_projection else prev.env_observed_at,
                env_cwd=payload.get("env_cwd", prev.env_cwd)
                if working_projection else prev.env_cwd,
                env_platform=payload.get("env_platform", prev.env_platform)
                if working_projection else prev.env_platform,
                env_shell=payload.get("env_shell", prev.env_shell)
                if working_projection else prev.env_shell,
                env_roots=env_roots,
            )
        elif event_type == "taskplan.created":
            self.metadata["task_plan"] = {
                "run_id": payload.get("run_id"),
                "goal": payload.get("goal", ""),
                "items": [],
                "current_item_id": None,
                "state": "active",
            }
        elif event_type == "taskplan.updated":
            tp = self.metadata.get("task_plan", {})
            if "goal" in payload:
                tp["goal"] = payload["goal"]
            if "state" in payload:
                tp["state"] = payload["state"]
            if "current_item_id" in payload:
                tp["current_item_id"] = payload["current_item_id"]
            self.metadata["task_plan"] = tp
        elif event_type == "taskplan.item_added":
            tp = self.metadata.get("task_plan", {"items": []})
            items = tp.get("items", [])
            items.append(
                {
                    "id": payload.get("item_id"),
                    "title": payload.get("title", ""),
                    "status": "pending",
                    "position": len(items),
                }
            )
            tp["items"] = items
            self.metadata["task_plan"] = tp
        elif event_type == "taskplan.item_updated":
            tp = self.metadata.get("task_plan", {"items": []})
            item_id = payload.get("item_id")
            for item in tp.get("items", []):
                if item.get("id") == item_id:
                    if "status" in payload:
                        item["status"] = payload["status"]
                    if "evidence" in payload:
                        item["evidence"] = payload["evidence"]
                    break
            self.metadata["task_plan"] = tp
        elif event_type == "taskplan.item_completed":
            tp = self.metadata.get("task_plan", {"items": []})
            item_id = payload.get("item_id")
            for item in tp.get("items", []):
                if item.get("id") == item_id:
                    item["status"] = "completed"
                    item["evidence"] = payload.get("evidence", "")
                    break
            self.metadata["task_plan"] = tp
        elif event_type == "question.asked":
            questions = self.metadata.setdefault("questions", [])
            questions.append(
                {
                    "id": payload.get("question_id"),
                    "text": payload.get("text", ""),
                    "status": "pending",
                }
            )
        elif event_type == "question.answered":
            question_id = payload.get("question_id")
            for q in self.metadata.get("questions", []):
                if q.get("id") == question_id:
                    q["status"] = "answered"
                    q["answer"] = payload.get("answer", "")
                    break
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
        return self

    @classmethod
    def from_events(cls, aggregate_id: str, events: list[Event]) -> "AgentContext":
        """Reconstruct an AgentContext by replaying a list of events."""
        context = cls.empty(aggregate_id)
        for event in events:
            context.apply_event(event)
        return context

    def set_latest_sequence(self, sequence: int) -> "AgentContext":
        self.latest_sequence = sequence
        return self

    def to_snapshot(self) -> dict[str, Any]:
        """Serialize the snapshot to a transport-friendly dictionary."""
        return {
            "aggregate_id": self.aggregate_id,
            "latest_sequence": self.latest_sequence,
            "branch_id": self.branch_id,
            "messages": [_snapshot_message(m) for m in self.messages],
            "epoch": self._epoch_to_dict() if self.epoch else None,
            "runtime_state": self.runtime_state,
            "metadata": self.metadata,
        }

    @classmethod
    def empty(cls, aggregate_id: str) -> "AgentContext":
        return cls(aggregate_id=aggregate_id)

class ContextProvider(ABC):
    """Abstract provider that loads an `AgentContext` snapshot."""

    @abstractmethod
    async def load(
        self,
        aggregate_id: str,
        after_sequence: int = 0,
        run_id: str | None = None,
    ) -> AgentContext:
        """Load the projected context for the aggregate.

        PLAN-0410 T2.3: when `run_id` is given, CP scopes the snapshot to that
        Run's branch; the returned context is the ONLY history the runner may
        consume (never a Session-wide reread).
        """
        ...
