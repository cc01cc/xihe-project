"""Shared checkpoint saver types, errors and frozen constants.

Kept in a leaf module so the saver and every mixin can import them without a
cycle. ``checkpoint_saver`` re-exports each name, so existing imports and
``monkeypatch`` targets such as ``_PENDING_WRITE_NOT_FOUND_BACKOFF_SECONDS``
keep resolving.
"""

from __future__ import annotations

from typing import Any, Protocol

from loguru import logger


class CheckpointSaverAttrs(Protocol):
    """Attribute surface shared by the saver's mixins (typing only, no behaviour).

    The runtime class is assembled from the ``checkpoint_*`` mixin modules, so
    each mixin calls sibling members declared in a different mixin. Declaring
    them here lets every mixin type-check as the concrete class without a
    runtime base class or metaclass.
    """

    _base_url: str
    _headers: dict[str, str]
    _owner: dict[str, Any]
    _source_run_id: str | None
    _probe_id: str | None
    _producer_version: str
    _unsafe_state_seen: Any
    _thread_id: str | None
    _lineage_id: str | None
    _schema_version: int | None
    _trace_metadata: dict[str, Any] | None
    _checkpoint_put_bodies: dict[tuple[str, str, str], dict[str, Any]]
    serde: Any
    _checkpoint_safe_schemas: dict[str, Any]
    _event_sequence_provider: Any
    _LIST_PAGE_SIZE: int

    # Sibling members are declared permissively on purpose: this Protocol is a
    # typing surface only (see the class docstring), so an exact signature here
    # would restate each implementing module's signature and turn every harmless
    # difference into an `override` error. Callers are checked against the
    # concrete method in the module that defines it.
    def _accept_lineage(self, *args: Any, **kwargs: Any) -> Any: ...
    def _config_parts(self, *args: Any, **kwargs: Any) -> Any: ...
    def _require_thread(self, *args: Any, **kwargs: Any) -> Any: ...
    def _checkpoint_config(self, *args: Any, **kwargs: Any) -> Any: ...
    def _safe_metadata(self, *args: Any, **kwargs: Any) -> Any: ...
    def _metadata_for_write(self, *args: Any, **kwargs: Any) -> Any: ...
    def _tuple(self, *args: Any, **kwargs: Any) -> Any: ...
    def _load_typed_payload(self, *args: Any, **kwargs: Any) -> Any: ...
    def _validate_trace_metadata(self, *args: Any, **kwargs: Any) -> Any: ...
    def _checkpoint_for_storage(self, *args: Any, **kwargs: Any) -> Any: ...
    def _value_for_storage(self, *args: Any, **kwargs: Any) -> Any: ...
    def _safe_bounded_id(self, *args: Any, **kwargs: Any) -> Any: ...
    def _safe_message_id(self, *args: Any, **kwargs: Any) -> Any: ...
    def _is_safe_checkpoint_channel(self, *args: Any, **kwargs: Any) -> Any: ...
    def _require_checkpoint_safe_write_channel(self, *args: Any, **kwargs: Any) -> Any: ...
    def _list_sync(self, *args: Any, **kwargs: Any) -> Any: ...
    def _list_async(self, *args: Any, **kwargs: Any) -> Any: ...
    def _page_limit(self, *args: Any, **kwargs: Any) -> Any: ...
    def _validate_list_page(self, *args: Any, **kwargs: Any) -> Any: ...
    def _add_filter_params(self, *args: Any, **kwargs: Any) -> Any: ...
    def _request_sync(self, *args: Any, **kwargs: Any) -> Any: ...
    async def _arequest(self, *args: Any, **kwargs: Any) -> Any: ...
    def _filter_is_storable(self, *args: Any, **kwargs: Any) -> Any: ...
    def _iter_async(self, *args: Any, **kwargs: Any) -> Any: ...
    def _safe_originating_tool_call_id(self, *args: Any, **kwargs: Any) -> Any: ...
    def _safe_messages_for_storage(self, *args: Any, **kwargs: Any) -> Any: ...
    def get_tuple(self, *args: Any, **kwargs: Any) -> Any: ...
    async def aget_tuple(self, *args: Any, **kwargs: Any) -> Any: ...

    @property
    def thread_id(self) -> str: ...

    @property
    def trace_metadata(self) -> dict[str, Any]: ...


