"""Cancel / summarize / MCP / health / tools routes.

Moved verbatim from `main.py` (PLAN-0473 T2.2); status codes, payloads, and
log lines unchanged.
"""

from typing import Any
from uuid import uuid4

from fastapi import APIRouter, Depends, Query, Request
from fastapi.responses import JSONResponse
from loguru import logger

from xihe_agent import app_state, config_state
from xihe_agent.api.shared import problem_details, verify_api_token, verify_health_access
from xihe_agent.app_state import (
    CP_URL,
    _classify_llm_exception,
    approval_tool,
    config_client,
    get_llm_initialization_status,
    run_cancel_registry,
    user_question_tool,
)
from xihe_agent.config_snapshot import RunConfigSnapshot, run_payload_snapshot
from xihe_agent.llm.api_request import chat_type
from xihe_agent.llm.api_sender import CpDispatch
from xihe_agent.llm.base import LLMConfig, parse_model_params
from xihe_agent.llm.summarize import summarize_with_llm
from xihe_agent.run_lease import RunLeaseError, read_dispatch_lease
from xihe_agent.service_token import resolve_service_token
from xihe_agent.version import agent_version, build_commit

router = APIRouter()


def _summarize_run_config(
    data: dict[str, Any], workspace_id: str | None, user_id: str | None
) -> tuple[RunConfigSnapshot | None, str | None]:
    """task-2093: summarize consumes only the CP-frozen runConfig.

    The Agent must not resolve a live (workspace,user) snapshot on this hop:
    a missing or structurally damaged document fails closed before the provider
    lease is redeemed. Manual compaction keeps its CP-side live path and sends
    a self-contained document with ``digest=manual``.
    """
    raw = data.get("runConfig")
    if not isinstance(raw, dict):
        return None, "missing"
    values = raw.get("values")
    if not isinstance(values, dict):
        return None, "invalid"
    for domain, domain_values in values.items():
        if not isinstance(domain, str) or not isinstance(domain_values, dict):
            return None, "invalid"
        for key, value in domain_values.items():
            if not isinstance(key, str) or not isinstance(value, str):
                return None, "invalid"
    if not str(raw.get("digest") or "").strip():
        return None, "invalid"
    if not str(raw.get("boundsRevision") or "").strip():
        return None, "invalid"
    snapshot = run_payload_snapshot(raw, workspace_id, user_id)
    if snapshot is None:
        return None, "invalid"
    return snapshot, None


def _summarize_identity(
    request: Request,
    *,
    run_id: str,
    session_id: str,
    workspace_id: str | None,
) -> tuple[str | None, str | None]:
    """Return (run Lease, service token) for the summarize hop's two scopes.

    A run id or a Lease header means the run-scoped contract: a missing,
    expired or mismatched Lease fails closed. Manual compaction has neither,
    so it uses the explicit connection-scoped service-token whitelist.
    """
    lease_header_present = any(
        request.headers.get(name)
        for name in ("X-Run-Token", "x-xh-run-lease", "X-XH-Run-Lease")
    )
    if run_id or lease_header_present:
        lease = read_dispatch_lease(
            request.headers,
            run_id=run_id or None,
            session_id=session_id or None,
            workspace_id=workspace_id,
        )
        return lease.token, None
    return None, resolve_service_token()


