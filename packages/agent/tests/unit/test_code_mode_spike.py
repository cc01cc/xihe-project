"""Phase 2 spike: QuickJS execution surface behind a parent-owned gateway."""

from __future__ import annotations

from pathlib import Path
from typing import Any

import pytest

from xihe_agent.code_mode_spike.gateway import GatewayError
from xihe_agent.code_mode_spike.host import CodeModeError, run_code_mode
from xihe_agent.code_mode_spike.protocol import ToolBinding, decode_framed, encode_frame

ECHO = ToolBinding(
    name="echo",
    js_name="echo",
    description="Return the supplied text.",
    signature="echo(text: string): string",
    parameters_json_schema={
        "type": "object",
        "properties": {"text": {"type": "string"}},
        "required": ["text"],
        "additionalProperties": False,
    },
)


async def _echo(_name: str, arguments: dict[str, Any]) -> str:
    return str(arguments.get("text", ""))


def test_frame_roundtrip_and_bounds() -> None:
    payload = {"type": "tool_result", "id": "1", "ok": True, "output": "hello"}
    assert decode_framed(encode_frame(payload)) == payload
    with pytest.raises(ValueError):
        encode_frame({"type": "tool_result", "id": "1", "ok": True, "output": "x" * (1024 * 1024 + 1)})


@pytest.mark.asyncio
async def test_all_tools_and_one_nested_echo_call() -> None:
    result = await run_code_mode(
        "const seen = ALL_TOOLS.map(t => t.name);\n"
        "const value = await tools.echo({ text: 'hello' });\n"
        "text(JSON.stringify({ seen, value }));",
        (ECHO,),
        _echo,
    )
    assert result["type"] == "complete"
    assert result["output"] == '{"seen":["echo"],"value":"hello"}'


@pytest.mark.asyncio
async def test_guest_has_no_process_or_console() -> None:
    result = await run_code_mode(
        "text(JSON.stringify({ process: typeof process, console: typeof console, "
        "require: typeof require, fetch: typeof fetch }));",
        (ECHO,),
        _echo,
    )
    assert result["type"] == "complete"
    assert result["output"] == '{"process":"undefined","console":"undefined","require":"undefined","fetch":"undefined"}'


@pytest.mark.asyncio
async def test_import_is_not_available() -> None:
    result = await run_code_mode(
        "try { await import('node:fs'); text('imported'); } "
        "catch (error) { text('blocked:' + error.name); }",
        (ECHO,),
        _echo,
    )
    assert result["type"] == "complete"
    assert "blocked" in result["output"] or "not available" in result["output"].lower()


@pytest.mark.asyncio
async def test_unknown_tool_is_rejected_before_dispatch() -> None:
    result = await run_code_mode(
        "await tools.echo({ text: 'hello' });",
        (),
        _echo,
    )
    assert result["type"] == "error"
    assert "Unknown or unavailable" in result["error"]


@pytest.mark.asyncio
async def test_tool_errors_are_explicit() -> None:
    async def failing(_name: str, _arguments: dict[str, Any]) -> str:
        raise GatewayError("denied by policy")

    result = await run_code_mode("await tools.echo({ text: 'hello' });", (ECHO,), failing)
    assert result["type"] == "error"
    assert "denied by policy" in result["error"]


@pytest.mark.asyncio
async def test_source_limit_is_enforced_before_spawn() -> None:
    with pytest.raises(CodeModeError):
        await run_code_mode("x" * (128 * 1024 + 1), (ECHO,), _echo)


@pytest.mark.asyncio
async def test_timeout_kills_the_child_and_does_not_touch_stream_reader_close(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    guest = tmp_path / "loop_guest.mjs"
    guest.write_text(
        "process.stdin.once('data', () => { while (true) {} });",
        encoding="utf-8",
    )
    monkeypatch.setenv("XIHE_CODE_MODE_SPIKE_GUEST", str(guest))
    with pytest.raises(CodeModeError, match="timed out"):
        await run_code_mode(
            "text('never reached');",
            (ECHO,),
            _echo,
            timeout_ms=50,
        )

