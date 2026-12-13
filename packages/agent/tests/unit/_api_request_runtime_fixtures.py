"""Shared loopback recorder and request-body helpers for api_request_runtime tests."""

import asyncio
import base64
import json
from contextlib import asynccontextmanager

from xihe_agent.llm.api_request import chat_type

TYPES = ["openai-chat-completions", "anthropic-messages", "openai-responses"]


def body(type_id, stream=True):
    key = chat_type(type_id, 1).input_field
    value = {
        "model": "${xh.model}",
        key: ["${xh.conversation_history}", {"role": "user", "content": "${xh.user_input}"}],
        "tools": ["${xh.tools}"],
        "stream": stream,
    }
    if type_id == "anthropic-messages":
        value["max_tokens"] = 64
    return value


VALUES = {
    "model": "fixture",
    "user_input": 'quote " slash \\ newline\n${xh.model}',
    "agent_instructions": "",
    "conversation_history": [],
    "tools": [],
}


def grant(type_id, base):
    return {
        "apiTypeId": type_id,
        "apiTypeVersion": 1,
        "operation": "chat",
        "apiKey": "fixture-only",
        "baseUrl": base,
        "toolsSupported": True,
        "visionSupported": True,
    }


@asynccontextmanager
async def recorder(payload, *, status=200, stream=False, disconnect=False, hold=None):
    captures = []
    handlers = set()

    async def handle(reader, writer):
        task = asyncio.current_task()
        handlers.add(task)
        try:
            raw = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), 3)
            lines = raw.decode().split("\r\n")
            headers = dict(line.lower().split(": ", 1) for line in lines[1:] if ": " in line)
            data = await asyncio.wait_for(reader.readexactly(int(headers["content-length"])), 3)
            body = json.loads(data)
            if isinstance(body, dict) and "bodyBase64" in body:
                provider_body = json.loads(base64.b64decode(body["bodyBase64"]))
                api_type = chat_type(str(body["apiTypeId"]), int(body["apiTypeVersion"]))
                captures.append((f"POST /v1{api_type.path} HTTP/1.1", headers, provider_body))
            else:
                captures.append((lines[0], headers, body))
            if hold is not None:
                hold.set()
                await reader.read()
                return
            if disconnect:
                return
            outgoing = payload(len(captures)) if callable(payload) else payload
            content = outgoing.encode() if isinstance(outgoing, str) else json.dumps(outgoing).encode()
            mime = "text/event-stream" if stream else "application/json"
            writer.write(
                (
                    f"HTTP/1.1 {status} fixture\r\nContent-Type: {mime}\r\n"
                    f"Content-Length: {len(content)}\r\nConnection: close\r\n\r\n"
                ).encode()
                + content
            )
            await writer.drain()
        finally:
            writer.close()
            await writer.wait_closed()
            handlers.discard(task)

    server = await asyncio.start_server(handle, "127.0.0.1", 0)
    try:
        yield f"http://127.0.0.1:{server.sockets[0].getsockname()[1]}/v1", captures
    finally:
        server.close()
        await server.wait_closed()
        for task in list(handlers):
            task.cancel()
        if handlers:
            await asyncio.gather(*list(handlers), return_exceptions=True)


@asynccontextmanager
async def cp_recorder(payload, *, status=200, stream=True):
    """Fake CP dispatch endpoint.

    The chat route posts ``{runId, apiTypeId, apiTypeVersion, connectionRevision,
    bodyBase64}`` to CP and never touches a provider. This stands in for CP: it
    accepts only that envelope, records the credential-bearing headers it saw, and
    replays the provider bytes decoded from ``bodyBase64``. ``captures`` keeps the
    provider-shaped ``(request_line, headers, body)`` tuple so the existing
    assertions about the model body still describe what the provider would receive.
    """
    captures = []
    envelopes = []
    seen_headers = []
    forwarded = []

    async def handle(reader, writer):
        raw = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), 3)
        lines = raw.decode().split("\r\n")
        headers = {}
        for line in lines[1:]:
            name, sep, value = line.partition(": ")
            if sep:
                # Only the name is case-insensitive; the value (e.g. "Bearer …") is not.
                headers[name.lower()] = value
        length = headers.get("content-length")
        data = (
            await asyncio.wait_for(reader.readexactly(int(length)), 3)
            if length
            else await asyncio.wait_for(reader.read(), 3)
        )
        envelope = json.loads(data)
        body_bytes = base64.b64decode(envelope["bodyBase64"])
        api_type = chat_type(str(envelope["apiTypeId"]), int(envelope["apiTypeVersion"]))
        captures.append((f"POST /v1{api_type.path} HTTP/1.1", headers, json.loads(body_bytes)))
        envelopes.append(envelope)
        seen_headers.append(headers)
        forwarded.append(body_bytes)
        outgoing = payload(len(captures)) if callable(payload) else payload
        content = outgoing.encode() if isinstance(outgoing, str) else json.dumps(outgoing).encode()
        mime = "text/event-stream" if stream else "application/json"
        writer.write(
            (
                f"HTTP/1.1 {status} fixture\r\nContent-Type: {mime}\r\n"
                f"Content-Length: {len(content)}\r\nConnection: close\r\n\r\n"
            ).encode()
            + content
        )
        await writer.drain()
        writer.close()
        await writer.wait_closed()

    server = await asyncio.start_server(handle, "127.0.0.1", 0)
    try:
        yield f"http://127.0.0.1:{server.sockets[0].getsockname()[1]}", captures, envelopes, seen_headers, forwarded
    finally:
        server.close()
        await server.wait_closed()