@router.post("/internal/v1/agent/runs/{run_id}/cancel", dependencies=[Depends(verify_api_token)])
async def cancel_run(run_id: str, request: Request):
    """PLAN-290 M0.3 Agent-side cancel contract (CP forwards chat cancel here).

    Returns one of:
    - accepted: cancel attached to an active run (HTTP 202)
    - unknown: runId not registered / already finished (HTTP 404)
    - failed: cancel action itself failed (HTTP 500)
    """
    try:
        data = await request.json()
        if not isinstance(data, dict):
            data = {}
    except Exception:
        data = {}
    reason = str(data.get("reason") or "user_requested")
    workspace_id = data.get("workspaceId")

    try:
        status = run_cancel_registry.cancel(run_id)
    except Exception:
        logger.error(
            "[LIFECYCLE] service=agent event=run_cancel_endpoint runId={} status=failed reason={} workspaceId={}",
            run_id,
            reason,
            workspace_id,
            exc_info=True,
        )
        return JSONResponse(
            status_code=500,
            content={"status": "failed", "runId": run_id, "code": "CANCEL_FAILED"},
        )
    if status == "accepted":
        logger.info(
            "[LIFECYCLE] service=agent event=run_cancel_endpoint runId={} status=accepted reason={} workspaceId={}",
            run_id,
            reason,
            workspace_id,
        )
        return JSONResponse(
            status_code=202,
            content={"status": "accepted", "runId": run_id},
        )
    if status == "unknown":
        return JSONResponse(
            status_code=404,
            content={"status": "unknown", "runId": run_id},
        )
    logger.error(
        "[LIFECYCLE] service=agent event=run_cancel_endpoint runId={} status=failed reason={}",
        run_id,
        reason,
    )
    return JSONResponse(
        status_code=500,
        content={"status": "failed", "runId": run_id, "code": "CANCEL_FAILED"},
    )


