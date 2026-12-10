"""Wave 3 parent/child join: the Agent-side pause side channel (task-2274).

The parent Run pauses after its ``spawn_agent`` tool batch, i.e. the graph checkpoint sits
on the barrier node between tools and the next model call. The child results come back on the
continuation envelope as ``childResults``. Each result replaces the content of the original
``ToolMessage`` **by message id**; no second ToolMessage is appended for the same
``tool_call_id`` (LangGraph would otherwise feed the model two results).

The spawn acknowledgement is stored as a versioned, field-allowlisted checkpoint-safe JSON
document. It carries ``toolCallId`` -- the CP MCP invocation key, which is LangChain's tool
callback run id, not the provider ``tool_call_id``. That is what lets one child result be
matched to exactly one original ToolMessage using graph state alone.
"""

from __future__ import annotations

import json
from typing import Any
from uuid import UUID

from langchain.agents.middleware import AgentMiddleware
from langchain_core.messages import AIMessage, BaseMessage, ToolMessage
from langgraph.types import interrupt
from loguru import logger

from xihe_agent.interfaces.tool import (
    CHECKPOINT_SAFE_OUTPUT_PREFIX,
    CHECKPOINT_SAFE_OUTPUT_SCHEMA_KEY,
    CHECKPOINT_SAFE_OUTPUT_SUFFIX,
    CheckpointSafeToolSchema,
    strict_json_loads,
    unwrap_checkpoint_safe_tool_output,
)

SPAWN_TOOL_NAME = "spawn_agent"
SPAWN_TOOL_CALL_ID_KEY = "toolCallId"
SPAWN_BARRIER_NODE_NAME = "spawn_barrier.before_model"
SPAWN_BARRIER_REASON = "spawn_agent_pending"

MAX_CHILD_RESULTS = 32
MAX_CHILD_SUMMARY_CHARS = 4000
CHILD_TERMINAL_STATES = frozenset({"succeeded", "failed", "partial", "ambiguous", "cancelled"})

_CHILD_RESULT_FIELDS = frozenset(
    {
        "toolCallId",
        "childSessionId",
        "childRunId",
        "state",
        "summary",
        "errorCode",
        "truncated",
    }
)

SPAWN_AGENT_CHECKPOINT_SAFE_SCHEMA = CheckpointSafeToolSchema(
    version="xihe.spawn-agent.v1",
    input_schema={
        "type": "object",
        "properties": {"prompt": {"type": "string", "maxLength": 65536}},
        "required": ["prompt"],
        "additionalProperties": False,
    },
    output_schema={
        "type": "object",
        "properties": {
            # Successful acknowledgement returned by the CP-owned spawn tool.
            "sessionId": {"type": "string", "maxLength": 64},
            "runId": {"type": "string", "maxLength": 64},
            "principalId": {"type": "string", "maxLength": 64},
            "workspaceId": {"type": "string", "maxLength": 64},
            "entityRefs": {
                "type": "array",
                "maxItems": 20,
                "items": {
                    "type": "object",
                    "properties": {
                        "kind": {"type": "string", "maxLength": 32},
                        "id": {"type": "string", "maxLength": 128},
                        "workspaceId": {"type": "string", "maxLength": 64},
                        "label": {"type": "string", "maxLength": 200},
                    },
                    "required": [],
                    "additionalProperties": False,
                },
            },
            # Join identity (injected by the tool adapter; the CP acks do not repeat it).
            SPAWN_TOOL_CALL_ID_KEY: {"type": "string", "maxLength": 64},
            # Terminal child result that replaces the acknowledgement content.
            "childSessionId": {"type": "string", "maxLength": 64},
            "childRunId": {"type": "string", "maxLength": 64},
            "state": {"type": "string", "maxLength": 16},
            "summary": {"type": "string", "maxLength": MAX_CHILD_SUMMARY_CHARS},
            "errorCode": {"type": "string", "maxLength": 64},
            "truncated": {"type": "boolean"},
        },
        "required": [],
        "additionalProperties": False,
    },
)


class SpawnJoinError(ValueError):
    """A malformed or unreconcilable child result set. Always fail closed."""


def _checkpoint_unavailable(saver: Any) -> bool:
    """True when the CP saver already refused a checkpoint write for this run."""

    flag = getattr(saver, "_unsafe_state_seen", None)
    is_set = getattr(flag, "is_set", None)
    return bool(callable(is_set) and is_set())


def _canonical_uuid(value: Any, label: str) -> str:
    if not isinstance(value, str):
        raise SpawnJoinError(f"child result {label} is invalid")
    try:
        parsed = str(UUID(value))
    except ValueError as exc:
        raise SpawnJoinError(f"child result {label} is invalid") from exc
    if parsed != value:
        raise SpawnJoinError(f"child result {label} is not canonical")
    return parsed


