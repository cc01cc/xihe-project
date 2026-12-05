"""CP-mediated LangGraph checkpoint saver.

The Agent serializes checkpoint values with the locked LangGraph serializer and
transports opaque bytes to Control Plane. It never receives PostgreSQL settings
or opens a database connection.
"""
from __future__ import annotations

from collections.abc import Callable, Mapping, Sequence
from importlib.metadata import PackageNotFoundError, version
from threading import Event
from typing import Any
from urllib.parse import quote

from langchain_core.runnables import RunnableConfig
from langgraph.checkpoint.base import BaseCheckpointSaver

from xihe_agent.agent_runner.checkpoint_paging import CheckpointListPaging
from xihe_agent.agent_runner.checkpoint_reads import CheckpointReadPaths
from xihe_agent.agent_runner.checkpoint_rows import CheckpointRowProjection
from xihe_agent.agent_runner.checkpoint_storage import CheckpointStorageProjection
from xihe_agent.agent_runner.checkpoint_transport import CheckpointTransport
from xihe_agent.agent_runner.checkpoint_types import (  # noqa: F401 - re-exported
    FRAMEWORK_SCHEDULING_CHANNELS,
    SAFE_REACT_CONTROL_CHANNELS,
    SAFE_REACT_NODE_NAMES,
    SUPPORTED_LANGGRAPH_CHECKPOINT_VERSIONS,
    SUPPORTED_STATE_SCHEMA_VERSION,
    CheckpointNotFoundError,
    CheckpointStoreError,
    CheckpointUnsafeStateError,
    _BuiltinList,
    _log_framework_channel_skip,
)
from xihe_agent.agent_runner.checkpoint_writes import CheckpointWritePaths
from xihe_agent.interfaces.tool import (
    CHECKPOINT_SAFE_PROBE_SCHEMA,
    CHECKPOINT_SAFE_PROBE_TOOL_NAME,
    CheckpointSafeToolSchema,
    ToolSpec,
)

# Bounded readiness retry for pending writes whose checkpoint is not yet visible
# to CP (see CheckpointNotFoundError). Total wait ~5s across the attempts.
_PENDING_WRITE_NOT_FOUND_RETRIES = 6
_PENDING_WRITE_NOT_FOUND_BACKOFF_SECONDS = 0.25