@router.post("/internal/v1/agent/summarize", dependencies=[Depends(verify_api_token)])
async def summarize(request: Request):
    """PLAN-0354 spec §8: one bounded semantic-summary call for CP compaction.

    The CP issues a short credential lease for this hop; the Agent redeems it
    and calls the provider once. No events, no persistence, no [Constraints]
    data: CP owns fallback, cost accounting and the SC section (I3/I4).
    """
    data = await request.json()
    request_id: str = request.headers.get("X-Request-Id") or str(uuid4())
    session_id: str = str(data.get("sessionId") or "")
    run_id: str = str(data.get("runId") or "")
    provider_override: str | None = data.get("provider") or None
    model_override: str | None = data.get("model") or None
    credential_lease: str | None = data.get("credentialLease") or None
    provider_connection_id: str | None = data.get("providerConnectionId") or None
    connection_revision = data.get("connectionRevision")
    text: str = data.get("text") or ""
    prior_summary: str | None = data.get("priorSummary") or None
    # PLAN-0590 spec §8: CP sends the run identity with the summarize hop.
    workspace_id: str | None = data.get("workspaceId") if isinstance(data.get("workspaceId"), str) else None
    user_id: str | None = data.get("userId") if isinstance(data.get("userId"), str) else None
    try:
        run_lease, service_token = _summarize_identity(
            request,
            run_id=run_id,
            session_id=session_id,
            workspace_id=workspace_id,
        )
    except RunLeaseError as exc:
        logger.warning(
            "[LIFECYCLE] service=agent event=summarize_rejected requestId={} runId={} code={}",
            request_id,
            run_id,
            exc.code,
        )
        return problem_details(
            request_id,
            403 if exc.code == "RUN_LEASE_SCOPE_DENIED" else 401,
            exc.code,
            "Run credential is missing or invalid for this summarize hop",
        )

    if not credential_lease:
        return problem_details(request_id, 400, "INVALID_REQUEST", "credentialLease is required")
    if not text.strip():
        return problem_details(request_id, 400, "INVALID_REQUEST", "text is required")

    summarize_snapshot, config_error = _summarize_run_config(data, workspace_id, user_id)
    if summarize_snapshot is None:
        code = "RUN_CONFIG_MISSING" if config_error == "missing" else "RUN_CONFIG_INVALID"
        detail = (
            "Run configuration is missing from the summarize payload"
            if config_error == "missing"
            else "Run configuration is malformed"
        )
        logger.error(
            "[LIFECYCLE] service=agent event=summarize_run_config_rejected requestId={} sessionId={} runId={} code={}",
            request_id,
            session_id,
            run_id,
            code,
        )
        return problem_details(request_id, 400, code, detail)

    try:
        grant = await config_client.redeem_provider_lease(
            {
                "lease": credential_lease,
                "runId": run_id,
                "providerConnectionId": provider_connection_id or "",
                "providerId": provider_override or "",
                "model": model_override or "",
                "connectionRevision": int(connection_revision or 0),
            },
            run_lease=run_lease,
            service_token=service_token,
        )
    except Exception as exc:
        logger.warning(
            "Provider credential lease unavailable for summarize sessionId={} errorType={}",
            session_id,
            type(exc).__name__,
        )
        return problem_details(
            request_id,
            503,
            "PROVIDER_CONNECTION_UNAVAILABLE",
            "The selected provider connection is unavailable",
            retryable=True,
        )

    run_llm_entries = summarize_snapshot.domain_entries("model-config")
    run_llm_config = LLMConfig.from_entries(run_llm_entries)
    # PLAN-0590 spec §7: sampling values come from the run snapshot's per-model
    # `modelParams` (the only live sampling source since PLAN-0523 T3.6), with
    # the code defaults as fallback — never from the process-bound cache.
    summarize_model = str(grant.get("model") or model_override or "")
    model_params = parse_model_params(run_llm_entries, summarize_model) or {}
    timeout_seconds = float(model_params.get("timeout", run_llm_config.timeout))
    max_tokens = min(int(model_params.get("maxTokens", run_llm_config.max_tokens)), 2048)
    temperature = float(model_params.get("temperature", run_llm_config.temperature))
    api_type = chat_type(str(grant.get("apiTypeId") or ""), int(grant.get("apiTypeVersion") or 0))
    # task-1203: summarize is CP-mediated now — no provider-SDK model instance, no
    # provider credential in this process (D-1953).
    dispatch = CpDispatch(
        cp_url=CP_URL,
        run_lease=run_lease,
        service_token=service_token,
        run_id=run_id or None,
        connection_revision=int(connection_revision or 0),
    )
    try:
        summary, usage = await summarize_with_llm(
            api_type,
            grant,
            dispatch,
            text,
            prior_summary,
            request_id=request_id,
            timeout=timeout_seconds,
            model=summarize_model,
            max_tokens=max_tokens,
            temperature=temperature,
        )
    except Exception as exc:
        error_code, error_detail, retryable = _classify_llm_exception(exc)
        logger.warning(
            "[LIFECYCLE] service=agent event=summarize_failed requestId={} sessionId={} errorCode={}",
            request_id,
            session_id,
            error_code,
        )
        return problem_details(request_id, 502, error_code, error_detail, retryable=retryable)

    # PLAN-0343 decision #10: pricing lookup key is provider/model.
    usage_model = summarize_model
    usage_provider = str(grant.get("provider") or provider_override or "")
    if usage_model and usage_provider and "/" not in usage_model:
        usage_model = f"{usage_provider}/{usage_model}"
    usage["model"] = usage_model
    logger.info(
        "[LIFECYCLE] service=agent event=summarize_completed requestId={} sessionId={} summaryChars={} source={}",
        request_id,
        session_id,
        len(summary),
        usage.get("source"),
    )
    return JSONResponse(content={"summary": summary, "usage": usage})


