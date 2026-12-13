"""Shared saver factory and immediate-coroutine driver for checkpoint_saver tests."""

from __future__ import annotations

from uuid import uuid4

from run_lease_support import make_run_lease

from xihe_agent.agent_runner.checkpoint_saver import CpAgentCheckpointSaver
from xihe_agent.interfaces.tool import ToolSpec


def _saver(*, tool_specs: tuple[ToolSpec, ...] = ()) -> CpAgentCheckpointSaver:
    saver = CpAgentCheckpointSaver(
        cp_url="http://cp.invalid",
        run_lease=make_run_lease(run_id="run-fixture", session_id="session-fixture", workspace_id="ws-1"),
        session_id=str(uuid4()),
        user_id=str(uuid4()),
        workspace_id=str(uuid4()),
        tool_specs=tool_specs,
    )
    saver._thread_id = str(uuid4())
    saver._lineage_id = str(uuid4())
    saver._schema_version = 1
    saver._trace_metadata = {
        "lineageId": saver._lineage_id,
        "sourceRunId": None,
        "sessionId": saver._owner["sessionId"],
        "branchId": str(uuid4()),
        "userId": saver._owner["userId"],
        "workspaceId": saver._owner["workspaceId"],
        "stateSchemaVersion": 1,
        "createdAt": "2026-10-14T00:00:00Z",
        "producerVersion": "0.1.0",
    }
    return saver


def _run_immediate(awaitable):
    """Drive a mocked async saver path that must not perform real I/O."""
    try:
        awaitable.send(None)
    except StopIteration as completed:
        return completed.value
    raise AssertionError("test coroutine attempted asynchronous I/O")
