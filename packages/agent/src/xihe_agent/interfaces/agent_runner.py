"""AgentRunner abstraction.

Replaces direct usage of LangGraph `create_react_agent` / `CompiledStateGraph` in
the agent orchestration layer. Implementations are free to use LangGraph, Mastra,
or any other engine behind this interface.
"""

import asyncio
from abc import ABC, abstractmethod
from collections.abc import AsyncIterator
from dataclasses import dataclass, field
from typing import TYPE_CHECKING, Any

from xihe_agent.interfaces.message import Message

if TYPE_CHECKING:
    from xihe_agent.context.loop_detection import LoopThresholds
    from xihe_agent.interfaces.context import AgentContext
    from xihe_agent.interfaces.tool import BaseAgentTool


@dataclass(frozen=True)
class AgentEvent:
    """Uniform event emitted to the UI via SSE.

    This is the protocol-level event, distinct from the Event Sourcing domain
    events defined in `interfaces.event`.
    """

    # "token" | "tool_call" | "tool_result" | "approval_request" | "status" | "error" | "done"
    # | "transport_progress" | "transport_attempt" (bounded transport telemetry)
    # | "provider_request_fingerprint" (first-step provider body fingerprint)
    type: str
    data: dict[str, Any]


@dataclass(frozen=True)
class RunBudget:
    """Effective cumulative budget for one ChatRun.

    Resolved from the CP ``agent-config`` config (merged effective + run
    overrides) and clamped by the instance-only ceilings at consumption time
    (``ceiling > 0 ? min(value, ceiling) : value``); the runner only enforces.
    A zero value disables that dimension (observation-only): the runner still
    counts and reports it, but never stops the run.

    - ``max_turns``: 1 turn = 1 LLM call (the ``llm_usage`` event, emitted
      once per ``on_chat_model_end``).
    - ``max_elapsed_seconds``: wall-clock of the run, excluding approval /
      human waits (waiting for a person is not "running away").
    - ``max_tokens``: cumulative budget charge, i.e. ``RunUsage.budget_consumed``
      under ``budget_accounting``. With ``cumulative`` it is exactly
      ``RunUsage.total_tokens``; with ``growth`` a cached input
      prefix is not re-charged, and a provider that reports no cache counter is
      charged in full (fail-open: the worst case is a full charge).
    """

    max_turns: int = 0
    max_elapsed_seconds: int = 0
    max_tokens: int = 0
    budget_accounting: str = "growth"


@dataclass(frozen=True)
class RunnerConfig:
    """Configuration for a single agent run."""

    model: str
    system_prompt: str
    tools: list["BaseAgentTool"]
    context: "AgentContext | None" = None
    metadata: dict[str, Any] = field(default_factory=dict)
    # CP-resolved run budget; None = no budget (no enforcement).
    budget: RunBudget | None = None
    # CP-resolved loop/no-progress thresholds; None = code defaults.
    # ``loop_exempt_tools`` is the effective exempt set (builtin ∪ configured).
    loop: "LoopThresholds | None" = None
    loop_exempt_tools: frozenset[str] | None = None
    # When set, stream() must observe it and terminate the
    # LangGraph run, emitting error(code=cancelled) before usage.
    cancel_event: asyncio.Event | None = None
    # Fixed cumulative chars of tool results to keep before prune.
    prune_window_chars: int = 80_000
    # Hybrid compaction switch (model-config.contextCompaction).
    # 'off' also disables this runner's assembly-fuse prune; 'budget' and
    # 'overflow' both prune here — the fuse already bounds this list, so the token
    # trigger belongs to api/chat.py (the production truncation point).
    compaction_mode: str = "overflow"
    # The CP-given branch of this run's context; the prompt is
    # assembled from that branch's snapshot and a mismatch with the loaded
    # AgentContext fails closed instead of silently re-reading the Session.
    branch_id: str = ""
    # Messages already contain the ordered per-dispatch projection.
    template_context: bool = False
    # Current user prompt only; template-context messages may also contain prior
    # history, which must not be re-appended as fresh prompt.admitted events.
    admitted_prompt: str | None = None
    # Queue carrying the model's provider transport telemetry events
    # (populated by the transport_sink bound at model construction). The runner
    # fans these into the same SSE event stream; None keeps the run untouched.
    transport_events: asyncio.Queue[AgentEvent] | None = None
    # An internally admitted continuation carries CP-owned lineage,
    # checkpoint and side-effect IDs. These fields are never public client input.
    continuation: dict[str, Any] | None = None
    checkpoint_saver: Any | None = None
    # Optional Guidance consumer (agent_runner.guidance.GuidanceConsumer).
    # Typed as Any to keep interfaces/ free of agent_runner/langchain imports.
    guidance: Any | None = None
    # The run's inbound-cap marker in wire shape
    # (``Truncation.to_wire()``), or None when nothing was dropped. The runner merges it into the
    # terminal ``done`` payload (``agentContextTruncation``) — the value must come from the same
    # truncation that was applied to ``context.messages``, never be recomputed here.
    agent_context_truncation: dict[str, Any] | None = None


class AgentRunner(ABC):
    """Abstract agent executor."""

    @abstractmethod
    def stream(
        self,
        messages: list[Message],
        config: RunnerConfig,
    ) -> AsyncIterator[AgentEvent]:
        """Stream agent events for the given conversation.

        Implementations are async generators; callers iterate directly with
        ``async for`` (no ``await``).
        """
        ...

    @abstractmethod
    async def create_agent(
        self,
        tools: list["BaseAgentTool"],
        config: RunnerConfig,
    ) -> str:
        """Create an agent instance and return its agent_id."""
        ...