class CpAgentCheckpointSaver(
    CheckpointReadPaths,
    CheckpointWritePaths,
    CheckpointListPaging,
    CheckpointRowProjection,
    CheckpointStorageProjection,
    CheckpointTransport,
    BaseCheckpointSaver[str],
):
    """A single-session BaseCheckpointSaver backed by CP internal endpoints."""

    _LIST_PAGE_SIZE = 2

    def __init__(
        self,
        *,
        cp_url: str,
        service_token: str,
        session_id: str,
        user_id: str,
        workspace_id: str,
        source_run_id: str | None = None,
        probe_id: str | None = None,
        producer_version: str | None = None,
        event_sequence_provider: Callable[[], int] | None = None,
        tool_specs: Sequence[ToolSpec] = (),
        checkpoint_safe_schemas: Mapping[str, CheckpointSafeToolSchema] | None = None,
        serde: Any | None = None,
    ) -> None:
        super().__init__(serde=serde)
        if not isinstance(service_token, str) or not service_token.strip():
            # task-1231 (D-1953): the checkpointer writes into CP under this run's identity.
            # A blank token is a dispatch bug, not something to paper over with the instance
            # credential — fail where the mistake is, not as a 403 three layers down.
            raise ValueError("CpAgentCheckpointSaver requires a per-run service token")
        self._base_url = cp_url.rstrip("/") + "/internal/v1/agent/checkpoints"
        self._headers = {"Authorization": f"Bearer {service_token}"}
        self._owner = {
            "sessionId": session_id,
            "userId": user_id,
            "workspaceId": workspace_id,
        }
        self._source_run_id = source_run_id
        self._probe_id = probe_id
        self._producer_version = producer_version or _installed_producer_version()
        self._event_sequence_provider = event_sequence_provider
        self._checkpoint_safe_schemas = {CHECKPOINT_SAFE_PROBE_TOOL_NAME: CHECKPOINT_SAFE_PROBE_SCHEMA}
        for spec in tool_specs:
            if not isinstance(spec, ToolSpec):
                raise ValueError("checkpoint-safe tool registration is invalid")
            if spec.checkpoint_safe_schema is None:
                continue
            existing = self._checkpoint_safe_schemas.get(spec.name)
            if existing is not None and existing != spec.checkpoint_safe_schema:
                raise ValueError("checkpoint-safe tool schema registration conflicts")
            self._checkpoint_safe_schemas[spec.name] = spec.checkpoint_safe_schema
        for name, schema in (checkpoint_safe_schemas or {}).items():
            if not isinstance(name, str) or not name or not isinstance(schema, CheckpointSafeToolSchema):
                raise ValueError("checkpoint-safe tool schema registration is invalid")
            existing = self._checkpoint_safe_schemas.get(name)
            if existing is not None and existing != schema:
                raise ValueError("checkpoint-safe tool schema registration conflicts")
            self._checkpoint_safe_schemas[name] = schema
        self._thread_id: str | None = None
        self._lineage_id: str | None = None
        self._schema_version: int | None = None
        self._trace_metadata: dict[str, Any] | None = None
        self._checkpoint_put_bodies: dict[tuple[str, str, str], dict[str, Any]] = {}
        self._unsafe_state_seen = Event()


    @classmethod
    async def attach(cls, *, thread_id: str, **kwargs: Any) -> CpAgentCheckpointSaver:
        """Rebind a new Agent process to an existing CP-owned lineage."""
        saver = cls(**kwargs)
        result = await saver._arequest(
            "GET",
            f"/lineages/{quote(thread_id, safe='')}",
            params={**saver._owner, "sourceRunId": saver._source_run_id, "probeId": saver._probe_id},
        )
        saver._accept_lineage(
            result,
            expected_thread_id=thread_id,
            expected_source_run_id=saver._source_run_id,
            expected_probe_id=saver._probe_id,
            check_source_run_id=True,
            check_producer_version=False,
        )
        return saver

    def _accept_lineage(
        self,
        result: dict[str, Any],
        *,
        expected_thread_id: str | None,
        expected_source_run_id: str | None,
        expected_probe_id: str | None,
        check_source_run_id: bool,
        check_producer_version: bool,
    ) -> None:
        if (
            not isinstance(result, dict)
            or type(result.get("schemaVersion")) is not int
            or result["schemaVersion"] != SUPPORTED_STATE_SCHEMA_VERSION
        ):
            raise CheckpointStoreError("CP checkpoint state schema is unsupported")
        source_run_id = result.get("sourceRunId")
        probe_id = result.get("probeId")
        if (
            result.get("sessionId") != self._owner["sessionId"]
            or (check_source_run_id and source_run_id != expected_source_run_id)
            or probe_id != expected_probe_id
            or result.get("userId") != self._owner["userId"]
            or result.get("workspaceId") != self._owner["workspaceId"]
            or (expected_thread_id is not None and result.get("threadId") != expected_thread_id)
            or not result.get("branchId")
            or not result.get("createdAt")
            or not result.get("lineageId")
            or not result.get("threadId")
            or not result.get("producerVersion")
            or (check_producer_version and result.get("producerVersion") != self._producer_version)
        ):
            raise CheckpointStoreError("CP checkpoint lineage scope mismatch")
        self._thread_id = str(result["threadId"])
        self._lineage_id = str(result["lineageId"])
        self._source_run_id = str(source_run_id) if source_run_id is not None else None
        self._probe_id = str(probe_id) if probe_id is not None else None
        self._schema_version = result["schemaVersion"]
        self._producer_version = str(result["producerVersion"])
        self._trace_metadata = {
            "lineageId": self._lineage_id,
            "sourceRunId": self._source_run_id,
            "probeId": self._probe_id,
            "sessionId": self._owner["sessionId"],
            "branchId": str(result["branchId"]),
            "userId": self._owner["userId"],
            "workspaceId": self._owner["workspaceId"],
            "stateSchemaVersion": self._schema_version,
            "createdAt": str(result["createdAt"]),
            "producerVersion": self._producer_version,
        }

    @property
    def thread_id(self) -> str:
        if self._thread_id is None:
            raise CheckpointStoreError("CP checkpoint lineage is not initialized")
        return self._thread_id

    @property
    def lineage_id(self) -> str:
        if self._lineage_id is None:
            raise CheckpointStoreError("CP checkpoint lineage is not initialized")
        return self._lineage_id

    @property
    def schema_version(self) -> int:
        if self._schema_version is None:
            raise CheckpointStoreError("CP checkpoint lineage is not initialized")
        return self._schema_version

    @property
    def trace_metadata(self) -> dict[str, Any]:
        if self._trace_metadata is None:
            raise CheckpointStoreError("CP checkpoint lineage is not initialized")
        return dict(self._trace_metadata)


    def _config_parts(self, config: RunnableConfig) -> tuple[str, str, str | None]:
        configurable = config.get("configurable", {})
        thread_id = str(configurable.get("thread_id") or self.thread_id)
        self._require_thread(thread_id)
        checkpoint_ns = str(configurable.get("checkpoint_ns") or "")
        checkpoint_id = configurable.get("checkpoint_id")
        return thread_id, checkpoint_ns, str(checkpoint_id) if checkpoint_id is not None else None

    def _require_thread(self, thread_id: str) -> None:
        if thread_id != self.thread_id:
            raise CheckpointStoreError("CP checkpoint thread scope mismatch")


def _installed_producer_version() -> str:
    try:
        return version("xihe-agent")
    except PackageNotFoundError:
        # Source-only test runners may not install the project metadata.
        return "unknown"
