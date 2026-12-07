"""Run-scoped internal CP client for the two harness-history read faces."""

from __future__ import annotations

import os
from collections.abc import Mapping
from typing import Any

import httpx
from loguru import logger

from xihe_agent.adapters.harness_history_tools import (
    CODE_PROTOCOL,
    HarnessHistoryClient,
    HarnessHistoryReadTool,
    HarnessHistorySearchTool,
)
from xihe_agent.interfaces.tool import BaseAgentTool

CODE_TRANSPORT = "HARNESS_HISTORY_TRANSPORT"


class HarnessHistoryClientError(RuntimeError):
    def __init__(self, code: str, detail: str = "") -> None:
        self.code = code
        super().__init__(detail or code)


def _resolve_api_token() -> str | None:
    from xihe_agent.app_state import CP_API_TOKEN

    return CP_API_TOKEN


def _problem(response: httpx.Response) -> tuple[str, str]:
    try:
        body = response.json()
    except Exception:
        return f"HARNESS_HISTORY_HTTP_{response.status_code}", ""
    if not isinstance(body, Mapping):
        return f"HARNESS_HISTORY_HTTP_{response.status_code}", ""
    code = body.get("code")
    detail = body.get("detail")
    return (
        code if isinstance(code, str) and code else f"HARNESS_HISTORY_HTTP_{response.status_code}",
        detail if isinstance(detail, str) else "",
    )


def _request_spec(base_url: str, tool: str, arguments: dict[str, Any]) -> tuple[str, dict[str, Any]]:
    if tool == "harness_history_search":
        params: dict[str, Any] = {"q": arguments.get("query", "")}
        if arguments.get("sourceKind"):
            params["sourceKind"] = arguments["sourceKind"]
        if arguments.get("limit") is not None:
            params["limit"] = arguments["limit"]
        return f"{base_url}/search", params
    if tool == "harness_history_read":
        params = {}
        if arguments.get("includeDsh") is not None:
            params["includeDsh"] = str(arguments["includeDsh"]).lower()
        return f"{base_url}/sessions/{arguments.get('sessionId', '')}", params
    raise HarnessHistoryClientError(CODE_PROTOCOL, f"unknown harness history face: {tool}")


def _validate_body(tool: str, body: Any) -> dict[str, Any]:
    if not isinstance(body, dict):
        raise HarnessHistoryClientError(CODE_PROTOCOL, "CP returned a non-object harness history response")
    if tool == "harness_history_search":
        if body.get("contextEligible") is not False or not isinstance(body.get("hits"), list):
            raise HarnessHistoryClientError(CODE_PROTOCOL, "search response is not metadata-only")
        return body
    if body.get("contextEligible") is not True or body.get("isInjected") is not True:
        raise HarnessHistoryClientError(CODE_PROTOCOL, "read response is not explicitly injected")
    if not isinstance(body.get("detail"), dict):
        raise HarnessHistoryClientError(CODE_PROTOCOL, "read response has no detail object")
    return {**body, "untrusted": True}


async def _request(base_url: str, headers: dict[str, str], tool: str, arguments: dict[str, Any]) -> dict[str, Any]:
    url, params = _request_spec(base_url, tool, arguments)
    try:
        async with httpx.AsyncClient(trust_env=False, timeout=30) as http:
            response = await http.get(url, headers=headers, params=params)
    except httpx.HTTPError as error:
        raise HarnessHistoryClientError(CODE_TRANSPORT, type(error).__name__) from None
    if response.status_code != 200:
        code, detail = _problem(response)
        raise HarnessHistoryClientError(code, detail)
    return _validate_body(tool, response.json())


def build_harness_history_client(
    context: Any,
    *,
    environ: Mapping[str, str] | None = None,
    api_token: str | None = None,
) -> HarnessHistoryClient | None:
    env = os.environ if environ is None else environ
    base = (env.get("XIHE_CP_URL") or "").strip().rstrip("/")
    if not base:
        return None
    metadata = getattr(context, "metadata", None)
    if not isinstance(metadata, Mapping):
        return None
    raw_run = metadata.get("runId")
    if not raw_run:
        return None
    run_id = str(raw_run)
    if api_token is None:
        api_token = _resolve_api_token()
    if not api_token:
        return None
    logger.info(
        "[LIFECYCLE] service=agent event=harness_history_client_wired cpOrigin={} runId={}",
        base,
        run_id,
    )

    async def client(tool: str, arguments: dict[str, Any]) -> dict[str, Any]:
        base_url = f"{base}/internal/v1/harness/runs/{run_id}/history"
        return await _request(
            base_url,
            {"Authorization": f"Bearer {api_token}"},
            tool,
            arguments,
        )

    return client


def harness_history_tool_faces() -> list[BaseAgentTool]:
    return [HarnessHistorySearchTool(), HarnessHistoryReadTool()]