@router.post("/internal/v1/agent/mcp/reinit", dependencies=[Depends(verify_api_token)])
async def reinit_mcp(workspace_id: str | None = Query(default=None, alias="workspaceId")):
    """Re-discover tools: one workspace shard when addressed, else every shard."""
    registry = app_state.mcp_shard_registry
    try:
        reinitialized = await registry.reinitialize(workspace_id)
    except app_state.McpShardNotFoundError:
        logger.warning(
            "[LIFECYCLE] service=agent event=mcp_reinit_unknown_shard workspaceId={}",
            workspace_id,
        )
        return JSONResponse(
            status_code=404,
            content={"status": "error", "code": "MCP_SHARD_NOT_FOUND", "workspaceId": workspace_id},
        )
    except Exception as e:
        logger.error("MCP reinit failed", exc_info=e)
        return {"status": "error", "code": "MCP_REINITIALIZE_FAILED", "requestId": str(uuid4())}
    tools: list[Any] = []
    if workspace_id:
        tools = registry.tools_for(workspace_id) or []
    else:
        tools = registry.aggregate_tools()
    return {
        "status": "ok",
        "workspaceId": workspace_id,
        "shards": len(reinitialized),
        "toolsCount": len(tools),
        "tools": [t.spec.name for t in tools],
    }


@router.get("/internal/v1/agent/health", dependencies=[Depends(verify_health_access)])
async def health():
    llm_status = get_llm_initialization_status()
    registry = app_state.mcp_shard_registry
    # PLAN-0588 I8 hardening: this route is loopback-only by default and never
    # exposes workspace ids or a cross-shard name list. Tool names stay behind
    # the authenticated ``/tools`` and ``/mcp/reinit`` routes.
    tool_count = len(registry.aggregate_tool_names())
    from xihe_agent.app_state import _agent_status, _instance_id, _llm_ready, _runtime_config_revision

    # PLAN-0632 D32-27 Step 2: config readiness is its own state, not "the process is up".
    # `pending`/`loading`/`failed` all mean the same thing for callers: config is not usable yet,
    # and chat fails closed with CONFIG_UNAVAILABLE. Reading it here must never trigger a load —
    # a probe doing work would hide exactly the failure this field exists to expose.
    config_state_view = config_state.snapshot()

    return {
        "status": _agent_status,
        "liveness": "up" if _agent_status != "starting" else "starting",
        "instanceId": _instance_id,
        "llmReady": _llm_ready,
        "configState": config_state_view["state"],
        "configStateError": config_state_view["lastError"],
        "configStateLoads": config_state_view["loads"],
        "configRevision": _runtime_config_revision,
        "llm": llm_status,
        # PLAN-0588 spec §4.1: counts only — never workspace ids, and never a
        # cross-shard name collection on this health route (I8).
        "mcpInitialized": registry.shard_count() > 0,
        "mcpShards": registry.shard_count(),
        "toolsCount": tool_count,
        "version": agent_version(),
        "commit": build_commit(),
        "framework": "langgraph",
    }


@router.get("/internal/v1/agent/tools", dependencies=[Depends(verify_api_token)])
async def list_tools(workspace_id: str | None = Query(default=None, alias="workspaceId")):
    """Authenticated tool face: one shard when addressed, else the env shard."""
    registry = app_state.mcp_shard_registry
    payload: dict[str, Any] = {
        "customTools": [
            {"name": approval_tool.name, "description": approval_tool.description},
            {"name": user_question_tool.name, "description": user_question_tool.description},
        ],
    }
    if workspace_id:
        tools = registry.tools_for(workspace_id)
        if tools is None:
            logger.warning(
                "[LIFECYCLE] service=agent event=mcp_tools_unknown_shard workspaceId={}",
                workspace_id,
            )
            return JSONResponse(
                status_code=404,
                content={"status": "error", "code": "MCP_SHARD_NOT_FOUND", "workspaceId": workspace_id},
            )
        payload["workspaceId"] = workspace_id
    else:
        env_workspace = app_state.get_env("XIHE_WORKSPACE_ID")
        tools = registry.tools_for(env_workspace) if env_workspace else None
        if tools is None:
            # No env workspace (host E2E shape): never return the union of all
            # shards — that would leak tenant detail to an unaddressed call (I8).
            payload["tools"] = []
            payload["workspaceRequired"] = True
            return payload
    payload["tools"] = [{"name": t.spec.name, "description": t.spec.description} for t in tools]
    return payload
