"""put / put_writes paths — mixin split out of `checkpoint_saver.py` (task-1335).

Methods below are moved **verbatim**: names and signatures are unchanged, so
`saver.<method>` still resolves on the owning instance and tests that call
`saver._tuple(...)`, `saver._value_for_storage(...)` or monkeypatch
`saver._request_sync` behave exactly as before.
"""
from __future__ import annotations

import asyncio
import base64
from collections.abc import Sequence
from typing import Any, cast
from urllib.parse import quote

from langchain_core.runnables import RunnableConfig
from langgraph.checkpoint.base import WRITES_IDX_MAP, ChannelVersions, Checkpoint, CheckpointMetadata
from loguru import logger

from xihe_agent.agent_runner import checkpoint_saver as _owner
from xihe_agent.agent_runner.checkpoint_types import (
    FRAMEWORK_SCHEDULING_CHANNELS,
    SAFE_REACT_CONTROL_CHANNELS,
    CheckpointNotFoundError,
    CheckpointSaverAttrs,
    CheckpointStoreError,
    CheckpointUnsafeStateError,
    _log_framework_channel_skip,
)


def _owner_class() -> type:
    """Late lookup of the owning class (it inherits this mixin)."""
    return _owner.CpAgentCheckpointSaver


class CheckpointWritePaths(CheckpointSaverAttrs):
    """Extracted from the saver class (task-1335) — moved verbatim.

    Method names and signatures are unchanged; the owning class inherits
    this mixin, so call sites and tests resolve exactly as before.
    """

    @classmethod
    async def create(cls, **kwargs: Any) -> _owner.CpAgentCheckpointSaver:
        saver = cls(**kwargs)
        body = {
            **saver._owner,
            "sourceRunId": saver._source_run_id,
            "probeId": saver._probe_id,
            "producerVersion": saver._producer_version,
        }
        result = await saver._arequest("POST", "/lineages", json=body)
        saver._accept_lineage(
            result,
            expected_thread_id=None,
            expected_source_run_id=saver._source_run_id,
            expected_probe_id=saver._probe_id,
            check_source_run_id=True,
            check_producer_version=False,
        )
        return cast("_owner.CpAgentCheckpointSaver", saver)

    def put(
        self,
        config: RunnableConfig,
        checkpoint: Checkpoint,
        metadata: CheckpointMetadata,
        new_versions: ChannelVersions,
    ) -> RunnableConfig:
        thread_id, checkpoint_ns, _ = self._config_parts(config)
        if self._unsafe_state_seen.is_set():
            return self._checkpoint_config(thread_id, checkpoint_ns, str(checkpoint["id"]))
        try:
            projected_checkpoint = self._checkpoint_for_storage(checkpoint)
        except CheckpointUnsafeStateError:
            # Keep this Run alive with its in-memory Pregel state. Since no
            # checkpoint is written, a later continuation is blocked by the
            # CP branch-head/cursor freshness check.
            self._unsafe_state_seen.set()
            return self._checkpoint_config(thread_id, checkpoint_ns, str(checkpoint["id"]))
        payload_type, payload = self.serde.dumps_typed(projected_checkpoint)
        body = {
            **self._owner,
            "checkpointNs": checkpoint_ns,
            "checkpointId": str(checkpoint["id"]),
            "parentCheckpointId": config.get("configurable", {}).get("checkpoint_id"),
            "payloadType": payload_type,
            "payloadBase64": base64.b64encode(payload).decode("ascii"),
            "metadata": self._metadata_for_write(metadata),
        }
        self._request_sync("PUT", f"/{quote(thread_id, safe='')}/checkpoints", json=body)
        return self._checkpoint_config(thread_id, checkpoint_ns, str(checkpoint["id"]))

    def put_writes(
        self,
        config: RunnableConfig,
        writes: Sequence[tuple[str, Any]],
        task_id: str,
        task_path: str = "",
    ) -> None:
        thread_id, checkpoint_ns, checkpoint_id = self._config_parts(config)
        if self._unsafe_state_seen.is_set():
            return None
        if checkpoint_id is None:
            raise CheckpointStoreError("CP checkpoint write requires a checkpoint id")
        encoded_writes = []
        for index, (channel, value) in enumerate(writes):
            if isinstance(channel, str) and channel in FRAMEWORK_SCHEDULING_CHANNELS:
                _log_framework_channel_skip(channel, value)
                continue
            self._require_checkpoint_safe_write_channel(channel, value)
            try:
                projected_value = (
                    value
                    if isinstance(channel, str) and channel in SAFE_REACT_CONTROL_CHANNELS and channel != "__start__"
                    else self._value_for_storage(value)
                )
            except CheckpointUnsafeStateError:
                # Do not persist any item in a batch containing unsafe state.
                self._unsafe_state_seen.set()
                return None
            payload_type, payload = self.serde.dumps_typed(projected_value)
            encoded_writes.append(
                {
                    "channel": channel,
                    "payloadType": payload_type,
                    "payloadBase64": base64.b64encode(payload).decode("ascii"),
                    "writeIndex": WRITES_IDX_MAP.get(channel, index),
                }
            )
        self._request_sync(
            "POST",
            f"/{quote(thread_id, safe='')}/writes",
            json={
                **self._owner,
                "checkpointNs": checkpoint_ns,
                "checkpointId": checkpoint_id,
                "taskId": task_id,
                "taskPath": task_path,
                "writes": encoded_writes,
            },
        )

    async def aput(
        self,
        config: RunnableConfig,
        checkpoint: Checkpoint,
        metadata: CheckpointMetadata,
        new_versions: ChannelVersions,
    ) -> RunnableConfig:
        thread_id, checkpoint_ns, _ = self._config_parts(config)
        if self._unsafe_state_seen.is_set():
            return self._checkpoint_config(thread_id, checkpoint_ns, str(checkpoint["id"]))
        try:
            projected_checkpoint = self._checkpoint_for_storage(checkpoint)
        except CheckpointUnsafeStateError:
            self._unsafe_state_seen.set()
            return self._checkpoint_config(thread_id, checkpoint_ns, str(checkpoint["id"]))
        payload_type, payload = self.serde.dumps_typed(projected_checkpoint)
        body = {
            **self._owner,
            "checkpointNs": checkpoint_ns,
            "checkpointId": str(checkpoint["id"]),
            "parentCheckpointId": config.get("configurable", {}).get("checkpoint_id"),
            "payloadType": payload_type,
            "payloadBase64": base64.b64encode(payload).decode("ascii"),
            "metadata": self._metadata_for_write(metadata),
        }
        await self._arequest("PUT", f"/{quote(thread_id, safe='')}/checkpoints", json=body)
        logger.info(
            "checkpoint stored: ns={} checkpointId={} parent={}",
            checkpoint_ns,
            str(checkpoint["id"]),
            body["parentCheckpointId"],
        )
        return self._checkpoint_config(thread_id, checkpoint_ns, str(checkpoint["id"]))

    async def aput_writes(
        self,
        config: RunnableConfig,
        writes: Sequence[tuple[str, Any]],
        task_id: str,
        task_path: str = "",
    ) -> None:
        thread_id, checkpoint_ns, checkpoint_id = self._config_parts(config)
        if self._unsafe_state_seen.is_set():
            return None
        if checkpoint_id is None:
            raise CheckpointStoreError("CP checkpoint write requires a checkpoint id")
        encoded_writes = []
        for index, (channel, value) in enumerate(writes):
            if isinstance(channel, str) and channel in FRAMEWORK_SCHEDULING_CHANNELS:
                _log_framework_channel_skip(channel, value)
                continue
            self._require_checkpoint_safe_write_channel(channel, value)
            try:
                # Control channels (except ``__start__``) carry scheduler values such
                # as ``None``; persist them verbatim, mirroring the sync ``put_writes``.
                # Projecting them through ``_value_for_storage`` raised
                # "Checkpoint value has no checkpoint-safe projection" for ``None`` and
                # aborted the async stream (chat Run then ended ``ambiguous``).
                projected_value = (
                    value
                    if isinstance(channel, str)
                    and channel in SAFE_REACT_CONTROL_CHANNELS
                    and channel != "__start__"
                    else self._value_for_storage(value)
                )
            except CheckpointUnsafeStateError:
                self._unsafe_state_seen.set()
                return None
            payload_type, payload = self.serde.dumps_typed(projected_value)
            encoded_writes.append(
                {
                    "channel": channel,
                    "payloadType": payload_type,
                    "payloadBase64": base64.b64encode(payload).decode("ascii"),
                    "writeIndex": WRITES_IDX_MAP.get(channel, index),
                }
            )
        body = {
            **self._owner,
            "checkpointNs": checkpoint_ns,
            "checkpointId": checkpoint_id,
            "taskId": task_id,
            "taskPath": task_path,
            "writes": encoded_writes,
        }
        # LangGraph issues put/put_writes as separate requests; a write can arrive
        # before the checkpoint insert is visible to CP (CP rejects it with 404 via
        # the checkpoint FK). Retry briefly instead of failing the whole Run.
        for attempt in range(_owner._PENDING_WRITE_NOT_FOUND_RETRIES + 1):
            try:
                await self._arequest(
                    "POST",
                    f"/{quote(thread_id, safe='')}/writes",
                    json=body,
                )
                return None
            except CheckpointNotFoundError:
                if attempt >= _owner._PENDING_WRITE_NOT_FOUND_RETRIES:
                    logger.warning(
                        "checkpoint writes rejected after retries: checkpointId={} taskId={}",
                        checkpoint_id,
                        task_id,
                    )
                    raise
                await asyncio.sleep(_owner._PENDING_WRITE_NOT_FOUND_BACKOFF_SECONDS * (attempt + 1))
        return None
