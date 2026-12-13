"""put_writes visibility retries, replay cache and CP retry-after transport contract."""

from __future__ import annotations

import asyncio
import json
from uuid import uuid4

import httpx
import pytest
from _checkpoint_saver_fixtures import _run_immediate, _saver
from langchain_core.messages import HumanMessage
from langgraph.checkpoint.base import empty_checkpoint

from xihe_agent.agent_runner import checkpoint_saver as checkpoint_saver_module
from xihe_agent.agent_runner.checkpoint_saver import CheckpointNotFoundError, CpAgentCheckpointSaver


def test_async_put_writes_persists_control_channel_none_like_sync(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """Regression guard: control-channel writes may carry
    ``None`` scheduler values. Async ``aput_writes`` must persist them verbatim
    (mirroring sync ``put_writes``) instead of raising
    ``CheckpointStoreError("Checkpoint value has no checkpoint-safe projection")``,
    which aborted the LangGraph stream and left the chat Run ``ambiguous``.
    """
    saver = _saver()
    bodies: list[dict] = []

    async def request(method: str, path: str, *, json=None, **kwargs):
        bodies.append({"method": method, "path": path, "json": json})
        return None

    monkeypatch.setattr(saver, "_arequest", request)
    config = {
        "configurable": {
            "thread_id": saver.thread_id,
            "checkpoint_ns": "",
            "checkpoint_id": "checkpoint-control-none",
        }
    }

    _run_immediate(
        saver.aput_writes(
            config,
            [("branch:to:tools", None)],
            task_id="task-control-none",
        )
    )

    assert len(bodies) == 1
    assert bodies[0]["method"] == "POST"
    assert bodies[0]["path"].endswith("/writes")
    writes = bodies[0]["json"]["writes"]
    assert [write["channel"] for write in writes] == ["branch:to:tools"]


def test_async_put_writes_retries_pending_checkpoint_not_found(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """A pending write whose checkpoint is not yet visible to CP (404) is retried
    rather than aborting the Run (the writes table has an FK to the checkpoint)."""
    saver = _saver()
    calls = {"writes": 0}

    async def request(method: str, path: str, *, json=None, **kwargs):
        if method == "POST" and path.endswith("/writes"):
            calls["writes"] += 1
            if calls["writes"] == 1:
                raise CheckpointNotFoundError(
                    "checkpoint not visible yet", code="CHECKPOINT_NOT_VISIBLE_RETRY", retry_after_ms=1
                )
        return None

    monkeypatch.setattr(saver, "_arequest", request)
    monkeypatch.setattr("xihe_agent.agent_runner.checkpoint_types.default_await_checkpoint", _noop_await)
    monkeypatch.setattr("xihe_agent.agent_runner.checkpoint_types.default_wait_for_checkpoint", _noop_wait)
    config = {
        "configurable": {
            "thread_id": saver.thread_id,
            "checkpoint_ns": "",
            "checkpoint_id": "checkpoint-retry",
        }
    }

    asyncio.run(
        saver.aput_writes(
            config,
            [("messages", HumanMessage(content="later safe write"))],
            task_id="task-retry",
        )
    )

    assert calls["writes"] == 2


async def _noop_await(seconds: float) -> None:
    return None


def _noop_wait(seconds: float) -> None:
    return None


def test_async_put_writes_replays_cached_checkpoint_put_before_retrying(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    saver = _saver()
    checkpoint = empty_checkpoint()
    checkpoint["id"] = "checkpoint-async-replay"
    checkpoint["channel_values"] = {
        "messages": [HumanMessage(content="async replay checkpoint", id="async-replay-message")]
    }
    calls: list[tuple[str, str, dict | None]] = []
    write_attempts = 0

    async def request(method: str, path: str, *, json=None, **kwargs):
        nonlocal write_attempts
        calls.append((method, path, json))
        if method == "POST" and path.endswith("/writes"):
            write_attempts += 1
            if write_attempts == 1:
                raise CheckpointNotFoundError(
                    "checkpoint not visible yet", code="CHECKPOINT_NOT_VISIBLE_RETRY", retry_after_ms=250
                )
        return None

    monkeypatch.setattr(saver, "_arequest", request)
    monkeypatch.setattr("xihe_agent.agent_runner.checkpoint_types.default_await_checkpoint", _noop_await)
    monkeypatch.setattr("xihe_agent.agent_runner.checkpoint_types.default_wait_for_checkpoint", _noop_wait)
    config = {"configurable": {"thread_id": saver.thread_id, "checkpoint_ns": ""}}

    asyncio.run(saver.aput(config, checkpoint, {"source": "loop", "step": 0}, {}))
    asyncio.run(
        saver.aput_writes(
            {**config, "configurable": {**config["configurable"], "checkpoint_id": checkpoint["id"]}},
            [("messages", HumanMessage(content="async pending replay", id="async-pending-message"))],
            task_id="task-async-replay",
        )
    )

    assert [(method, path) for method, path, _ in calls] == [
        ("PUT", f"/{saver.thread_id}/checkpoints"),
        ("POST", f"/{saver.thread_id}/writes"),
        ("PUT", f"/{saver.thread_id}/checkpoints"),
        ("POST", f"/{saver.thread_id}/writes"),
    ]
    assert calls[2][2] == calls[0][2]
    assert calls[2][2]["checkpointId"] == checkpoint["id"]
    assert write_attempts == 2


def test_checkpoint_replay_cache_is_scoped_by_the_full_checkpoint_key(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    saver = _saver()
    checkpoint_id = "checkpoint-shared-key"
    current_body = {"checkpointId": checkpoint_id, "checkpointNs": "", "marker": "current"}
    saver._checkpoint_put_bodies[(saver.thread_id, "", checkpoint_id)] = current_body
    saver._checkpoint_put_bodies[(str(uuid4()), "", checkpoint_id)] = {
        "checkpointId": checkpoint_id,
        "checkpointNs": "",
        "marker": "other-thread",
    }
    saver._checkpoint_put_bodies[(saver.thread_id, "branch-other", checkpoint_id)] = {
        "checkpointId": checkpoint_id,
        "checkpointNs": "branch-other",
        "marker": "other-branch",
    }
    saver._checkpoint_put_bodies[(saver.thread_id, "", "checkpoint-other-id")] = {
        "checkpointId": "checkpoint-other-id",
        "checkpointNs": "",
        "marker": "other-id",
    }
    calls: list[tuple[str, str, dict | None]] = []
    write_attempts = 0

    def request(method: str, path: str, *, json=None, **kwargs):
        nonlocal write_attempts
        calls.append((method, path, json))
        if method == "POST" and path.endswith("/writes"):
            write_attempts += 1
            if write_attempts == 1:
                raise CheckpointNotFoundError(
                    "checkpoint not visible yet", code="CHECKPOINT_NOT_VISIBLE_RETRY", retry_after_ms=250
                )
        return None

    monkeypatch.setattr(saver, "_request_sync", request)
    monkeypatch.setattr(
        "xihe_agent.agent_runner.checkpoint_types.default_wait_for_checkpoint",
        lambda seconds: None,
    )
    config = {
        "configurable": {
            "thread_id": saver.thread_id,
            "checkpoint_ns": "",
            "checkpoint_id": checkpoint_id,
        }
    }

    saver.put_writes(config, [("messages", HumanMessage(content="safe keyed replay"))], task_id="task-keyed-replay")

    assert [(method, path) for method, path, _ in calls] == [
        ("POST", f"/{saver.thread_id}/writes"),
        ("PUT", f"/{saver.thread_id}/checkpoints"),
        ("POST", f"/{saver.thread_id}/writes"),
    ]
    assert calls[1][2] == current_body
    assert write_attempts == 2


def test_sync_put_writes_retries_the_advertised_delay(monkeypatch: pytest.MonkeyPatch) -> None:
    saver = _saver()
    calls: list[float] = []

    def request(method: str, path: str, *, json=None, **kwargs):
        if not calls:
            calls.append(0.0)
            raise CheckpointNotFoundError(
                "checkpoint not visible yet", code="CHECKPOINT_NOT_VISIBLE_RETRY", retry_after_ms=250
            )
        calls.append(250.0)
        return None

    monkeypatch.setattr(saver, "_request_sync", request)
    monkeypatch.setattr(
        "xihe_agent.agent_runner.checkpoint_types.default_wait_for_checkpoint",
        lambda seconds: calls.__setitem__(0, seconds * 1000),
    )
    config = {
        "configurable": {
            "thread_id": saver.thread_id,
            "checkpoint_ns": "",
            "checkpoint_id": "checkpoint-sync-retry",
        }
    }
    saver.put_writes(config, [("messages", HumanMessage(content="safe retry write"))], task_id="task-sync-retry")

    assert calls[0] == 250
    assert len(calls) == 2


def test_sync_put_writes_does_not_retry_a_real_missing_checkpoint(monkeypatch: pytest.MonkeyPatch) -> None:
    saver = _saver()
    waits: list[float] = []
    calls = {"writes": 0}

    def request(method: str, path: str, *, json=None, **kwargs):
        calls["writes"] += 1
        raise CheckpointNotFoundError("checkpoint is genuinely missing", code="CHECKPOINT_TARGET_NOT_FOUND")

    monkeypatch.setattr(saver, "_request_sync", request)
    monkeypatch.setattr(
        "xihe_agent.agent_runner.checkpoint_types.default_wait_for_checkpoint",
        lambda seconds: waits.append(seconds),
    )
    config = {
        "configurable": {
            "thread_id": saver.thread_id,
            "checkpoint_ns": "",
            "checkpoint_id": "checkpoint-real-missing",
        }
    }

    with pytest.raises(CheckpointNotFoundError):
        saver.put_writes(config, [("messages", HumanMessage(content="safe missing write"))], task_id="task-missing")

    assert calls["writes"] == 1
    assert waits == []


def test_sync_put_writes_does_not_retry_an_unclassified_404(monkeypatch: pytest.MonkeyPatch) -> None:
    saver = _saver()
    waits: list[float] = []
    calls = {"writes": 0}

    def request(method: str, path: str, *, json=None, **kwargs):
        calls["writes"] += 1
        raise CheckpointNotFoundError("checkpoint 404 has no code", code=None)

    monkeypatch.setattr(saver, "_request_sync", request)
    monkeypatch.setattr(
        "xihe_agent.agent_runner.checkpoint_types.default_wait_for_checkpoint",
        lambda seconds: waits.append(seconds),
    )
    config = {
        "configurable": {
            "thread_id": saver.thread_id,
            "checkpoint_ns": "",
            "checkpoint_id": "checkpoint-unclassified",
        }
    }

    with pytest.raises(CheckpointNotFoundError):
        saver.put_writes(
            config, [("messages", HumanMessage(content="safe unclassified write"))], task_id="task-no-code"
        )

    assert calls["writes"] == 1
    assert waits == []


def test_sync_put_writes_without_cached_checkpoint_put_only_retries_the_write(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    saver = _saver()
    calls: list[tuple[str, str]] = []
    waits: list[float] = []
    write_attempts = 0

    def request(method: str, path: str, *, json=None, **kwargs):
        nonlocal write_attempts
        calls.append((method, path))
        if method == "POST" and path.endswith("/writes"):
            write_attempts += 1
            if write_attempts == 1:
                raise CheckpointNotFoundError(
                    "checkpoint not visible yet", code="CHECKPOINT_NOT_VISIBLE_RETRY", retry_after_ms=250
                )
        return None

    monkeypatch.setattr(saver, "_request_sync", request)
    monkeypatch.setattr(
        "xihe_agent.agent_runner.checkpoint_types.default_wait_for_checkpoint",
        lambda seconds: waits.append(seconds),
    )
    config = {
        "configurable": {
            "thread_id": saver.thread_id,
            "checkpoint_ns": "",
            "checkpoint_id": "checkpoint-no-cached-put",
        }
    }

    saver.put_writes(config, [("messages", HumanMessage(content="safe uncached retry"))], task_id="task-no-cached-put")

    assert calls == [
        ("POST", f"/{saver.thread_id}/writes"),
        ("POST", f"/{saver.thread_id}/writes"),
    ]
    assert waits == [0.25]


def test_sync_put_writes_raises_after_exhausting_visibility_retries(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    saver = _saver()
    checkpoint = empty_checkpoint()
    checkpoint["id"] = "checkpoint-exhausted-retries"
    checkpoint["channel_values"] = {"messages": [HumanMessage(content="safe exhausted checkpoint")]}
    calls: list[str] = []
    waits: list[float] = []

    def request(method: str, path: str, *, json=None, **kwargs):
        calls.append(method)
        if method == "POST":
            raise CheckpointNotFoundError(
                "checkpoint not visible yet", code="CHECKPOINT_NOT_VISIBLE_RETRY", retry_after_ms=1
            )
        return None

    monkeypatch.setattr(saver, "_request_sync", request)
    monkeypatch.setattr(
        "xihe_agent.agent_runner.checkpoint_types.default_wait_for_checkpoint",
        lambda seconds: waits.append(seconds),
    )
    base_config = {"configurable": {"thread_id": saver.thread_id, "checkpoint_ns": ""}}
    saver.put(base_config, checkpoint, {"source": "loop", "step": 0}, {})
    config = {
        **base_config,
        "configurable": {**base_config["configurable"], "checkpoint_id": checkpoint["id"]},
    }

    with pytest.raises(CheckpointNotFoundError, match="checkpoint not visible yet"):
        saver.put_writes(config, [("messages", HumanMessage(content="safe exhausted write"))], task_id="task-exhausted")

    assert calls.count("POST") == checkpoint_saver_module._PENDING_WRITE_NOT_FOUND_RETRIES + 1
    assert calls.count("PUT") == checkpoint_saver_module._PENDING_WRITE_NOT_FOUND_RETRIES + 1
    assert len(waits) == checkpoint_saver_module._PENDING_WRITE_NOT_FOUND_RETRIES


def test_async_put_writes_raises_after_exhausting_visibility_retries(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    saver = _saver()
    checkpoint = empty_checkpoint()
    checkpoint["id"] = "checkpoint-async-exhausted"
    checkpoint["channel_values"] = {"messages": [HumanMessage(content="safe async exhausted checkpoint")]}
    calls: list[str] = []
    waits: list[float] = []

    async def request(method: str, path: str, *, json=None, **kwargs):
        calls.append(method)
        if method == "POST":
            raise CheckpointNotFoundError(
                "checkpoint not visible yet", code="CHECKPOINT_NOT_VISIBLE_RETRY", retry_after_ms=1
            )
        return None

    async def await_checkpoint(seconds: float) -> None:
        waits.append(seconds)

    monkeypatch.setattr(saver, "_arequest", request)
    monkeypatch.setattr("xihe_agent.agent_runner.checkpoint_types.default_await_checkpoint", await_checkpoint)
    base_config = {"configurable": {"thread_id": saver.thread_id, "checkpoint_ns": ""}}
    config = {
        **base_config,
        "configurable": {**base_config["configurable"], "checkpoint_id": checkpoint["id"]},
    }

    async def run() -> None:
        await saver.aput(base_config, checkpoint, {"source": "loop", "step": 0}, {})
        with pytest.raises(CheckpointNotFoundError, match="checkpoint not visible yet"):
            await saver.aput_writes(
                config,
                [("messages", HumanMessage(content="safe async exhausted write"))],
                task_id="task-async-exhausted",
            )

    asyncio.run(run())

    assert calls.count("POST") == checkpoint_saver_module._PENDING_WRITE_NOT_FOUND_RETRIES + 1
    assert calls.count("PUT") == checkpoint_saver_module._PENDING_WRITE_NOT_FOUND_RETRIES + 1
    assert len(waits) == checkpoint_saver_module._PENDING_WRITE_NOT_FOUND_RETRIES


def test_sync_put_writes_replays_the_checkpoint_put_before_retrying(monkeypatch: pytest.MonkeyPatch) -> None:
    saver = _saver()
    checkpoint = empty_checkpoint()
    checkpoint["id"] = "checkpoint-replay"
    checkpoint["channel_values"] = {"messages": [HumanMessage(content="original checkpoint", id="human-replay")]}
    calls: list[tuple[str, str]] = []
    writes_attempts = 0

    def request(method: str, path: str, *, json=None, **kwargs):
        nonlocal writes_attempts
        calls.append((method, path))
        if method == "POST" and path.endswith("/writes"):
            writes_attempts += 1
            if writes_attempts == 1:
                raise CheckpointNotFoundError(
                    "checkpoint not visible yet", code="CHECKPOINT_NOT_VISIBLE_RETRY", retry_after_ms=250
                )
        return None

    monkeypatch.setattr(saver, "_request_sync", request)
    monkeypatch.setattr(
        "xihe_agent.agent_runner.checkpoint_types.default_wait_for_checkpoint",
        lambda seconds: None,
    )
    config = {"configurable": {"thread_id": saver.thread_id, "checkpoint_ns": ""}}

    saver.put(config, checkpoint, {"source": "loop", "step": 0}, {})
    saver.put_writes(
        {**config, "configurable": {**config["configurable"], "checkpoint_id": "checkpoint-replay"}},
        [("messages", HumanMessage(content="pending replay write"))],
        task_id="task-put-replay",
    )

    assert calls == [
        ("PUT", f"/{saver.thread_id}/checkpoints"),
        ("POST", f"/{saver.thread_id}/writes"),
        ("PUT", f"/{saver.thread_id}/checkpoints"),
        ("POST", f"/{saver.thread_id}/writes"),
    ]


def test_transport_reads_cp_retry_after_contract() -> None:
    response = httpx.Response(
        404,
        headers={"Retry-After": "1"},
        content=json.dumps(
            {
                "code": "CHECKPOINT_NOT_VISIBLE_RETRY",
                "retryable": True,
                "retryAfterMs": 250,
                "branch": "CHECKPOINT_ROW_MISSING",
            }
        ).encode(),
    )

    failure = CpAgentCheckpointSaver._not_found_error(response, "POST", "/thread/writes")

    assert failure.code == "CHECKPOINT_NOT_VISIBLE_RETRY"
    assert failure.retry_after_ms == 250


def test_transport_uses_retry_after_header_when_body_has_no_retry_after_ms() -> None:
    response = httpx.Response(
        404,
        headers={"Retry-After": "1"},
        content=json.dumps(
            {
                "code": "CHECKPOINT_NOT_VISIBLE_RETRY",
                "retryable": True,
                "branch": "CHECKPOINT_ROW_MISSING",
            }
        ).encode(),
    )

    failure = CpAgentCheckpointSaver._not_found_error(response, "POST", "/thread/writes")

    assert failure.code == "CHECKPOINT_NOT_VISIBLE_RETRY"
    assert failure.retry_after_ms == 1000
