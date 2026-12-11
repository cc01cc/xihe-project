"""put / put_writes paths — mixin split out of `checkpoint_saver.py` (task-1335).

Methods below are moved **verbatim**: names and signatures are unchanged, so
`saver.<method>` still resolves on the owning instance and tests that call
`saver._tuple(...)`, `saver._value_for_storage(...)` or monkeypatch
`saver._request_sync` behave exactly as before.
"""

from __future__ import annotations

import base64
from collections import OrderedDict
from collections.abc import Sequence
from typing import Any, cast
from urllib.parse import quote

from langchain_core.runnables import RunnableConfig
from langgraph.checkpoint.base import WRITES_IDX_MAP, ChannelVersions, Checkpoint, CheckpointMetadata
from loguru import logger

from xihe_agent.agent_runner import checkpoint_saver as _owner
from xihe_agent.agent_runner import checkpoint_types as _checkpoint_types
from xihe_agent.agent_runner.checkpoint_types import (
    FRAMEWORK_SCHEDULING_CHANNELS,
    SAFE_REACT_CONTROL_CHANNELS,
    CheckpointNotFoundError,
    CheckpointSaverAttrs,
    CheckpointStoreError,
    CheckpointUnsafeStateError,
    _log_framework_channel_skip,
)


def _checkpoint_not_visible(exc: CheckpointNotFoundError) -> bool:
    return exc.code == "CHECKPOINT_NOT_VISIBLE_RETRY"


def _writes_body(
    saver: CheckpointWritePaths,
    thread_id: str,
    checkpoint_ns: str,
    checkpoint_id: str,
    task_id: str,
    task_path: str,
    encoded_writes: list[dict[str, Any]],
) -> dict[str, Any]:
    return {
        **saver._owner,
        "checkpointNs": checkpoint_ns,
        "checkpointId": checkpoint_id,
        "taskId": task_id,
        "taskPath": task_path,
        "writes": encoded_writes,
    }


def _remember_checkpoint_body(
    saver: CheckpointWritePaths,
    thread_id: str,
    checkpoint_ns: str,
    checkpoint_id: str,
    body: dict[str, Any],
) -> None:
    cache = OrderedDict(saver._checkpoint_put_bodies)
    cache[(thread_id, checkpoint_ns, checkpoint_id)] = body
    while len(cache) > 8:
        cache.popitem(last=False)
    saver._checkpoint_put_bodies.clear()
    saver._checkpoint_put_bodies.update(cache)


def _owner_class() -> type:
    """Late lookup of the owning class (it inherits this mixin)."""
    return _owner.CpAgentCheckpointSaver


def _retry_delay_ms(exc: CheckpointNotFoundError, attempt: int) -> float:
    delay_ms = exc.retry_after_ms
    if delay_ms is None or delay_ms <= 0:
        delay_ms = int(_owner._PENDING_WRITE_NOT_FOUND_BACKOFF_SECONDS * 1000) * (attempt + 1)
    return delay_ms / 1000.0


def _log_retry_exhausted(checkpoint_id: str, task_id: str) -> None:
    logger.warning(
        "checkpoint writes rejected after retries: checkpointId={} taskId={}",
        checkpoint_id,
        task_id,
    )


