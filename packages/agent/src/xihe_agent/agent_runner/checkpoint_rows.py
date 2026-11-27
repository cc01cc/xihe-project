"""CP row -> CheckpointTuple projection — mixin split out of `checkpoint_saver.py` (task-1335).

Methods below are moved **verbatim**: names and signatures are unchanged, so
`saver.<method>` still resolves on the owning instance and tests that call
`saver._tuple(...)`, `saver._value_for_storage(...)` or monkeypatch
`saver._request_sync` behave exactly as before.
"""
from __future__ import annotations

import base64
from typing import Any, cast

from langchain_core.runnables import RunnableConfig
from langgraph.checkpoint.base import CheckpointMetadata, CheckpointTuple

from xihe_agent.agent_runner.checkpoint_types import (
    SAFE_REACT_CONTROL_CHANNELS,
    SUPPORTED_STATE_SCHEMA_VERSION,
    CheckpointSaverAttrs,
    CheckpointStoreError,
    _BuiltinList,
)


class CheckpointRowProjection(CheckpointSaverAttrs):
    """Extracted from the saver class (task-1335) — moved verbatim.

    Method names and signatures are unchanged; the owning class inherits
    this mixin, so call sites and tests resolve exactly as before.
    """

    def _tuple(self, row: dict[str, Any]) -> CheckpointTuple:
        if not isinstance(row, dict):
            raise CheckpointStoreError("CP checkpoint response is invalid")
        self._validate_trace_metadata(row)
        trace = self.trace_metadata
        checkpoint = self._load_typed_payload(row.get("payloadType"), row.get("payloadBase64"))
        checkpoint = self._checkpoint_for_storage(checkpoint)
        thread_id = str(row["threadId"])
        checkpoint_ns = row.get("checkpointNs")
        if not isinstance(checkpoint_ns, str) or "\x00" in checkpoint_ns:
            raise CheckpointStoreError("CP checkpoint namespace is invalid")
        checkpoint_id = self._safe_bounded_id(row.get("checkpointId"), "checkpoint id")
        if checkpoint["id"] != checkpoint_id:
            raise CheckpointStoreError("CP checkpoint payload identity mismatch")
        config = self._checkpoint_config(thread_id, checkpoint_ns, checkpoint_id)
        parent_id = row.get("parentCheckpointId")
        parent_config = (
            self._checkpoint_config(thread_id, checkpoint_ns, self._safe_bounded_id(parent_id, "parent checkpoint id"))
            if parent_id is not None
            else None
        )
        writes = row.get("pendingWrites")
        if not isinstance(writes, list):
            raise CheckpointStoreError("CP checkpoint pending writes are invalid")
        pending_writes = []
        for write in writes:
            if not isinstance(write, dict) or type(write.get("writeIndex")) is not int:
                raise CheckpointStoreError("CP checkpoint pending writes are invalid")
            task_id = self._safe_bounded_id(write.get("taskId"), "pending write task id")
            channel = write.get("channel")
            value = self._load_typed_payload(write.get("payloadType"), write.get("payloadBase64"))
            self._require_checkpoint_safe_write_channel(channel, value)
            projected_value = (
                value
                if isinstance(channel, str) and channel in SAFE_REACT_CONTROL_CHANNELS and channel != "__start__"
                else self._value_for_storage(value)
            )
            pending_writes.append((task_id, channel, projected_value))
        metadata = self._safe_metadata(row.get("metadata") or {})
        event_sequence = metadata.get("eventSequence")
        if self._source_run_id is not None and (type(event_sequence) is not int or event_sequence < 0):
            raise CheckpointStoreError("CP checkpoint event cursor is invalid")
        metadata.update(
            {
                "lineageId": trace["lineageId"],
                "sourceRunId": trace["sourceRunId"],
                "checkpointId": checkpoint_id,
                "sessionId": trace["sessionId"],
                "branchId": trace["branchId"],
                "userId": trace["userId"],
                "workspaceId": trace["workspaceId"],
                "stateSchemaVersion": trace["stateSchemaVersion"],
                "createdAt": row["createdAt"],
                "producerVersion": trace["producerVersion"],
            }
        )
        return CheckpointTuple(
            config,
            checkpoint,
            cast("CheckpointMetadata", metadata),
            parent_config,
            cast("_BuiltinList[tuple[str, str, Any]] | None", pending_writes),
        )

    def _load_typed_payload(self, payload_type: Any, payload_base64: Any) -> Any:
        """Decode a CP payload without exposing malformed data in exceptions."""
        if not isinstance(payload_type, str) or not payload_type or not isinstance(payload_base64, str):
            raise CheckpointStoreError("CP checkpoint payload is invalid")
        try:
            payload = base64.b64decode(payload_base64, validate=True)
            return self.serde.loads_typed((payload_type, payload))
        except Exception:
            # Serializer/base64 diagnostics may contain serialized user or
            # credential data, so callers receive only this bounded error.
            raise CheckpointStoreError("CP checkpoint payload is invalid") from None

    def _validate_trace_metadata(self, row: dict[str, Any]) -> None:
        expected = self.trace_metadata
        schema_version = row.get("schemaVersion")
        actual = {
            "lineageId": row.get("lineageId"),
            "sourceRunId": row.get("sourceRunId"),
            "sessionId": row.get("sessionId"),
            "branchId": row.get("branchId"),
            "userId": row.get("userId"),
            "workspaceId": row.get("workspaceId"),
            "stateSchemaVersion": row.get("schemaVersion"),
            "producerVersion": row.get("producerVersion"),
        }
        if (
            type(schema_version) is not int
            or schema_version != SUPPORTED_STATE_SCHEMA_VERSION
            or schema_version != expected["stateSchemaVersion"]
            or any(actual[key] != expected[key] for key in actual)
            or row.get("threadId") != self.thread_id
            or not isinstance(row.get("checkpointId"), str)
            or not row["checkpointId"]
            or not isinstance(row.get("createdAt"), str)
            or not row["createdAt"]
        ):
            raise CheckpointStoreError("CP checkpoint lineage metadata mismatch")

    @staticmethod
    def _checkpoint_config(thread_id: str, checkpoint_ns: str, checkpoint_id: str) -> RunnableConfig:
        return {
            "configurable": {
                "thread_id": thread_id,
                "checkpoint_ns": checkpoint_ns,
                "checkpoint_id": checkpoint_id,
            }
        }

    @staticmethod
    def _safe_metadata(metadata: Any) -> dict[str, Any]:
        if not isinstance(metadata, dict):
            return {}
        result: dict[str, Any] = {}
        source = metadata.get("source")
        if source in {"input", "loop", "update", "fork"}:
            result["source"] = source
        step = metadata.get("step")
        if isinstance(step, int) and not isinstance(step, bool) and -1 <= step <= 1_000_000_000:
            result["step"] = step
        event_sequence = metadata.get("eventSequence")
        if (
            isinstance(event_sequence, int)
            and not isinstance(event_sequence, bool)
            and 0 <= event_sequence <= 2**63 - 1
        ):
            result["eventSequence"] = event_sequence
        return result

    def _metadata_for_write(self, metadata: Any) -> dict[str, Any]:
        result = self._safe_metadata(metadata)
        if self._source_run_id is None:
            return result
        if self._event_sequence_provider is None:
            raise CheckpointStoreError("Source Run checkpoint requires an EventStore cursor")
        sequence = self._event_sequence_provider()
        if type(sequence) is not int or sequence < 0 or sequence > 2**63 - 1:
            raise CheckpointStoreError("Source Run checkpoint EventStore cursor is invalid")
        result["eventSequence"] = sequence
        return result
