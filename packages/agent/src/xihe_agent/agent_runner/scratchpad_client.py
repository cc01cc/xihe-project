"""Run-scoped CP logical-MCP client for Scratchpad tools."""

from __future__ import annotations

import asyncio
import os
from collections.abc import Mapping
from typing import Any

from loguru import logger

from xihe_agent.adapters.mcp_client import MCPClientManager, _context_headers, _resolve_tool_wait
from xihe_agent.adapters.scratchpad_tools import (
    ScratchpadAppendTool,
    ScratchpadClearTool,
    ScratchpadClient,
    ScratchpadCreateTool,
    ScratchpadImportTool,
    ScratchpadOverviewTool,
    ScratchpadReadTool,
    ScratchpadReplaceRangeTool,
)
from xihe_agent.interfaces.tool import BaseAgentTool

SCRATCHPAD_TOOLS = frozenset({
    "scratchpad_create",
    "scratchpad_append",
    "scratchpad_import",
    "scratchpad_replace_range",
    "scratchpad_clear",
    "scratchpad_read",
    "scratchpad_overview",
})
MCP_PATH = "/api/v1/mcp"


class ScratchpadMcpError(RuntimeError):
    def __init__(self, code: str, detail: str = "") -> None:
        self.code = code
        super().__init__(detail or code)


def _api_token() -> str:
    from xihe_agent.app_state import CP_API_TOKEN

    return CP_API_TOKEN


def _raise_scratchpad_error(result: Any) -> None:
    if not getattr(result, "is_error", False):
        return
    structured = getattr(result, "structured_content", None)
    code = structured.get("code") if isinstance(structured, Mapping) else None
    raise ScratchpadMcpError(code if isinstance(code, str) and code else "SCRATCHPAD_MCP_ERROR")


def _validate_scratchpad_response(tool: str, response: dict[str, Any]) -> None:
    if tool == "scratchpad_overview":
        if not isinstance(response.get("notebooks"), list):
            raise ScratchpadMcpError("SCRATCHPAD_PROTOCOL")
    elif not isinstance(response.get("revision"), int) or isinstance(response.get("revision"), bool):
        raise ScratchpadMcpError("SCRATCHPAD_PROTOCOL")
    if tool == "scratchpad_read" and not isinstance(response.get("text"), str):
        raise ScratchpadMcpError("SCRATCHPAD_PROTOCOL")


def build_scratchpad_client(
    context: Any,
    *,
    environ: Mapping[str, str] | None = None,
    api_token: str | None = None,
) -> ScratchpadClient | None:
    env = os.environ if environ is None else environ
    base_url = (env.get("XIHE_CP_URL") or "").strip().rstrip("/")
    if not base_url:
        return None
    if api_token is None:
        api_token = _api_token()
    workspace_id = str(context.metadata.get("workspaceId") or "")
    manager = MCPClientManager(
        cp_url=base_url + MCP_PATH,
        server_name="cp",
        workspace_id=workspace_id,
        api_token=api_token,
    )

    async def client(tool: str, arguments: dict[str, Any]) -> dict[str, Any]:
        if tool not in SCRATCHPAD_TOOLS:
            raise ScratchpadMcpError("SCRATCHPAD_TOOL_UNKNOWN")
        payload = dict(arguments)
        headers = _context_headers(context, tool, payload)
        wait = _resolve_tool_wait(tool, context)
        logger.info(
            "[LIFECYCLE] service=agent event=scratchpad_mcp_call tool={} toolCallId={} waitS={} source={}",
            tool,
            wait.tool_call_id or "-",
            wait.seconds,
            wait.source,
        )
        result = await asyncio.wait_for(manager.call_tool(tool, payload, headers), timeout=wait.seconds)
        _raise_scratchpad_error(result)
        structured = getattr(result, "structured_content", None)
        if not isinstance(structured, Mapping):
            raise ScratchpadMcpError("SCRATCHPAD_PROTOCOL")
        response = dict(structured)
        _validate_scratchpad_response(tool, response)
        return {"status": "ok", **response}

    return client


def scratchpad_tool_faces() -> list[BaseAgentTool]:
    return [
        ScratchpadCreateTool(),
        ScratchpadAppendTool(),
        ScratchpadImportTool(),
        ScratchpadReplaceRangeTool(),
        ScratchpadClearTool(),
        ScratchpadReadTool(),
        ScratchpadOverviewTool(),
    ]
