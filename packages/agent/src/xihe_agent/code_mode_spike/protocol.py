"""Framing and bounds for the Phase 2 code-mode spike.

The wire is a 4-byte big-endian length prefix followed by a JSON message.
Frames are values only: the guest sends a tool call, the parent sends a result.
No host object or host function is ever handed to QuickJS.
"""

from __future__ import annotations

import json
from dataclasses import dataclass, field
from typing import Any

MAX_FRAME_BYTES = 16 * 1024 * 1024
MAX_CONTROL_FRAME_BYTES = 1 * 1024 * 1024
MAX_SOURCE_BYTES = 128 * 1024
MAX_OUTPUT_CHARS = 100_000
DEFAULT_TIMEOUT_MS = 30_000
MEMORY_LIMIT_BYTES = 64 * 1024 * 1024
STACK_LIMIT_BYTES = 1 * 1024 * 1024


@dataclass(frozen=True)
class ToolBinding:
    """The only tool facts a child may see.

    `parameters_json_schema` is sent as data so the guest can inspect it. A
    matching schema is not authorization; the parent gateway checks the frozen
    binding table before dispatching anything.
    """

    name: str
    js_name: str
    description: str = ""
    signature: str = ""
    parameters_json_schema: dict[str, Any] = field(default_factory=dict)
    deferred: bool = False
    namespace: str = "core"
    fingerprint: str = ""
    risk: str = "high"

    def to_wire(self) -> dict[str, Any]:
        return {
            "name": self.name,
            "jsName": self.js_name,
            "description": self.description,
            "signature": self.signature,
            "parametersJsonSchema": self.parameters_json_schema,
            "deferred": self.deferred,
            "namespace": self.namespace,
            "schemaFingerprint": self.fingerprint,
            "risk": self.risk,
        }


@dataclass(frozen=True)
class ExecuteFrame:
    source: str
    tools: tuple[ToolBinding, ...]
    timeout_ms: int = DEFAULT_TIMEOUT_MS
    max_output_chars: int = MAX_OUTPUT_CHARS
    run_id: str = ""

    def to_wire(self) -> dict[str, Any]:
        return {
            "type": "execute",
            "source": self.source,
            "tools": [item.to_wire() for item in self.tools],
            "timeoutMs": self.timeout_ms,
            "maxOutputChars": self.max_output_chars,
            "runId": self.run_id,
        }


@dataclass(frozen=True)
class ToolResultFrame:
    call_id: str
    ok: bool
    output: str = ""
    error: str = ""

    def to_wire(self) -> dict[str, Any]:
        message: dict[str, Any] = {"type": "tool_result", "id": self.call_id, "ok": self.ok}
        if self.ok:
            message["output"] = self.output
        else:
            message["error"] = self.error
        return message


def encode_frame(message: dict[str, Any]) -> bytes:
    body = json.dumps(message, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    if len(body) > MAX_FRAME_BYTES:
        raise ValueError("code mode frame exceeds the size limit")
    if message.get("type") not in {"execute"} and len(body) > MAX_CONTROL_FRAME_BYTES:
        raise ValueError("code mode control frame exceeds the size limit")
    return len(body).to_bytes(4, "big") + body


def decode_frame(body: bytes) -> dict[str, Any]:
    if len(body) > MAX_FRAME_BYTES:
        raise ValueError("code mode frame exceeds the size limit")
    value = json.loads(body.decode("utf-8"))
    if not isinstance(value, dict) or not isinstance(value.get("type"), str):
        raise ValueError("code mode frame is not an object with a type")
    return value


def decode_framed(body: bytes) -> dict[str, Any]:
    """Decode the 4-byte length prefix used on the child wire."""
    if len(body) < 4:
        raise ValueError("code mode frame is missing its length prefix")
    length = int.from_bytes(body[:4], "big")
    if length != len(body) - 4:
        raise ValueError("code mode frame length prefix does not match its body")
    return decode_frame(body[4:])

