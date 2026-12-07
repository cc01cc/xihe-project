"""Context projection abstraction.

`AgentContext` is the read-only snapshot that the Agent consumes. It is produced
by CP's `ContextProjectionService` from the Event Store and returned via the
`/snapshot` endpoint.
"""

from abc import ABC, abstractmethod
from dataclasses import dataclass, field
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
    ContextSource,  # noqa: F401  re-exported
    ContextSourceType,  # noqa: F401  re-exported
    ParsedToolResult,  # noqa: F401  re-exported
    _bounded_json_preview,  # noqa: F401  re-exported
    _derive_l1_status,  # noqa: F401  re-exported
    _epoch_has_content,  # noqa: F401  re-exported
    _fit_marker_payload,  # noqa: F401  re-exported
    _result_whitelist,  # noqa: F401  re-exported
    _snapshot_message,
    bound_tool_arguments,  # noqa: F401  re-exported
    compact_json,  # noqa: F401  re-exported
    message_from_dict,  # noqa: F401  re-exported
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