def _error_code(value: Any) -> str | None:
    if value is None:
        return None
    if (
        not isinstance(value, str)
        or not value
        or len(value) > 64
        or not value[0].isalpha()
        or not value.isascii()
        or any(ch not in "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_" for ch in value)
    ):
        raise SpawnJoinError("child result errorCode is invalid")
    return value


def validate_child_results(value: Any) -> list[dict[str, Any]]:
    """Validate ``continuation.childResults`` and return a normalized copy.

    Unknown keys are rejected, not ignored. Duplicate ``toolCallId``/``childRunId`` are
    rejected because the replacement is keyed by them. ``summary`` may be null (the child
    produced no assistant text); it normalizes to ``""`` so the checkpoint-safe schema stays
    a plain JSON type system.
    """

    if not isinstance(value, list) or not (1 <= len(value) <= MAX_CHILD_RESULTS):
        raise SpawnJoinError("child results are invalid")
    normalized: list[dict[str, Any]] = []
    seen_calls: set[str] = set()
    seen_runs: set[str] = set()
    for item in value:
        if not isinstance(item, dict) or set(item) != _CHILD_RESULT_FIELDS:
            raise SpawnJoinError("child result fields are invalid")
        tool_call_id = _canonical_uuid(item.get("toolCallId"), "toolCallId")
        child_session_id = _canonical_uuid(item.get("childSessionId"), "childSessionId")
        child_run_id = _canonical_uuid(item.get("childRunId"), "childRunId")
        state = item.get("state")
        if state not in CHILD_TERMINAL_STATES:
            raise SpawnJoinError("child result state is invalid")
        summary = item.get("summary")
        if summary is None:
            summary = ""
        if not isinstance(summary, str) or len(summary) > MAX_CHILD_SUMMARY_CHARS:
            raise SpawnJoinError("child result summary is invalid")
        truncated = item.get("truncated")
        if type(truncated) is not bool:
            raise SpawnJoinError("child result truncated flag is invalid")
        if tool_call_id in seen_calls:
            raise SpawnJoinError("child result toolCallId is duplicated")
        if child_run_id in seen_runs:
            raise SpawnJoinError("child result childRunId is duplicated")
        seen_calls.add(tool_call_id)
        seen_runs.add(child_run_id)
        normalized.append(
            {
                "toolCallId": tool_call_id,
                "childSessionId": child_session_id,
                "childRunId": child_run_id,
                "state": state,
                "summary": summary,
                "errorCode": _error_code(item.get("errorCode")),
                "truncated": truncated,
            }
        )
    return normalized


def child_result_body(result: dict[str, Any]) -> str:
    """Canonical JSON body for one child result (``errorCode`` omitted when absent)."""

    payload = {key: value for key, value in result.items() if value is not None}
    return json.dumps(payload, ensure_ascii=False, sort_keys=True, separators=(",", ":"))


def is_spawn_ack(content: str) -> bool:
    """True only for the CP-owned spawn ack shape (child session + run ids)."""

    try:
        payload = strict_json_loads(content)
    except ValueError:
        return False
    return (
        isinstance(payload, dict)
        and isinstance(payload.get("sessionId"), str)
        and isinstance(payload.get("runId"), str)
    )


def checkpoint_safe_child_result(result: dict[str, Any]) -> str:
    return f"{CHECKPOINT_SAFE_OUTPUT_PREFIX}{child_result_body(result)}{CHECKPOINT_SAFE_OUTPUT_SUFFIX}"


def _last_ai_message(messages: list[BaseMessage]) -> AIMessage | None:
    for message in reversed(messages):
        if isinstance(message, AIMessage):
            return message
    return None


def _single_tool_message(messages: list[BaseMessage], tool_call_id: str) -> ToolMessage | None:
    found = [
        message for message in messages if isinstance(message, ToolMessage) and message.tool_call_id == tool_call_id
    ]
    if len(found) > 1:
        raise SpawnJoinError("spawn tool result is ambiguous")
    return found[0] if found else None


def _ack_tool_call_id(message: ToolMessage) -> str | None:
    """Return the CP invocation key stored in a checkpoint-safe spawn ack, or ``None``.

    ``None`` is a failed/refused spawn (its ToolMessage is not a checkpoint-safe ack); the
    model must see that failure and continue instead of parking the parent on a join.
    """

    if message.additional_kwargs.get(CHECKPOINT_SAFE_OUTPUT_SCHEMA_KEY) != (SPAWN_AGENT_CHECKPOINT_SAFE_SCHEMA.version):
        # A plain (refused/failed) result is wrapped in the same untrusted envelope as a
        # checkpoint-safe ack; only the schema marker distinguishes them.
        return None
    body = unwrap_checkpoint_safe_tool_output(message.content)
    if body is None:
        return None
    try:
        payload = strict_json_loads(body)
    except ValueError as exc:
        raise SpawnJoinError("spawn acknowledgement is malformed") from exc
    if not isinstance(payload, dict):
        raise SpawnJoinError("spawn acknowledgement is malformed")
    if not isinstance(payload.get("sessionId"), str) or not isinstance(payload.get("runId"), str):
        # A replaced child-result body and a failed spawn both lack the ack shape.
        return None
    raw = payload.get(SPAWN_TOOL_CALL_ID_KEY)
    if raw is None:
        return None
    return _canonical_uuid(raw, "toolCallId")


