"""Checkpoint and message projection into the storage-safe subset.

Only projection lives here: the owning saver class inherits this mixin, so
every helper stays reachable as an attribute of one saver instance and tests
may monkeypatch transport hooks such as ``_request_sync`` without rewiring
callers. See ``spec/workspace/storage-checkpoint.md`` for what may be stored.
"""
from __future__ import annotations

import json
import math
from typing import Any, cast

from langchain_core.messages import AIMessage, BaseMessage, HumanMessage, SystemMessage, ToolMessage
from langgraph.checkpoint.base import Checkpoint
from langgraph.types import Interrupt

from xihe_agent.agent_runner import checkpoint_saver as _owner
from xihe_agent.agent_runner.checkpoint_types import (
    SAFE_REACT_CONTROL_CHANNELS,
    SAFE_REACT_NODE_NAMES,
    SUPPORTED_LANGGRAPH_CHECKPOINT_VERSIONS,
    CheckpointSaverAttrs,
    CheckpointStoreError,
    CheckpointUnsafeStateError,
    _BuiltinList,
)
from xihe_agent.agent_runner.spawn_join import MAX_CHILD_RESULTS, SPAWN_BARRIER_REASON
from xihe_agent.interfaces.tool import (
    ACQUIRE_CREDENTIAL_TOOL_NAME,
    CHECKPOINT_SAFE_OUTPUT_PREFIX,
    CHECKPOINT_SAFE_OUTPUT_SCHEMA_KEY,
    CHECKPOINT_SAFE_OUTPUT_SUFFIX,
    CREDENTIAL_DELIVERED_PLACEHOLDER,
    CREDENTIAL_HANDOFF_REQUIRED_KEY,
    strict_json_loads,
)


def _owner_class() -> Any:
    """Resolve the owning saver class lazily.

    The owner inherits this mixin, so it only exists after this module is
    imported; resolving at call time keeps the static helpers usable.
    """
    return _owner.CpAgentCheckpointSaver


def _is_safe_interrupt_write(value: Any) -> bool:
    """Only the spawn-join barrier may store an interrupt payload.

    LangGraph materializes ``interrupt()`` as an ``__interrupt__`` pending write. The value
    is internal, but it still crosses the CP checkpoint boundary, so its shape is pinned:
    a bounded list of Interrupts carrying the barrier reason and bounded tool call ids.
    """

    if not isinstance(value, (list, tuple)) or not value:
        return False
    for item in value:
        if not isinstance(item, Interrupt):
            return False
        payload = item.value
        if not isinstance(payload, dict) or payload.get("reason") != SPAWN_BARRIER_REASON:
            return False
        tool_call_ids = payload.get("toolCallIds")
        if (
            not isinstance(tool_call_ids, list)
            or not tool_call_ids
            or len(tool_call_ids) > MAX_CHILD_RESULTS
            or any(not isinstance(call_id, str) or not call_id or len(call_id) > 64 for call_id in tool_call_ids)
        ):
            return False
    return True


