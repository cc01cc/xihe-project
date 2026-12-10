"""get_tuple / delete / preflight paths — mixin split out of `checkpoint_saver.py` (task-1335).

Methods below are moved **verbatim**: names and signatures are unchanged, so
`saver.<method>` still resolves on the owning instance and tests that call
`saver._tuple(...)`, `saver._value_for_storage(...)` or monkeypatch
`saver._request_sync` behave exactly as before.
"""
from __future__ import annotations

from collections.abc import AsyncIterator, Sequence
from typing import Any
from urllib.parse import quote

from langchain_core.messages import AIMessage, ToolMessage
from langchain_core.runnables import RunnableConfig
from langgraph.checkpoint.base import CheckpointTuple

from xihe_agent.agent_runner.checkpoint_types import (
    CheckpointSaverAttrs,
    CheckpointStoreError,
)
from xihe_agent.interfaces.tool import (
    ACQUIRE_CREDENTIAL_TOOL_NAME,
    CREDENTIAL_HANDOFF_REQUIRED_KEY,
)


def _pending_tool_messages(pending_writes: Sequence[Any]) -> list[ToolMessage]:
    """Tool messages carried as pending writes; the spawn barrier interrupt is not one."""

    candidates: list[ToolMessage] = []
    for write in pending_writes:
        if not isinstance(write, tuple) or len(write) != 3:
            raise CheckpointStoreError("Continuation checkpoint pending writes are invalid")
        if write[1] == "__interrupt__":
            # task-2274: the spawn-join barrier's interrupt is not a tool result.
            continue
        if write[1] != "messages":
            raise CheckpointStoreError("Continuation checkpoint pending writes are invalid")
        if isinstance(write[2], ToolMessage):
            candidates.append(write[2])
    return candidates