def _joinable_spawn_messages(messages: list[BaseMessage]) -> dict[str, ToolMessage]:
    """CP invocation key -> original ToolMessage for the last assistant batch.

    Only successful spawn acks appear: a refused spawn already has a terminal tool result
    for the model to act on and must not suspend the parent.
    """
    ai = _last_ai_message(messages)
    if ai is None:
        return {}
    joinable: dict[str, ToolMessage] = {}
    for call in ai.tool_calls:
        if call.get("name") != SPAWN_TOOL_NAME:
            continue
        call_id = call.get("id")
        if not isinstance(call_id, str) or not call_id:
            raise SpawnJoinError("spawn tool call id is invalid")
        message = _single_tool_message(messages, call_id)
        if message is None:
            raise SpawnJoinError("spawn tool result is missing")
        tool_call_id = _ack_tool_call_id(message)
        if tool_call_id is None:
            continue
        if tool_call_id in joinable:
            raise SpawnJoinError("spawn tool result identity is duplicated")
        joinable[tool_call_id] = message
    return joinable


def pending_spawn_results(messages: list[BaseMessage]) -> list[str]:
    """Tool call ids of the last assistant batch that are waiting on a child join."""

    return list(_joinable_spawn_messages(messages))


def plan_child_result_messages(
    messages: list[BaseMessage],
    child_results: list[dict[str, Any]],
) -> list[ToolMessage]:
    """Build replacement ToolMessages keyed by the original message id.

    Coverage is exact: every successful spawn in the last assistant batch must have one
    result and every result must match one such spawn. Failed spawns are left untouched.
    """

    ai = _last_ai_message(messages)
    if ai is None:
        raise SpawnJoinError("spawn join has no assistant batch")
    joinable = _joinable_spawn_messages(messages)
    if not joinable:
        raise SpawnJoinError("spawn join has no pending spawn_agent result")
    expected = {result[SPAWN_TOOL_CALL_ID_KEY] for result in child_results}
    if expected != set(joinable):
        raise SpawnJoinError("child results do not cover the pending spawn_agent results")

    replacements: list[ToolMessage] = []
    for result in child_results:
        message = joinable[result[SPAWN_TOOL_CALL_ID_KEY]]
        if not isinstance(message.id, str) or not message.id:
            raise SpawnJoinError("original spawn tool message id is unavailable")
        replacements.append(
            ToolMessage(
                content=checkpoint_safe_child_result(result),
                tool_call_id=message.tool_call_id,
                name=message.name or SPAWN_TOOL_NAME,
                id=message.id,
                additional_kwargs={CHECKPOINT_SAFE_OUTPUT_SCHEMA_KEY: SPAWN_AGENT_CHECKPOINT_SAFE_SCHEMA.version},
                status="success",
            )
        )
    return replacements


class SpawnJoinBarrier(AgentMiddleware):
    """Pause the parent after a successful ``spawn_agent`` tool batch.

    Inserted as a ``before_model`` middleware node: it runs after tools and before the next
    model call. Only a successful spawn ack pauses the run; every other tool batch passes
    through untouched, so a run with a wide (and not checkpoint-safe) tool table keeps its
    normal shape until it actually delegates.

    Resuming delivers ``Command(resume={"childResults": [...]})``; the replacement messages
    carry the original ToolMessage ids, so LangGraph updates them in place and the model
    continues without a second result for the same ``tool_call_id``.
    """

    name = "spawn_barrier"

    def __init__(self, saver: Any) -> None:
        self._saver = saver

    def before_model(self, state: Any, runtime: Any) -> dict[str, Any] | None:
        messages = list(state.get("messages") or [])
        try:
            pending = pending_spawn_results(messages)
        except SpawnJoinError as exc:
            raise RuntimeError("spawn join checkpoint is invalid") from exc
        if not pending:
            return None
        if _checkpoint_unavailable(self._saver):
            # Without a stored checkpoint the parent cannot be resumed; continuing would
            # silently drop the child result, and pausing would strand the Run. Fail closed.
            logger.warning("spawn join checkpoint is unavailable; refusing to pause")
            raise RuntimeError("spawn join checkpoint is unavailable")
        payload = interrupt({"reason": SPAWN_BARRIER_REASON, "toolCallIds": pending})
        if not isinstance(payload, dict) or "childResults" not in payload:
            raise RuntimeError("spawn join continuation requires childResults")
        try:
            child_results = validate_child_results(payload.get("childResults"))
            return {"messages": plan_child_result_messages(messages, child_results)}
        except SpawnJoinError as exc:
            raise RuntimeError("spawn join childResults do not match the checkpoint") from exc