class CheckpointStorageProjection(CheckpointSaverAttrs):
    """Project LangGraph state into the only shapes the store may receive.

    Method names and signatures are part of the saver's private surface: the
    owning class inherits this mixin, so call sites and tests resolve here.
    """

    def _checkpoint_for_storage(self, checkpoint: Checkpoint) -> Checkpoint:
        """Project only the frozen LangGraph state fields and safe messages."""
        required_fields = {
            "v",
            "id",
            "ts",
            "channel_values",
            "channel_versions",
            "versions_seen",
        }
        optional_fields = {"pending_sends", "updated_channels"}
        if (
            not isinstance(checkpoint, dict)
            or not required_fields.issubset(checkpoint)
            or set(checkpoint) - required_fields - optional_fields
        ):
            raise CheckpointStoreError("LangGraph checkpoint state is invalid")
        checkpoint_version = checkpoint["v"]
        if type(checkpoint_version) is not int or checkpoint_version not in SUPPORTED_LANGGRAPH_CHECKPOINT_VERSIONS:
            raise CheckpointStoreError("LangGraph checkpoint version is unsupported")
        checkpoint_id = _owner_class()._safe_bounded_id(checkpoint["id"], "checkpoint id")
        timestamp = checkpoint["ts"]
        if not isinstance(timestamp, str) or not timestamp or len(timestamp) > 64 or "\x00" in timestamp:
            raise CheckpointStoreError("LangGraph checkpoint timestamp is invalid")

        channel_values = checkpoint["channel_values"]
        if not isinstance(channel_values, dict):
            raise CheckpointStoreError("LangGraph checkpoint channel values are invalid")
        projected_channels: dict[str, Any] = {}
        for channel, value in channel_values.items():
            if channel == "messages":
                projected_channels[channel] = self._safe_messages_for_storage(value)
            elif channel == "__start__":
                if not isinstance(value, dict) or set(value) != {"messages"}:
                    raise CheckpointUnsafeStateError("LangGraph start channel has no safe projection")
                projected_channels[channel] = {"messages": self._safe_messages_for_storage(value["messages"])}
            elif (
                isinstance(channel, str)
                and channel in SAFE_REACT_CONTROL_CHANNELS
                and (value is None or value == "__start__")
            ):
                projected_channels[channel] = value
            elif channel == "__pregel_tasks" and isinstance(value, list):
                # Framework scheduling channel: never stored; LangGraph recomputes
                # the next tasks from graph state on resume. ``put_writes`` applies
                # the same skip, so this branch keeps the checkpoint copy aligned.
                continue
            else:
                raise CheckpointUnsafeStateError("LangGraph checkpoint contains an unsupported channel value")

        channel_versions = self._safe_channel_versions(checkpoint["channel_versions"])
        versions_seen = checkpoint["versions_seen"]
        if not isinstance(versions_seen, dict):
            raise CheckpointStoreError("LangGraph checkpoint versions are invalid")
        projected_versions_seen: dict[str, dict[str, Any]] = {}
        for node, versions in versions_seen.items():
            safe_node = self._safe_bounded_id(node, "checkpoint node")
            if safe_node not in SAFE_REACT_NODE_NAMES:
                # Node names come from our own graph or LangGraph internals, never from
                # user data, and are already bounded; echoing the name is what makes an
                # unexpected node in a resumed run diagnosable.
                raise CheckpointStoreError(f"LangGraph checkpoint contains an unsupported node: {safe_node}")
            projected_versions_seen[safe_node] = self._safe_channel_versions(versions)

        pending_sends = checkpoint.get("pending_sends", [])
        if not isinstance(pending_sends, list) or pending_sends:
            raise CheckpointStoreError("LangGraph pending sends are not checkpoint-safe")
        updated_channels = checkpoint.get("updated_channels")
        if isinstance(updated_channels, list):
            updated_channels = [channel for channel in updated_channels if channel != "__pregel_tasks"]
        if updated_channels is not None and (
            not isinstance(updated_channels, list)
            or any(not self._is_safe_checkpoint_channel(channel) for channel in updated_channels)
        ):
            raise CheckpointStoreError("LangGraph checkpoint updated an unsupported channel")

        projected = {
            "v": checkpoint_version,
            "id": checkpoint_id,
            "ts": timestamp,
            "channel_values": projected_channels,
            "channel_versions": channel_versions,
            "versions_seen": projected_versions_seen,
        }
        if "pending_sends" in checkpoint:
            projected["pending_sends"] = []
        if "updated_channels" in checkpoint:
            projected["updated_channels"] = list(updated_channels) if updated_channels is not None else None
        return cast("Checkpoint", projected)

    def _safe_messages_for_storage(self, messages: Any) -> _BuiltinList[BaseMessage]:
        if not isinstance(messages, list):
            raise CheckpointStoreError("LangGraph messages channel is invalid")
        credential_calls: set[str] = set()
        for message in messages:
            if not isinstance(message, AIMessage):
                continue
            for call in message.tool_calls:
                if call.get("name") == ACQUIRE_CREDENTIAL_TOOL_NAME:
                    credential_calls.add(self._safe_bounded_id(call.get("id"), "tool call id"))
        credential_results = {
            message.tool_call_id
            for message in messages
            if isinstance(message, ToolMessage)
            and message.name == ACQUIRE_CREDENTIAL_TOOL_NAME
            and message.content == CREDENTIAL_DELIVERED_PLACEHOLDER
        }
        if not credential_calls.issubset(credential_results):
            raise CheckpointStoreError("Credential tool call has no safe result for checkpoint storage")
        if any(
            isinstance(message, ToolMessage)
            and message.name == ACQUIRE_CREDENTIAL_TOOL_NAME
            and message.additional_kwargs.get(CREDENTIAL_HANDOFF_REQUIRED_KEY) is True
            and message.tool_call_id not in credential_calls
            for message in messages
        ):
            raise CheckpointStoreError("Credential handoff marker has no matching tool call")
        return [self._value_for_storage(message) for message in messages]

    def _value_for_storage(self, value: Any) -> Any:
        """Project nested saver values through the credential redaction policy.

        LangGraph may persist tool results as pending writes before the next
        graph checkpoint, so both paths must apply the same projection.
        """
        if isinstance(value, list):
            return self._safe_messages_for_storage(value)
        if isinstance(value, ToolMessage) and value.name == ACQUIRE_CREDENTIAL_TOOL_NAME:
            if value.status != "success":
                raise CheckpointStoreError("Credential tool result is not checkpoint-safe")
            required_handoff = value.additional_kwargs.get(CREDENTIAL_HANDOFF_REQUIRED_KEY)
            if CREDENTIAL_HANDOFF_REQUIRED_KEY in value.additional_kwargs and required_handoff is not True:
                raise CheckpointStoreError("Credential handoff marker is invalid")
            return ToolMessage(
                content=CREDENTIAL_DELIVERED_PLACEHOLDER,
                tool_call_id=_owner_class()._safe_bounded_id(value.tool_call_id, "tool call id"),
                name=ACQUIRE_CREDENTIAL_TOOL_NAME,
                id=_owner_class()._safe_message_id(value.id),
                additional_kwargs=({CREDENTIAL_HANDOFF_REQUIRED_KEY: True} if required_handoff is True else {}),
                status="success",
            )
        if isinstance(value, ToolMessage):
            return self._safe_tool_message_for_storage(value)
        if isinstance(value, AIMessage):
            return self._safe_ai_message_for_storage(value)
        if isinstance(value, HumanMessage):
            if not isinstance(value.content, str):
                raise CheckpointStoreError("Human message content is not checkpoint-safe")
            return HumanMessage(
                content=value.content,
                id=_owner_class()._safe_message_id(value.id),
            )
        if isinstance(value, SystemMessage):
            if not isinstance(value.content, str):
                raise CheckpointStoreError("System message content is not checkpoint-safe")
            return SystemMessage(
                content=value.content,
                id=_owner_class()._safe_message_id(value.id),
            )
        if isinstance(value, BaseMessage):
            raise CheckpointStoreError("Message type has no checkpoint-safe projection")
        raise CheckpointStoreError("Checkpoint value has no checkpoint-safe projection")

    @staticmethod
    def _require_checkpoint_safe_write_channel(channel: Any, value: Any) -> None:
        if isinstance(channel, str) and channel == "messages":
            return
        if isinstance(channel, str) and channel == "__interrupt__":
            if not _is_safe_interrupt_write(value):
                raise CheckpointUnsafeStateError("Interrupt write has no checkpoint-safe projection")
            return
        if (
            isinstance(channel, str)
            and channel in SAFE_REACT_CONTROL_CHANNELS
            and channel != "__start__"
            and (value is None or value == "__start__")
        ):
            return
        raise CheckpointUnsafeStateError(
            "Pending write channel has no checkpoint-safe projection: "
            f"channel={channel if isinstance(channel, str) else type(channel).__name__} "
            f"valueType={type(value).__name__}"
        )

    @staticmethod
    def _safe_channel_versions(value: Any) -> dict[str, Any]:
        if not isinstance(value, dict):
            raise CheckpointStoreError("LangGraph checkpoint versions are invalid")
        result: dict[str, Any] = {}
        for channel, version_value in value.items():
            if channel == "__pregel_tasks":
                # Framework scheduling channel: not stored, so its version is not either.
                continue
            if not _owner_class()._is_safe_checkpoint_channel(channel):
                raise CheckpointStoreError("LangGraph checkpoint contains an unsupported channel")
            if (
                isinstance(version_value, bool)
                or not isinstance(version_value, (str, int, float))
                or (
                    isinstance(version_value, str)
                    and (not version_value or len(version_value) > 128 or "\x00" in version_value)
                )
                or (isinstance(version_value, (int, float)) and version_value < 0)
                or (isinstance(version_value, float) and not math.isfinite(version_value))
            ):
                raise CheckpointStoreError("LangGraph checkpoint version value is invalid")
            result[channel] = version_value
        return result

    @staticmethod
    def _is_safe_checkpoint_channel(channel: Any) -> bool:
        return channel == "messages" or channel in SAFE_REACT_CONTROL_CHANNELS

    def _safe_tool_message_for_storage(self, message: ToolMessage) -> ToolMessage:
        schema = self._checkpoint_safe_schemas.get(message.name or "")
        if schema is None:
            raise CheckpointUnsafeStateError("Tool output has no checkpoint-safe schema")
        if message.additional_kwargs != {CHECKPOINT_SAFE_OUTPUT_SCHEMA_KEY: schema.version}:
            raise CheckpointUnsafeStateError("Tool output checkpoint schema is missing or unsupported")
        if message.response_metadata or message.artifact is not None or message.status != "success":
            raise CheckpointUnsafeStateError("Tool output contains fields outside its checkpoint-safe schema")
        if not isinstance(message.content, str):
            raise CheckpointUnsafeStateError("Tool output does not match its checkpoint-safe schema")
        if not (
            message.content.startswith(CHECKPOINT_SAFE_OUTPUT_PREFIX)
            and message.content.endswith(CHECKPOINT_SAFE_OUTPUT_SUFFIX)
        ):
            raise CheckpointUnsafeStateError("Tool output is missing its untrusted-data envelope")
        output_content = message.content[len(CHECKPOINT_SAFE_OUTPUT_PREFIX) : -len(CHECKPOINT_SAFE_OUTPUT_SUFFIX)]
        try:
            output = schema.project_output(strict_json_loads(output_content))
        except (TypeError, ValueError):
            raise CheckpointUnsafeStateError("Tool output does not match its checkpoint-safe schema") from None
        canonical_output = json.dumps(
            output,
            ensure_ascii=False,
            sort_keys=True,
            separators=(",", ":"),
        )
        return ToolMessage(
            content=(f"{CHECKPOINT_SAFE_OUTPUT_PREFIX}{canonical_output}{CHECKPOINT_SAFE_OUTPUT_SUFFIX}"),
            tool_call_id=_owner_class()._safe_bounded_id(message.tool_call_id, "tool call id"),
            name=message.name,
            id=_owner_class()._safe_message_id(message.id),
            additional_kwargs={CHECKPOINT_SAFE_OUTPUT_SCHEMA_KEY: schema.version},
            status="success",
        )

    def _safe_ai_message_for_storage(self, message: AIMessage) -> AIMessage:
        if not isinstance(message.content, str) or message.invalid_tool_calls:
            raise CheckpointStoreError("Assistant message is not checkpoint-safe")
        safe_calls = []
        for call in message.tool_calls:
            args = call.get("args")
            name = call.get("name")
            if name == ACQUIRE_CREDENTIAL_TOOL_NAME:
                if not isinstance(args, dict):
                    raise CheckpointStoreError("Credential tool arguments are invalid")
                projected_args = {}
            else:
                schema = self._checkpoint_safe_schemas.get(name)
                if schema is None:
                    raise CheckpointUnsafeStateError("Tool call arguments have no checkpoint-safe input schema")
                try:
                    projected_args = schema.project_input(args)
                except (TypeError, ValueError):
                    raise CheckpointUnsafeStateError(
                        "Tool call arguments do not match their checkpoint-safe schema"
                    ) from None
            if not isinstance(args, dict):
                raise CheckpointStoreError("Tool call arguments have no checkpoint-safe input schema")
            call_id = _owner_class()._safe_bounded_id(call.get("id"), "tool call id")
            safe_calls.append(
                {
                    "name": name,
                    "args": projected_args,
                    "id": call_id,
                    "type": "tool_call",
                }
            )
        return AIMessage(
            content=message.content,
            tool_calls=safe_calls,
            id=_owner_class()._safe_message_id(message.id),
        )

    @staticmethod
    def _safe_message_id(value: Any) -> str | None:
        if value is None:
            return None
        return _owner_class()._safe_bounded_id(value, "message id")

    @staticmethod
    def _safe_bounded_id(value: Any, label: str) -> str:
        if not isinstance(value, str) or not value or len(value) > 128 or "\x00" in value:
            raise CheckpointStoreError(f"{label} is invalid for checkpoint storage")
        return value

    @staticmethod
    def _safe_originating_tool_call_id(value: Any) -> str:
        safe_id = _owner_class()._safe_bounded_id(value, "originating tool call id")
        if len(safe_id) > 128:
            raise CheckpointStoreError("originating tool call id is invalid")
        return safe_id