class CheckpointReadPaths(CheckpointSaverAttrs):
    """Extracted from the saver class (task-1335) — moved verbatim.

    Method names and signatures are unchanged; the owning class inherits
    this mixin, so call sites and tests resolve exactly as before.
    """

    def get_tuple(self, config: RunnableConfig) -> CheckpointTuple | None:
        thread_id, checkpoint_ns, checkpoint_id = self._config_parts(config)
        if checkpoint_id is None:
            rows = self._list_sync(checkpoint_ns=checkpoint_ns, limit=1)
            return self._tuple(rows[0]) if rows else None
        path = f"/{quote(thread_id, safe='')}/checkpoints/{quote(checkpoint_id, safe='')}"
        try:
            row = self._request_sync(
                "GET", path, params={**self._owner, "checkpointNs": checkpoint_ns}, allow_not_found=True
            )
        except CheckpointStoreError:
            raise
        return self._tuple(row) if row is not None else None

    def delete_thread(self, thread_id: str) -> None:
        self._require_thread(thread_id)
        self._request_sync("DELETE", f"/{quote(thread_id, safe='')}", json=self._owner)

    async def aget_tuple(self, config: RunnableConfig) -> CheckpointTuple | None:
        thread_id, checkpoint_ns, checkpoint_id = self._config_parts(config)
        if checkpoint_id is None:
            rows = await self._list_async(checkpoint_ns=checkpoint_ns, limit=1)
            return self._tuple(rows[0]) if rows else None
        path = f"/{quote(thread_id, safe='')}/checkpoints/{quote(checkpoint_id, safe='')}"
        row = await self._arequest(
            "GET", path, params={**self._owner, "checkpointNs": checkpoint_ns}, allow_not_found=True
        )
        return self._tuple(row) if row is not None else None

    async def preflight_completed_tool_calls(
        self,
        *,
        checkpoint_id: str,
        completed_tool_call_ids: Sequence[str],
        event_sequence: int | None = None,
    ) -> None:
        """Prove CP-reported completed side effects are represented safely.

        CP supplies only bounded originating tool-call IDs. Before LangGraph is
        allowed to resume, every ID must point to an AI tool call and exactly a
        matching schema-projected ToolMessage in the checkpoint or its pending
        writes. A credential handoff marker cannot be reconstructed after a
        process restart and therefore blocks continuation.
        """
        safe_checkpoint_id = self._safe_bounded_id(checkpoint_id, "checkpoint id")
        if (
            not isinstance(completed_tool_call_ids, Sequence)
            or isinstance(completed_tool_call_ids, (str, bytes))
            or len(completed_tool_call_ids) > 256
        ):
            raise CheckpointStoreError("Continuation side-effect preflight is invalid")
        expected_ids = [self._safe_originating_tool_call_id(value) for value in completed_tool_call_ids]
        if len(set(expected_ids)) != len(expected_ids):
            raise CheckpointStoreError("Continuation side-effect preflight is invalid")

        checkpoint_tuple = await self.aget_tuple(self._checkpoint_config(self.thread_id, "", safe_checkpoint_id))
        if checkpoint_tuple is None or checkpoint_tuple.checkpoint.get("id") != safe_checkpoint_id:
            raise CheckpointStoreError("Continuation checkpoint is unavailable")
        if event_sequence is not None and (
            type(event_sequence) is not int or checkpoint_tuple.metadata.get("eventSequence") != event_sequence
        ):
            raise CheckpointStoreError("Continuation checkpoint EventStore cursor mismatch")
        messages = checkpoint_tuple.checkpoint.get("channel_values", {}).get("messages", [])
        if not isinstance(messages, list):
            raise CheckpointStoreError("Continuation checkpoint messages are invalid")
        pending_writes = checkpoint_tuple.pending_writes or []

        tool_calls: dict[str, str] = {}
        safe_results: dict[str, str] = {}
        for message in messages:
            if isinstance(message, AIMessage):
                for call in message.tool_calls:
                    call_id = self._safe_originating_tool_call_id(call.get("id"))
                    call_name = call.get("name")
                    if not isinstance(call_name, str) or not call_name:
                        raise CheckpointStoreError("Continuation checkpoint tool call is invalid")
                    if call_id in tool_calls and tool_calls[call_id] != call_name:
                        raise CheckpointStoreError("Continuation checkpoint tool call is ambiguous")
                    tool_calls[call_id] = call_name

        candidates = [message for message in messages if isinstance(message, ToolMessage)]
        candidates.extend(_pending_tool_messages(pending_writes))

        for message in candidates:
            call_id = self._safe_originating_tool_call_id(message.tool_call_id)
            if message.name == ACQUIRE_CREDENTIAL_TOOL_NAME:
                if message.additional_kwargs.get(CREDENTIAL_HANDOFF_REQUIRED_KEY) is True:
                    raise CheckpointStoreError("Continuation credential handoff is unavailable")
                continue
            schema = self._checkpoint_safe_schemas.get(message.name or "")
            if schema is None:
                continue
            projected = self._value_for_storage(message)
            if call_id in safe_results and safe_results[call_id] != projected.name:
                raise CheckpointStoreError("Continuation checkpoint tool result is ambiguous")
            safe_results[call_id] = projected.name or ""

        for call_id in expected_ids:
            declared_name = tool_calls.get(call_id)
            if declared_name is None or self._checkpoint_safe_schemas.get(declared_name) is None:
                raise CheckpointStoreError("Completed side effect has no safe checkpoint tool call")
            if safe_results.get(call_id) != declared_name:
                raise CheckpointStoreError("Completed side effect has no matching safe checkpoint result")

    async def alist(
        self,
        config: RunnableConfig | None,
        *,
        filter: dict[str, Any] | None = None,
        before: RunnableConfig | None = None,
        limit: int | None = None,
    ) -> AsyncIterator[CheckpointTuple]:
        _, checkpoint_ns, _ = self._config_parts(config or {})
        if not self._filter_is_storable(filter):
            return
        before_id = None
        if before is not None:
            before_thread_id, before_ns, before_id = self._config_parts(before)
            if before_thread_id != self.thread_id or before_ns != checkpoint_ns:
                raise CheckpointStoreError("CP checkpoint list scope mismatch")
        async for checkpoint_tuple in self._iter_async(
            checkpoint_ns=checkpoint_ns, before_checkpoint_id=before_id, limit=limit, filter=filter
        ):
            yield checkpoint_tuple

    async def adelete_thread(self, thread_id: str) -> None:
        self._require_thread(thread_id)
        await self._arequest("DELETE", f"/{quote(thread_id, safe='')}", json=self._owner)