def _encode_writes(
    saver: CheckpointWritePaths,
    writes: Sequence[tuple[str, Any]],
) -> list[dict[str, Any]] | None:
    encoded_writes: list[dict[str, Any]] = []
    for index, (channel, value) in enumerate(writes):
        if isinstance(channel, str) and channel in FRAMEWORK_SCHEDULING_CHANNELS:
            _log_framework_channel_skip(channel, value)
            continue
        saver._require_checkpoint_safe_write_channel(channel, value)
        try:
            projected_value = (
                value
                if (
                    isinstance(channel, str)
                    and channel in SAFE_REACT_CONTROL_CHANNELS
                    and channel != "__start__"
                )
                or channel == "__interrupt__"
                else saver._value_for_storage(value)
            )
        except CheckpointUnsafeStateError as exc:
            saver._unsafe_state_seen.set()
            logger.warning(
                "checkpoint state is not checkpoint-safe; the run continues on in-memory state: channel={} reason={}",
                channel if isinstance(channel, str) else type(channel).__name__,
                exc,
            )
            return None
        payload_type, payload = saver.serde.dumps_typed(projected_value)
        encoded_writes.append(
            {
                "channel": channel,
                "payloadType": payload_type,
                "payloadBase64": base64.b64encode(payload).decode("ascii"),
                "writeIndex": WRITES_IDX_MAP.get(channel, index),
            }
        )
    return encoded_writes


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
        except CheckpointUnsafeStateError as exc:
            # Keep this Run alive with its in-memory Pregel state. Since no
            # checkpoint is written, a later continuation is blocked by the
            # CP branch-head/cursor freshness check.
            self._unsafe_state_seen.set()
            logger.warning(
                "checkpoint state is not checkpoint-safe; the run continues on in-memory state: "
                "ns={} checkpointId={} reason={}",
                checkpoint_ns,
                str(checkpoint["id"]),
                exc,
            )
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
        _remember_checkpoint_body(self, thread_id, checkpoint_ns, str(checkpoint["id"]), body)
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
        encoded_writes = _encode_writes(self, writes)
        if encoded_writes is None:
            return None
        body = _writes_body(self, thread_id, checkpoint_ns, checkpoint_id, task_id, task_path, encoded_writes)
        checkpoint_path = f"/{quote(thread_id, safe='')}/checkpoints"
        cached_body = self._checkpoint_put_bodies.get((thread_id, checkpoint_ns, checkpoint_id))
        for attempt in range(_owner._PENDING_WRITE_NOT_FOUND_RETRIES + 1):
            try:
                self._request_sync("POST", f"/{quote(thread_id, safe='')}/writes", json=body)
                return None
            except CheckpointNotFoundError as exc:
                if not _checkpoint_not_visible(exc):
                    raise
                if attempt >= _owner._PENDING_WRITE_NOT_FOUND_RETRIES:
                    _log_retry_exhausted(checkpoint_id, task_id)
                    raise
                if cached_body is not None:
                    self._request_sync("PUT", checkpoint_path, json=cached_body)
                _checkpoint_types.default_wait_for_checkpoint(_retry_delay_ms(exc, attempt))
        return None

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
        except CheckpointUnsafeStateError as exc:
            self._unsafe_state_seen.set()
            logger.warning(
                "checkpoint state is not checkpoint-safe; the run continues on in-memory state: "
                "ns={} checkpointId={} reason={}",
                checkpoint_ns,
                str(checkpoint["id"]),
                exc,
            )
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
        _remember_checkpoint_body(self, thread_id, checkpoint_ns, str(checkpoint["id"]), body)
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
        encoded_writes = _encode_writes(self, writes)
        if encoded_writes is None:
            return None
        body = _writes_body(self, thread_id, checkpoint_ns, checkpoint_id, task_id, task_path, encoded_writes)
        checkpoint_path = f"/{quote(thread_id, safe='')}/checkpoints"
        cached_body = self._checkpoint_put_bodies.get((thread_id, checkpoint_ns, checkpoint_id))
        for attempt in range(_owner._PENDING_WRITE_NOT_FOUND_RETRIES + 1):
            try:
                await self._arequest(
                    "POST",
                    f"/{quote(thread_id, safe='')}/writes",
                    json=body,
                )
                return None
            except CheckpointNotFoundError as exc:
                if not _checkpoint_not_visible(exc):
                    raise
                if attempt >= _owner._PENDING_WRITE_NOT_FOUND_RETRIES:
                    _log_retry_exhausted(checkpoint_id, task_id)
                    raise
                if cached_body is not None:
                    await self._arequest("PUT", checkpoint_path, json=cached_body)
                await _checkpoint_types.default_await_checkpoint(_retry_delay_ms(exc, attempt))
        return None
