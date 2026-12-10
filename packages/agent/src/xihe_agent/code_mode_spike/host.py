"""Python parent for the QuickJS guest.

The parent owns the process lifetime, timeout, and gateway. The guest sees only
the binding metadata encoded in the execute frame; no Python object is passed
into QuickJS.
"""

from __future__ import annotations

import asyncio
import os
from collections.abc import Awaitable, Callable
from pathlib import Path
from typing import Any

from xihe_agent.code_mode_spike.gateway import GatewayError, ToolGateway
from xihe_agent.code_mode_spike.protocol import (
    DEFAULT_TIMEOUT_MS,
    MAX_OUTPUT_CHARS,
    MAX_SOURCE_BYTES,
    ExecuteFrame,
    ToolBinding,
    decode_frame,
    encode_frame,
)
from xihe_agent.tool_catalog import CatalogEntry


class CodeModeError(Exception):
    pass


def _spawn_environment() -> dict[str, str]:
    allowed = ("PATH", "SystemRoot", "WINDIR", "TEMP", "TMP", "HOME")
    return {name: os.environ[name] for name in allowed if name in os.environ}


async def _read_frame(stream: asyncio.StreamReader) -> dict[str, Any]:
    header = await stream.readexactly(4)
    length = int.from_bytes(header, "big")
    body = await stream.readexactly(length)
    return decode_frame(body)


def _guest_path() -> Path:
    override = os.environ.get("XIHE_CODE_MODE_SPIKE_GUEST")
    if override:
        return Path(override)
    return Path(__file__).resolve().parents[3] / "spikes" / "code-mode-phase2" / "guest.mjs"


async def run_code_mode(  # noqa: C901 — process lifetime + timeout + gateway pump in one boundary
    source: str,
    bindings: tuple[ToolBinding, ...],
    executor: Callable[[str, dict[str, Any]], Awaitable[str]],
    *,
    run_id: str = "spike",
    timeout_ms: int = DEFAULT_TIMEOUT_MS,
    max_output_chars: int = MAX_OUTPUT_CHARS,
    node: str = "node",
    frozen_catalog: tuple[CatalogEntry, ...] | None = None,
) -> dict[str, Any]:
    """Run one exec cell and return its bounded result or an explicit error."""
    if len(source.encode("utf-8")) > MAX_SOURCE_BYTES:
        raise CodeModeError("JavaScript source exceeds the size limit")
    guest = _guest_path()
    if not guest.exists():
        raise CodeModeError(f"guest host missing: {guest}")

    gateway = ToolGateway(bindings, executor, frozen_catalog=frozen_catalog)
    child = await asyncio.create_subprocess_exec(
        node,
        str(guest),
        stdin=asyncio.subprocess.PIPE,
        stdout=asyncio.subprocess.PIPE,
        stderr=asyncio.subprocess.PIPE,
        env=_spawn_environment(),
        cwd=str(Path(__file__).resolve().parent),
    )
    assert child.stdin is not None and child.stdout is not None and child.stderr is not None

    loop = asyncio.get_running_loop()
    deadline = loop.time() + min(timeout_ms, DEFAULT_TIMEOUT_MS) / 1000

    async def pump() -> dict[str, Any]:
        stdin = child.stdin
        stdout = child.stdout
        if stdin is None or stdout is None:
            raise CodeModeError("code mode child stream is unavailable")
        stdin.write(
            encode_frame(
                ExecuteFrame(
                    source=source,
                    tools=bindings,
                    timeout_ms=timeout_ms,
                    max_output_chars=max_output_chars,
                    run_id=run_id,
                ).to_wire()
            )
        )
        await stdin.drain()
        while True:
            message = await _read_frame(stdout)
            kind = message.get("type")
            if kind == "tool_call":
                try:
                    output = await gateway.dispatch(str(message.get("name")), message.get("args"))
                    reply = {"type": "tool_result", "id": message.get("id"), "ok": True, "output": output}
                except (GatewayError, TypeError, ValueError) as error:
                    reply = {"type": "tool_result", "id": message.get("id"), "ok": False, "error": str(error)}
                stdin.write(encode_frame(reply))
                await stdin.drain()
                continue
            if kind in {"complete", "error"}:
                return message
            raise CodeModeError(f"unexpected guest frame: {kind!r}")

    task = asyncio.create_task(pump())
    try:
        remaining = max(0.001, deadline - loop.time())
        return await asyncio.wait_for(task, timeout=remaining)
    except TimeoutError as error:
        raise CodeModeError("code mode execution timed out") from error
    finally:
        if not task.done():
            task.cancel()
        if child.returncode is None:
            child.kill()
            await child.wait()
        if child.stdin is not None:
            child.stdin.close()


def run_code_mode_sync(
    source: str,
    bindings: tuple[ToolBinding, ...],
    executor: Callable[[str, dict[str, Any]], Awaitable[str]],
    **kwargs: Any,
) -> dict[str, Any]:
    """Synchronous convenience wrapper used by the process-level probe."""
    return asyncio.run(run_code_mode(source, bindings, executor, **kwargs))