def response(type_id, tool=False):
    if type_id == TYPES[0]:
        message = {"role": "assistant", "content": "answer"}
        if tool:
            message["tool_calls"] = [
                {"id": "c1", "type": "function", "function": {"name": "read_file", "arguments": "{}"}}
            ]
        return {
            "choices": [{"message": message, "finish_reason": "tool_calls" if tool else "stop"}],
            "usage": {"prompt_tokens": 3, "completion_tokens": 2},
        }
    if type_id == TYPES[1]:
        blocks = [
            {"type": "thinking", "thinking": "reason", "signature": "signature"},
            {"type": "text", "text": "answer"},
        ]
        if tool:
            blocks.append({"type": "tool_use", "id": "c1", "name": "read_file", "input": {}})
        return {
            "role": "assistant",
            "content": blocks,
            "stop_reason": "tool_use" if tool else "end_turn",
            "usage": {"input_tokens": 3, "output_tokens": 2},
        }
    output = [
        {"type": "reasoning", "id": "r1", "summary": [], "encrypted_content": "preserve"},
        {"type": "message", "role": "assistant", "content": [{"type": "output_text", "text": "answer"}]},
    ]
    if tool:
        output.append({"type": "function_call", "call_id": "c1", "id": "fc1", "name": "read_file", "arguments": "{}"})
    return {"status": "completed", "output": output, "usage": {"input_tokens": 3, "output_tokens": 2}}


def event(kind, value):
    return f"event: {kind}\ndata: {json.dumps({'type': kind, **value})}\n\n"


def sse(type_id):
    if type_id == TYPES[0]:
        return (
            'data: {"choices":[{"index":0,"delta":{"role":"assistant","content":"answer",'
            '"tool_calls":[{"index":0,"id":"c1","function":{"name":"read_file","arguments":"{}"}}]},'
            '"finish_reason":"tool_calls"}]}\n\ndata: [DONE]\n\n'
        )
    if type_id == TYPES[1]:
        return (
            event("message_start", {"message": {"usage": {"input_tokens": 3}}})
            + event(
                "content_block_start",
                {"index": 0, "content_block": {"type": "thinking", "thinking": "", "signature": ""}},
            )
            + event("content_block_delta", {"index": 0, "delta": {"type": "thinking_delta", "thinking": "reason"}})
            + event("content_block_delta", {"index": 0, "delta": {"type": "signature_delta", "signature": "signature"}})
            + event("content_block_stop", {"index": 0})
            + event("content_block_start", {"index": 1, "content_block": {"type": "text", "text": ""}})
            + event("content_block_delta", {"index": 1, "delta": {"type": "text_delta", "text": "answer"}})
            + event("content_block_stop", {"index": 1})
            + event(
                "content_block_start",
                {"index": 2, "content_block": {"type": "tool_use", "id": "c1", "name": "read_file", "input": {}}},
            )
            + event("content_block_delta", {"index": 2, "delta": {"type": "input_json_delta", "partial_json": "{}"}})
            + event("content_block_stop", {"index": 2})
            + event("message_delta", {"delta": {"stop_reason": "tool_use"}, "usage": {"output_tokens": 2}})
            + event("message_stop", {})
        )
    return event("response.output_text.delta", {"delta": "answer"}) + event(
        "response.completed", {"response": response(type_id, True)}
    )


def snapshot_request(type_id):
    template_id = "11111111-1111-4111-8111-111111111111"
    return {
        "content": "hello",
        "sessionId": "session-fixture",
        "runId": "run-fixture",
        "provider": "fixture-provider",
        "model": "fixture",
        "providerConnectionId": "connection-fixture",
        "connectionRevision": 2,
        "credentialLease": "fixture-only",
        "toolMode": "none",
        # Instructions are CP-owned; the Agent has no fallback.
        "instructions": "Use the CP-selected instructions only.",
        "runConfig": {"values": {}, "digest": "digest-fixture", "boundsRevision": "bounds-fixture"},
        "contextTemplateSnapshot": {
            "layer": "instance",
            "templateId": template_id,
            "version": 1,
            "providerConnectionId": "connection-fixture",
            "connectionRevision": 2,
            "apiTypeId": type_id,
            "apiTypeVersion": 1,
            "connectionKey": "default",
            "connectionScope": "USER",
            "template": {
                "id": template_id,
                "version": 1,
                "name": "fixture",
                "apiTypeId": type_id,
                "apiTypeVersion": 1,
                "bodySource": json.dumps(body(type_id)),
                "status": "published",
            },
        },
    }
