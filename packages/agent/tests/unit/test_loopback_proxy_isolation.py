"""task-1993 / D-2004: Agent-to-CP dispatch is isolated from host proxy settings."""

from __future__ import annotations

import asyncio
import json
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager
from typing import Any

import pytest
from run_lease_support import make_run_lease

from xihe_agent.llm.api_request import ApiRequestError, chat_type
from xihe_agent.llm.api_sender import ApiSender, CpDispatch

API_TYPE = chat_type("openai-chat-completions", 1)
BODY = {
    "model": "fixture",
    "messages": [{"role": "user", "content": "hello"}],
    "stream": False,
}
CP_RESPONSE = json.dumps(
    {
        "choices": [{"message": {"role": "assistant", "content": "answer"}, "finish_reason": "stop"}],
        "usage": {"prompt_tokens": 1, "completion_tokens": 1},
    },
    separators=(",", ":"),
).encode()


def grant(base_url: str) -> dict[str, Any]:
    return {
        "apiTypeId": API_TYPE.id,
        "apiTypeVersion": API_TYPE.version,
        "operation": "chat",
        "baseUrl": base_url,
        "apiKey": "fixture-only",
        "toolsSupported": True,
        "visionSupported": True,
    }


@asynccontextmanager
async def cp_dispatch_recorder() -> AsyncIterator[tuple[str, list[str]]]:
    requests: list[str] = []
    handlers: set[asyncio.Task[Any]] = set()

    async def handle(reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        task = asyncio.current_task()
        assert task is not None
        handlers.add(task)
        try:
            raw = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), 3)
            lines = raw.decode().split("\r\n")
            requests.append(lines[0])
            headers = dict(line.lower().split(": ", 1) for line in lines[1:] if ": " in line)
            await asyncio.wait_for(reader.readexactly(int(headers["content-length"])), 3)
            writer.write(
                b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "
                + str(len(CP_RESPONSE)).encode()
                + b"\r\nConnection: close\r\n\r\n"
                + CP_RESPONSE
            )
            await writer.drain()
        finally:
            writer.close()
            await writer.wait_closed()
            handlers.discard(task)

    server = await asyncio.start_server(handle, "127.0.0.1", 0)
    try:
        port = server.sockets[0].getsockname()[1]
        yield f"http://127.0.0.1:{port}", requests
    finally:
        server.close()
        await server.wait_closed()
        for task in list(handlers):
            task.cancel()
        if handlers:
            await asyncio.gather(*list(handlers), return_exceptions=True)


@asynccontextmanager
async def connection_trap() -> AsyncIterator[tuple[str, list[str]]]:
    """Any connection here means an internal or provider hop escaped its owner."""
    hits: list[str] = []
    handlers: set[asyncio.Task[Any]] = set()

    async def handle(reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        task = asyncio.current_task()
        assert task is not None
        handlers.add(task)
        try:
            raw = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), 3)
            hits.append(raw.decode(errors="replace").split("\r\n")[0])
            writer.write(b"HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
            await writer.drain()
        finally:
            writer.close()
            await writer.wait_closed()
            handlers.discard(task)

    server = await asyncio.start_server(handle, "127.0.0.1", 0)
    try:
        port = server.sockets[0].getsockname()[1]
        yield f"http://127.0.0.1:{port}", hits
    finally:
        server.close()
        await server.wait_closed()
        for task in list(handlers):
            task.cancel()
        if handlers:
            await asyncio.gather(*list(handlers), return_exceptions=True)


def install_hostile_proxy_env(monkeypatch: pytest.MonkeyPatch, proxy_url: str) -> None:
    for name in ("NO_PROXY", "no_proxy"):
        monkeypatch.delenv(name, raising=False)
    for name in ("HTTP_PROXY", "http_proxy", "HTTPS_PROXY", "https_proxy", "ALL_PROXY", "all_proxy"):
        monkeypatch.setenv(name, proxy_url)


async def test_hostile_env_proxy_cannot_intercept_cp_dispatch(monkeypatch: pytest.MonkeyPatch) -> None:
    async with cp_dispatch_recorder() as (cp_url, requests), connection_trap() as (proxy_url, proxy_hits):
        install_hostile_proxy_env(monkeypatch, proxy_url)
        sender = ApiSender(
            API_TYPE,
            grant("http://127.0.0.1:1/provider"),
            "request-proxy-isolation",
            3,
            dispatch=CpDispatch(
                cp_url=cp_url,
                run_lease=make_run_lease(
                    run_id="fixture-run-id",
                    session_id="fixture-session",
                    workspace_id=None,
                ),
                run_id="fixture-run-id",
            ),
        )
        parts = [part async for part in sender.stream(BODY)]

    assert parts[-1][2].text == "answer"
    assert requests == ["POST /internal/v1/llm/dispatch HTTP/1.1"]
    assert proxy_hits == []


@pytest.mark.parametrize(
    "provider_base",
    [
        "http://localhost:1/v1",
        "http://127.0.0.1:1/v1",
        "http://[::1]:1/v1",
        "http://10.0.0.1/v1",
        "http://172.16.0.1/v1",
        "http://192.168.0.1/v1",
    ],
)
async def test_provider_endpoint_without_cp_dispatch_fails_before_connect(provider_base: str) -> None:
    sender = ApiSender(API_TYPE, grant(provider_base), "request-no-dispatch", 1)
    with pytest.raises(ApiRequestError, match="CP_DISPATCH_REQUIRED"):
        _ = [part async for part in sender.stream(BODY)]