class CheckpointStoreError(RuntimeError):
    """A generic saver failure that deliberately excludes request/response data."""


class CheckpointUnsafeStateError(CheckpointStoreError):
    """The current graph state is usable in memory but unsafe to persist."""


class CheckpointNotFoundError(CheckpointStoreError):
    """The referenced graph checkpoint is not (yet) visible to CP.

    ``put`` and ``put_writes`` are separate requests; a write can reach CP before
    the checkpoint insert is visible. CP answers with
    ``CHECKPOINT_NOT_VISIBLE_RETRY`` and advertises ``retryAfterMs``; callers
    replay the checkpoint PUT, then retry the write with that bounded delay.
    A checkpoint that never lands remains fail-closed.
    """

    def __init__(self, message: str, *, code: str | None = None, retry_after_ms: int | None = None) -> None:
        super().__init__(message)
        self.code = code
        self.retry_after_ms = retry_after_ms


# `schemaVersion` on a CP lineage is the Agent graph-state schema version. It is
# intentionally separate from Flyway's database schema version.
SUPPORTED_STATE_SCHEMA_VERSION = 1
SUPPORTED_LANGGRAPH_CHECKPOINT_VERSIONS = {2, 4}
SAFE_REACT_CONTROL_CHANNELS = {
    "__start__",
    "branch:to:model",
    "branch:to:tools",
    # Dynamic spawn-join barrier (runs before the next model call).
    "branch:to:spawn_barrier.before_model",
    "branch:to:__end__",
}
# The LangGraph saver API includes a method named ``list``; inside
# ``CpAgentCheckpointSaver`` that method shadows the builtin for annotations written
# in the class body. Bind the builtin once at module scope so those annotations stay
# valid and keep their element types (otherwise mypy degrades them to an unusable
# ``list?[...]`` partial type).
_BuiltinList = list


SAFE_REACT_NODE_NAMES = {
    "__input__",
    "__start__",
    "__end__",
    "__interrupt__",
    "model",
    "tools",
    # The middleware node that pauses a parent after spawn_agent.
    "spawn_barrier.before_model",
}
# LangGraph's internal task-scheduling channel carries `Send` values ("which tasks
# run next"). It belongs with the deliberately emptied `pending_sends`: never written
# to a checkpoint (the framework recomputes it from graph state on resume), but every
# skip is logged so audits can confirm only framework scheduling was dropped.
FRAMEWORK_SCHEDULING_CHANNELS = {"__pregel_tasks"}

# Bounded fallback when CP omits retryAfterMs. The normal protocol uses CP's
# advertised value; tests and callers inject the waiter instead of sleeping.
_PENDING_WRITE_NOT_FOUND_RETRIES = 6
_PENDING_WRITE_NOT_FOUND_BACKOFF_SECONDS = 0.25


def default_wait_for_checkpoint(seconds: float) -> None:
    """Blocking fallback used only when CP did not advertise retryAfterMs."""
    import time

    time.sleep(seconds)


async def default_await_checkpoint(seconds: float) -> None:
    """Async fallback used only when CP did not advertise retryAfterMs."""
    import asyncio

    await asyncio.sleep(seconds)


def _log_framework_channel_skip(channel: Any, value: Any) -> None:
    logger.info(
        "[LIFECYCLE] service=agent event=checkpoint_framework_channel_skipped"
        " channel={} valueType={} reason=framework_scheduling",
        channel,
        type(value).__name__,
    )
