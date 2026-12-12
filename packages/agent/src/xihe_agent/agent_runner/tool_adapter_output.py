"""Checkpoint-safe output projection for `LCToolAdapter._arun`.

The adapter only lets a versioned, allowlisted projection cross a Run boundary; the
projection itself is pure (it reads the tool name, the raw content and the reviewed
schema), so it lives here instead of inside the adapter method. Both returned values
stay ``None`` when the output must be withheld — the caller then emits the existing
"validation failed" placeholder rather than inventing a shape.
"""

from __future__ import annotations

import json
from typing import Any

from xihe_agent.agent_runner.spawn_join import SPAWN_AGENT_CHECKPOINT_SAFE_SCHEMA, SPAWN_TOOL_CALL_ID_KEY
from xihe_agent.interfaces.tool import CheckpointSafeToolSchema, checkpoint_safe_output_for_tool, strict_json_loads


def project_checkpoint_safe_output(
    *,
    name: str,
    call_id: str,
    content: str,
    safe_schema: CheckpointSafeToolSchema | None,
    diagnostics: dict[str, Any] | None,
    pre_message: str,
) -> tuple[Any, str | None]:
    """Return ``(safe_output, safe_output_content)`` for a checkpoint-safe tool call.

    Skipped (``None``, ``None``) for a tool without a reviewed schema, and for a result
    that already carries diagnostics or a tier-1 hint: those keep the existing preview
    path. Either outcome is a valid "no safe projection" answer for the caller.
    """
    safe_output: Any = None
    safe_output_content: str | None = None
    if safe_schema is None or diagnostics is not None or pre_message:
        return safe_output, safe_output_content
    try:
        normalized_output, normalized_content = checkpoint_safe_output_for_tool(name, content)
        if normalized_content is not None:
            safe_output = normalized_output
            safe_output_content = normalized_content
        else:
            safe_source = content
            if safe_schema is SPAWN_AGENT_CHECKPOINT_SAFE_SCHEMA:
                # The CP ack carries the child ids but not the MCP invocation key.
                # Pin it inside the checkpointed document so a later child result
                # can locate this exact ToolMessage.
                ack = strict_json_loads(content)
                if isinstance(ack, dict):
                    ack = {**ack, SPAWN_TOOL_CALL_ID_KEY: call_id}
                    safe_source = json.dumps(ack, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
            safe_output = safe_schema.project_output(strict_json_loads(safe_source))
            safe_output_content = json.dumps(
                safe_output,
                ensure_ascii=False,
                sort_keys=True,
                separators=(",", ":"),
            )
    except (TypeError, ValueError):
        # Never let malformed or duplicate-key JSON reach the model or durable
        # ToolMessage. The generic result also ensures a failed schema check
        # cannot echo the original content.
        safe_output = None
        safe_output_content = None
    return safe_output, safe_output_content
