"""Contract check binding Python Agent SSE payloads to spec/protocol/event-stream.schema.json."""

from __future__ import annotations

import json
from pathlib import Path

from xihe_agent.interfaces.sse_events import SSE_EVENT_MODELS, TokenPayload, ToolCallPayload, ToolResultPayload


def test_sse_schema_covers_core_agent_events() -> None:
    repo_root = Path(__file__).resolve().parents[3]
    schema = json.loads((repo_root / "spec" / "protocol" / "event-stream.schema.json").read_text(encoding="utf-8"))
    defs = schema["$defs"]
    assert set(defs.keys()) == set(SSE_EVENT_MODELS.keys())

    TokenPayload.model_validate({"type": "token", "content": "hi", "hint": "text", "run_id": "r1"})
    ToolCallPayload.model_validate({"type": "tool_call", "tool": "read_file", "toolCallId": "tc1", "arguments": {}})
    ToolResultPayload.model_validate(
        {"type": "tool_result", "tool": "read_file", "toolCallId": "tc1", "result": "ok", "status": "completed"}
    )
