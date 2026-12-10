"""task-2235: report tool bridge search/call facts into the CP operation record.

The bridge still executes through the ordinary MCP tool path; this reporter only adds the
search/load/refuse facts the session audit view otherwise cannot see. It is deliberately
best-effort: an audit-hop failure is logged, never allowed to break the tool call.

Only bounded summaries cross the hop: the query is hashed client-side and only its length
travels, never the text; schemas, arguments and credentials never travel at all.
"""

from __future__ import annotations

import hashlib
from collections.abc import Mapping
from typing import Any

import httpx
from loguru import logger

from xihe_agent.mcp_shards import resolve_cp_url
from xihe_agent.run_lease import RunLeaseError, lease_headers, require_context_lease

TOOL_AUDIT_PATH = "/internal/v1/agent/tool-audit"


def query_digest(query: str) -> str:
    """Stable, non-reversible query summary; the audit row must never carry the text."""
    return hashlib.sha256(query.encode("utf-8")).hexdigest()[:32]


def _run_identity(context: Any) -> tuple[str, str] | None:
    metadata = getattr(context, "metadata", None)
    if not isinstance(metadata, Mapping):
        return None
    run_id = metadata.get("runId")
    session_id = metadata.get("sessionId")
    if not run_id or not session_id:
        return None
    return str(run_id), str(session_id)


async def report(
    context: Any,
    *,
    event: str,
    result: str,
    tool_name: str | None = None,
    namespace: str | None = None,
    risk: str | None = None,
    schema_fingerprint: str | None = None,
    query_hash: str | None = None,
    query_length: int | None = None,
    match_count: int | None = None,
    candidate_count: int | None = None,
    reason: str | None = None,
) -> None:
    """Best-effort CP report. A missing run or token is a gray, silent no-op."""
    identity = _run_identity(context)
    if identity is None:
        return
    run_id, session_id = identity
    try:
        lease = require_context_lease(context, run_id=run_id, session_id=session_id)
    except RunLeaseError as exc:
        logger.warning(
            "[LIFECYCLE] service=agent event=tool_audit_unwired runId={} reason={}",
            run_id,
            exc.code,
        )
        return
    payload = {
        "event": event,
        "result": result,
        "toolName": tool_name,
        "namespace": namespace,
        "risk": risk,
        "schemaFingerprint": schema_fingerprint,
        "queryHash": query_hash,
        "queryLength": query_length,
        "matchCount": match_count,
        "candidateCount": candidate_count,
        "reason": reason,
    }
    url = resolve_cp_url().rstrip("/") + TOOL_AUDIT_PATH
    try:
        async with httpx.AsyncClient(trust_env=False, timeout=5) as http:
            resp = await http.post(
                url,
                headers={
                    **lease_headers(lease),
                    "X-Chat-Run-Id": run_id,
                    "X-Session-Id": session_id,
                },
                json={key: value for key, value in payload.items() if value is not None},
            )
        if resp.status_code != 200:
            logger.warning(
                "[LIFECYCLE] service=agent event=tool_audit_rejected runId={} status={} event={}",
                run_id,
                resp.status_code,
                event,
            )
    except Exception as exc:  # audit must never break the tool path
        logger.warning(
            "[LIFECYCLE] service=agent event=tool_audit_unavailable runId={} errorType={} event={}",
            run_id,
            type(exc).__name__,
            event,
        )
