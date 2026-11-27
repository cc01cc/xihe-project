"""`POST /internal/v1/agent/chat` — SSE chat streaming route.

Moved verbatim from `main.py` (PLAN-0473 T2.2); request parsing, run-config
resolution, event translation, and terminal-outcome semantics unchanged.
"""

import asyncio
import json
from typing import Any
from uuid import UUID, uuid4

from fastapi import APIRouter, Depends, HTTPException, Request
from fastapi.responses import JSONResponse, StreamingResponse
from litellm import get_llm_provider as _litellm_get_llm_provider  # noqa: F401  (provider util parity)
from loguru import logger

from xihe_agent import app_state, observability
from xihe_agent.adapters.api_chat_model import ApiChatModel, native_history, native_tools
from xihe_agent.adapters.approval_tool import ApprovalExecutorUnsupportedError, ApprovalTerminalError
from xihe_agent.adapters.sse_adapter import render_sse
from xihe_agent.agent_runner import LangGraphRunner
from xihe_agent.agent_runner.checkpoint_saver import CheckpointStoreError, CpAgentCheckpointSaver
from xihe_agent.agent_runner.conditional_faces import attach_conditional_faces
from xihe_agent.agent_runner.guidance import GuidanceConsumer
from xihe_agent.api.shared import problem_details, verify_api_token
from xihe_agent.app_state import (
    CP_API_TOKEN,
    CP_URL,
    _classify_llm_exception,
    _content_length,
    _estimate_input_tokens,
    _estimate_native_body_tokens,
    _get_tools_for_mode,
    _merge_run_domain,
    _model_window_tokens,
    _normalize_run_overrides,
    _normalize_tool_timeouts,
    _resolve_loop_guard,
    _resolve_policy_for_model,
    _resolve_provider_audit_tier,
    _resolve_provider_fingerprint_enabled,
    _resolve_run_budget,
    _validate_run_overrides,
    approval_tool,
    config_client,
    context_provider,
    cp_event_store_client,
    cp_context_service_client,
    run_cancel_registry,
    run_config_resolver,
    user_question_tool,
)
from xihe_agent.config_client import ProviderLeaseError
from xihe_agent.config_snapshot import ConfigSnapshotUnavailableError, RunConfigSnapshot
from xihe_agent.config_state import ConfigUnavailableError, ensure_config_ready
from xihe_agent.context.agent_memory import (
    render_from_component_sources as render_memory_from_component_sources,
)
from xihe_agent.context.compaction import CompactionOutcome, apply_compaction
from xihe_agent.context.event_sourced_provider import EventSourcedContextProvider
from xihe_agent.context.inbound_limits import (
    InboundTooLargeError,
    Truncation,
    read_body_with_limit,
    truncate_for_run,
)
from xihe_agent.context.path_mentions import (
    append_to_user_input,
    parse_path_mentions,
    render_for_context,
)
from xihe_agent.context.skill_catalog import render_from_component_sources
from xihe_agent.interfaces.agent_runner import RunnerConfig
from xihe_agent.interfaces.chat_run_context import ContextBuildError
from xihe_agent.interfaces.event import Event
from xihe_agent.interfaces.message import TextMessage
from xihe_agent.interfaces.tool import ToolSpec
from xihe_agent.llm.api_request import ApiRequestError, render_request, uses_rag_context, validate_snapshot
from xihe_agent.llm.base import LLMConfig, parse_model_params
from xihe_agent.llm.error_classification import LLM_PROVIDER_UNREACHABLE
from xihe_agent.llm.models import fetch_model_catalog  # noqa: F401  (import parity with prior main)
from xihe_agent.llm.vision_render import fetch_image_data_urls, normalize_image_refs
from xihe_agent.rag.chat_context import retrieve_chat_context

router = APIRouter()
router.include_router(observability.router)
# PLAN-0416 T2.3: normalized provider counter -> usage wire field.
_PROVIDER_USAGE_WIRE: dict[str, str] = {
    "input_tokens": "inputTokens",
    "output_tokens": "outputTokens",
    "cache_read_input_tokens": "cacheReadInputTokens",
}

_CONTINUATION_FIELDS = frozenset(
    {
        "mode",
        "sourceRunId",
        "continuationRunId",
        "lineageId",
        "threadId",
        "checkpointId",
        "eventSequence",
        "branchId",
        "completedToolCallIds",
    }
)


def _validate_continuation(value: Any, *, run_id: str, content: str) -> dict[str, Any] | None:
    if value is None:
        return None
    if not isinstance(content, str) or not isinstance(value, dict) or set(value) != _CONTINUATION_FIELDS:
        raise ValueError("continuation envelope is invalid")
    mode = value.get("mode")
    if mode not in {"resume_pending", "append_user_turn"}:
        raise ValueError("continuation mode is invalid")
    uuid_fields = ("sourceRunId", "continuationRunId", "lineageId", "threadId", "branchId")
    normalized: dict[str, str] = {}
    for field in uuid_fields:
        raw = value.get(field)
        if not isinstance(raw, str):
            raise ValueError("continuation identity is invalid")
        try:
            parsed = str(UUID(raw)).lower()
        except ValueError as exc:
            raise ValueError("continuation identity is invalid") from exc
        if parsed != raw:
            raise ValueError("continuation identity is not canonical")
        normalized[field] = parsed
    checkpoint_id = value.get("checkpointId")
    if (
        not isinstance(checkpoint_id, str)
        or not checkpoint_id
        or len(checkpoint_id) > 128
        or not checkpoint_id.isprintable()
    ):
        raise ValueError("continuation checkpoint identity is invalid")
    event_sequence = value.get("eventSequence")
    if type(event_sequence) is not int or event_sequence < 0:
        raise ValueError("continuation event cursor is invalid")
    completed = value.get("completedToolCallIds")
    if not isinstance(completed, list) or len(completed) > 256:
        raise ValueError("continuation side-effect IDs are invalid")
    if any(
        not isinstance(item, str) or not item or len(item) > 128 or not item.isprintable() for item in completed
    ) or len(set(completed)) != len(completed):
        raise ValueError("continuation side-effect IDs are invalid")
    if normalized["continuationRunId"] != run_id:
        raise ValueError("continuation Run identity does not match request")
    if mode == "resume_pending" and content:
        raise ValueError("resume_pending cannot include a user turn")
    if mode == "append_user_turn" and not content.strip():
        raise ValueError("append_user_turn requires one user turn")
    return {
        **value,
        **normalized,
        "checkpointId": checkpoint_id,
        "eventSequence": event_sequence,
        "completedToolCallIds": list(completed),
    }


def _apply_provider_usage(usage_data: dict[str, Any], model: ApiChatModel) -> None:
    """Separate provider truth from local estimation (PLAN-0416 T2.3).

    Only counters the provider actually returned are surfaced; a counter no
    dispatched step reported is dropped from the wire and listed as unknown
    instead of being reported as 0. `source` keeps describing the provider
    counters, so cost mapping still sees `real` only for real numbers.
    """
    reported = model.provider_reported
    totals = model.provider_usage_totals
    for counter, wire in _PROVIDER_USAGE_WIRE.items():
        if counter in reported:
            usage_data[wire] = totals[counter]
        else:
            usage_data.pop(wire, None)
    if {"input_tokens", "output_tokens"} <= reported:
        usage_data["totalTokens"] = totals["input_tokens"] + totals["output_tokens"]
    else:
        usage_data.pop("totalTokens", None)
    unknown = sorted(model.provider_unknown)
    if unknown:
        usage_data["providerUnknownFields"] = unknown
    else:
        usage_data.pop("providerUnknownFields", None)
    if reported:
        usage_data["source"] = "real"
    else:
        usage_data["source"] = "estimated" if usage_data.get("estimatedInputTokens") else "fallback"


def _rag_config_defaults() -> dict[str, Any]:
    """PLAN-0307 T2.4: RAG defaults come from the DB `rag` domain; request params win."""
    from xihe_agent.app_state import embedding_enabled  # noqa: F401

    return {
        "chunkSize": int(config_client.get("rag", "chunkSize") or 1000),
        "chunkOverlap": int(config_client.get("rag", "chunkOverlap") or 200),
        "topK": int(config_client.get("rag", "topK") or 5),
        "minScore": float(config_client.get("rag", "minScore") or 0.0),
    }


def xh_context_slots(skill_catalog: str = "", agent_memory: str = "") -> dict[str, str]:
    """PLAN-0632 Gate G-0: the single producer seam for the two context-block slots.

    `skill_catalog` and `agent_memory` are model-visible slots declared in
    ``llm.api_request.VARIABLES`` (mirrored by CP ``ApiRequestValidator.SCALARS`` and pinned
    by ``spec/fixtures/xh-variables.json``). The skills listing is filled in by PLAN-0628
    (``context.skill_catalog.render_from_component_sources``); memory by PLAN-0629.

    Two rules keep this from becoming a silent hole:

    * the keys are ALWAYS present, so a template that references a slot can never fall through
      to ``MISSING_VARIABLE`` just because a producer is unfinished — a run with no skills
      passes ``""``, which renders as nothing; and
    * a slot that is genuinely missing from the map still raises ``MISSING_VARIABLE`` in
      ``render_request`` - emptiness here is declared, not inferred from an absent key.
    """

    return {"skill_catalog": skill_catalog, "agent_memory": agent_memory}


#: task-83 (D-1869): addressee frame for wake-created runs.
#:
#: The measured cause is the transcript, not the identity plumbing: a woken run receives the
#: dispatcher's own first-person turns as its history (20 xhLead-authored assistant messages
#: preceded one such run, 4 of them in "我（派发方）… 派给 <peer>" voice) while both principals
#: CP-resolved instructions come out byte-identical, so nothing in its input says it is the
#: addressee. The frame is assembled here, on the text handed to the model only: the
#: CP-owned instructions baseline stays untouched (PLAN-0416 keeps that slot CP-owned),
#: no participant names are embedded, and the durable admitted prompt stays the raw text so
#: the audit still records what CP actually delivered.
WAKEE_ADDRESSEE_FRAME = (
    "[本轮你是被点名的一方] 下面这件事由会话里的另一位 agent 交给你执行。你不是派发方：\n"
    "1. 直接做这件事，只报告你自己做了什么——读了哪些路径、跑了哪些命令、产出哪些工件。\n"
    "2. 不要复述或改写派发话术，不要出现「派给某某」「我（派发方）」这类把任务又交出去的说法。\n"
    "3. 不要用它把同一件事再派给别人；那只会让任务在原地打转。\n\n"
)


def model_input_content(content: str, parent_run_id: str | None) -> str:
    """Return the text handed to the model for this run (task-83).

    A wake-created run (CP sends a non-empty parentRunId) gets the addressee frame in front
    of the delivered instruction; a root run is untouched. Kept as a function so both
    branches are assertable without driving the whole endpoint.
    """
    if not parent_run_id:
        return content
    return WAKEE_ADDRESSEE_FRAME + content


async def _close_guidance_consumer(consumer: GuidanceConsumer | None) -> None:
    if consumer is None:
        return
    try:
        await asyncio.shield(consumer.aclose())
    except asyncio.CancelledError:
        raise
    except Exception as e:  # noqa: BLE001 — close failure must not change the Run result
        logger.warning("guidance consumer close failed: {}", e)


def _run_scoped_event_store(run_token: str):
    """The run's view of the CP event store; module-level so tests can substitute it."""
    return cp_event_store_client.with_token(run_token)


def _run_scoped_context_provider(run_token: str):
    """The run's view of the CP context provider; module-level so tests can substitute it."""
    return EventSourcedContextProvider(cp_context_service_client.with_token(run_token))


@router.post(
    "/internal/v1/agent/chat",
    dependencies=[Depends(verify_api_token), Depends(observability.observe_run_lifecycle)],
)
async def chat(request: Request):
    try:
        body_bytes = await read_body_with_limit(request)
    except InboundTooLargeError as too_large:
        logger.warning(
            "event=agent_context_too_large limitBytes={} observedBytes={} requestId={}",
            too_large.limit_bytes,
            too_large.observed_bytes,
            request.headers.get("X-Request-Id") or "unknown",
        )
        # A bare HTTPException would be rewritten by the app-level handler to the generic
        # AGENT_REQUEST_FAILED code; the 413 is a documented, actionable contract (BL-289), so return
        # the problem+json directly with its own code.
        return problem_details(
            request.headers.get("X-Request-Id") or "unknown",
            413,
            "AGENT_CONTEXT_TOO_LARGE",
            f"Agent context body exceeds {too_large.limit_bytes} bytes",
        )
    try:
        data = json.loads(body_bytes)
    except ValueError as malformed:
        raise HTTPException(status_code=400, detail={"code": "INVALID_REQUEST"}) from malformed
    content: str = data.get("content", "")
    # task-83: 唤醒类 run（CP 带 parentRunId）在交给模型的文本前加收件人框；长度门槛、
    # admitted_prompt 与 RAG 查询仍按原文算，不把装配层的痕迹记成投递事实。
    session_id: str = data.get("sessionId", "default")
    workspace_id: str | None = data.get("workspaceId") or None
    request_id: str = request.headers.get("X-Request-Id") or str(uuid4())
    run_id: str = request.headers.get("X-Chat-Run-Id") or data.get("runId") or str(uuid4())
    # task-1231 (D-1953): every CP-bound call this run makes carries its own credential, minted by
    # CP at dispatch. There is deliberately no fallback to the instance service token: an absent
    # token means the caller is not a CP dispatch, and serving it would keep the old anonymous
    # instance identity alive (the exact thing this card removes).
    run_token: str = (request.headers.get("X-Run-Token") or "").strip()
    if not run_token:
        logger.warning(
            "Chat rejected requestId={} runId={} code=RUN_TOKEN_MISSING", request_id, run_id
        )
        return problem_details(
            request_id, 401, "RUN_TOKEN_MISSING", "Run credential is missing from the dispatch"
        )
    # Process-level singletons keep the instance credential for channels with no run subject
    # (startup crash recovery). Everything THIS run sends to CP uses the run's own credential;
    # these two seams are what tests substitute.
    run_event_store = _run_scoped_event_store(run_token)
    run_context_provider = _run_scoped_context_provider(run_token)
    # PLAN-0660 T5.16 (LD-16=A): CP marks a spawned (child) run with the parent run's id so
    # ask_user can refuse at the door. Additive/optional — absent or blank means a root run, and
    # the pre-T5.16 CP never sends this key.
    raw_parent_run_id = data.get("parentRunId")
    parent_run_id: str | None = (
        raw_parent_run_id if isinstance(raw_parent_run_id, str) and raw_parent_run_id.strip() else None
    )
    try:
        continuation = _validate_continuation(data.get("continuation"), run_id=run_id, content=content)
    except ValueError:
        return problem_details(request_id, 400, "INVALID_CONTINUATION", "Continuation metadata is invalid")
    model_override: str | None = data.get("model")
    provider_override: str | None = data.get("provider")
    tool_mode: str = data.get("toolMode", "none")
    # PLAN-0416 T3.1: instructions are CP-owned and arrive only via the chat
    # request (resolved from the AgentPrincipal). The Agent keeps no
    # process-level AGENT_INSTRUCTIONS fallback; an absent/blank baseline fails
    # closed before any provider dispatch. Summary/RAG/tool/file data must never
    # fill this authority slot - the check runs before RAG enrichment so
    # retrieved context cannot stand in for the CP-owned baseline.
    # task-83: 唤醒类 run（CP 带 parentRunId）在交给模型的文本前加收件人框；长度门槛、
    # admitted_prompt 与 RAG 查询仍按原文算，不把装配层的痕迹记成投递事实。
    prompt_content = model_input_content(content, parent_run_id)
    raw_instructions = data.get("instructions", "")
    instructions: str = raw_instructions if isinstance(raw_instructions, str) else ""
    if not instructions.strip():
        logger.warning(
            "Chat rejected requestId={} runId={} code=BASELINE_UNAUTHORIZED",
            request_id,
            run_id,
        )
        return problem_details(
            request_id,
            400,
            "BASELINE_UNAUTHORIZED",
            "Agent instructions baseline is missing or empty",
        )
    credential_lease: str | None = data.get("credentialLease") or None
    provider_connection_id: str | None = data.get("providerConnectionId") or None
    connection_revision = data.get("connectionRevision")

    # PLAN-0308 M1（spec S1/S2）：CP 计算好的 per-tool 等待值（Agent 侧最终值）
    # 与性质标记（per-call | config）。本模块只消费，不计算。
    tool_waits_raw = data.get("toolWaits")
    tool_waits: dict[str, float] = {}
    if isinstance(tool_waits_raw, dict):
        for tool_name, seconds in tool_waits_raw.items():
            if isinstance(seconds, (int, float)) and not isinstance(seconds, bool) and seconds > 0:
                tool_waits[str(tool_name)] = float(seconds)
            else:
                logger.warning("Ignoring invalid toolWaits entry {}={!r}", tool_name, seconds)
    system_tool_wait_raw = data.get("systemToolWait")
    system_tool_wait: float | None = None
    if (
        isinstance(system_tool_wait_raw, (int, float))
        and not isinstance(system_tool_wait_raw, bool)
        and system_tool_wait_raw > 0
    ):
        system_tool_wait = float(system_tool_wait_raw)

    tool_wait_origins: dict[str, str] = {}
    tool_wait_origins_raw = data.get("toolWaitOrigins")
    if isinstance(tool_wait_origins_raw, dict):
        for tool_name, origin in tool_wait_origins_raw.items():
            if origin in ("per-call", "config"):
                tool_wait_origins[str(tool_name)] = str(origin)

    # PLAN-0308 M1 T1.9（决策 #27/#28）：per-call 原始值（CP 已校验、随 run 回传）；
    # 本模块不改值、不计算，仅在工具调用时附带入站头 X-Xihe-Tool-Timeout-Per-Call。
    tool_timeouts = _normalize_tool_timeouts(data.get("toolTimeouts"))

    # PLAN-0635 M2: CP-resolved `@文件/目录` targets. Additive and optional — malformed rows are
    # dropped by the parser so a bad row can never break a chat turn; diagnostics below keep a
    # silent drop from happening.
    path_mentions = parse_path_mentions(data.get("pathMentions"))

    # PLAN-0307 T2.7 (decision #3=#3a): CP-resolved per-run layer overrides.
    raw_user_overrides = data.get("userOverrides")
    raw_workspace_overrides = data.get("workspaceOverrides")
    for field, raw in (
        ("userOverrides", raw_user_overrides),
        ("workspaceOverrides", raw_workspace_overrides),
    ):
        validation_error = _validate_run_overrides(raw, field)
        if validation_error:
            return JSONResponse(
                status_code=400,
                media_type="application/problem+json",
                headers={"X-Request-Id": request_id},
                content={
                    "type": "https://xihe.dev/problems/invalid-request",
                    "title": "Invalid run overrides",
                    "status": 400,
                    "code": "INVALID_REQUEST",
                    "detail": validation_error,
                    "requestId": request_id,
                    "runId": run_id,
                },
            )
    user_overrides = _normalize_run_overrides(raw_user_overrides)
    workspace_overrides = _normalize_run_overrides(raw_workspace_overrides)

    # PLAN-0632 D32-27 Step 2: this is the first point in a chat request that genuinely needs
    # the process-level config (provider/model/catalog), so it is where a pending process gets
    # its single-flight load. Concurrent chats share ONE load (config_state), the wait is bounded,
    # and a failure is fail-closed as CONFIG_UNAVAILABLE — never a request that runs on
    # half-loaded config and never a `None` that surfaces later as a confusing TypeError.
    try:
        await ensure_config_ready(trigger="chat")
    except ConfigUnavailableError as exc:
        logger.error(
            "[LIFECYCLE] service=agent event=config_unavailable requestId={} runId={} trigger=chat detail={}",
            request_id,
            run_id,
            exc.detail,
        )
        return problem_details(
            request_id,
            503,
            "CONFIG_UNAVAILABLE",
            "Agent configuration is not available",
        )

    # PLAN-0590 (spec §1/§3, I1/I2): resolve ONE frozen config snapshot for this
    # run from the CP-supplied identity; never from the process workspace binding.
    user_id: str | None = data.get("userId") if isinstance(data.get("userId"), str) else None
    config_snapshot: RunConfigSnapshot
    try:
        config_snapshot = await run_config_resolver.resolve(workspace_id, user_id)
    except ConfigSnapshotUnavailableError as exc:
        logger.error(
            "[LIFECYCLE] service=agent event=config_snapshot_unavailable requestId={} sessionId={} workspaceId={} userId={} reason={}",
            request_id,
            session_id,
            workspace_id or "none",
            user_id or "none",
            exc.detail,
        )
        return problem_details(
            request_id,
            503,
            "AGENT_CONFIG_SNAPSHOT_UNAVAILABLE",
            "Run configuration is unavailable",
        )

    profile_entries = _merge_run_domain(config_snapshot, "agent-profile", user_overrides, workspace_overrides)
    user_name: str = data.get("userName") or profile_entries.get("userName") or "User"

    if tool_mode not in {"none", "workspace"}:
        return problem_details(request_id, 400, "INVALID_REQUEST", "toolMode must be none or workspace")

    try:
        api_type, template_snapshot = validate_snapshot(data)
        # Validate the source before consuming the one-use lease. Source values
        # and authorized tools are resolved later, but syntax/placement checks
        # use non-secret typed fixtures and send no provider request.
        render_request(
            template_snapshot["template"]["bodySource"],
            api_type,
            {
                "model": str(model_override or ""),
                "user_input": prompt_content,
                "agent_instructions": instructions,
                "rag_context": "",
                "conversation_history": [{"role": "user", "content": ""}],
                "tools": [],
                **xh_context_slots(),
            },
        )
        grant = await config_client.redeem_provider_lease(
            {
                "lease": credential_lease,
                "runId": run_id,
                "providerConnectionId": provider_connection_id,
                "providerId": provider_override,
                "model": model_override,
                "connectionRevision": connection_revision,
            },
            request_id=request_id,
        )
        if (
            grant.get("apiTypeId") != api_type.id
            or grant.get("apiTypeVersion") != api_type.version
            or grant.get("operation") != "chat"
            or grant.get("connectionRevision") != connection_revision
            or grant.get("provider") != provider_override
            or grant.get("model") != model_override
        ):
            raise ApiRequestError("API_TYPE_TEMPLATE_MISMATCH", 409)
        rag_context, rag_matches = "", 0
        rag_state: str | None = "disabled"
        if uses_rag_context(template_snapshot["template"]["bodySource"]):
            rag_context, rag_state, rag_matches = await retrieve_chat_context(
                data, content, run_id, request_id, config_snapshot
            )
    except (ApiRequestError, ProviderLeaseError) as exc:
        code = exc.terminal_code if isinstance(exc, ApiRequestError) else exc.code
        logger.warning("Chat rejected requestId={} runId={} code={}", request_id, run_id, exc.code)
        return JSONResponse(
            status_code=exc.status,
            media_type="application/problem+json",
            headers={"X-Request-Id": request_id},
            content={
                "type": "https://xihe.dev/problems/api-request",
                "title": "Chat request unavailable",
                "status": exc.status,
                "code": code,
                "detail": str(exc),
                "retryable": False,
                "requestId": request_id,
                "runId": run_id,
            },
        )
    except Exception as exc:
        logger.warning(
            "Provider lease transport unavailable requestId={} runId={} errorType={}",
            request_id,
            run_id,
            type(exc).__name__,
        )
        return problem_details(request_id, 503, "PROVIDER_CONNECTION_UNAVAILABLE", "Provider connection unavailable")

    run_llm_entries = _merge_run_domain(config_snapshot, "llm-provider", user_overrides, workspace_overrides)
    # PLAN-0523 decisions #9/#12: per-model sampling overrides from the layer
    # modelParams map. T3.6 (决策 #13): the legacy layer-global `timeout` key
    # is retired with the CP schema/migration — the default stays 60s.
    effective_model = str(model_override or "")
    model_params = parse_model_params(run_llm_entries, effective_model)
    request_config = LLMConfig(
        provider=str(provider_override),
        model=effective_model,
        timeout=(float(model_params["timeout"]) if model_params and "timeout" in model_params else 60.0),
    )
    sampling_overrides: dict[str, Any] = {}
    if model_params:
        if "temperature" in model_params:
            sampling_overrides["temperature"] = model_params["temperature"]
        if "maxTokens" in model_params:
            sampling_overrides["max_tokens"] = model_params["maxTokens"]

    logger.info(
        "[LIFECYCLE] service=agent event=chat_stream_started requestId={} sessionId={} workspaceId={} runId={} provider={} model={} contentLength={}",
        request_id,
        session_id,
        workspace_id,
        run_id,
        request_config.provider,
        request_config.model,
        len(content),
    )

    # Register before streaming so CP cancel can reach an in-flight run.
    cancel_event = run_cancel_registry.register(run_id)

    async def event_stream():
        terminal_sent = False
        error_sent = False
        error_seen = False
        llm_request_started = False
        terminal_outcome = "success"
        terminal_error_code: str | None = None
        token_count = 0
        assistant_chars = 0
        event_index = 0
        guidance_consumer: GuidanceConsumer | None = None
        # PLAN-0670 M2c / BL-289: the inbound-cap marker of this run (None = nothing dropped). Set at
        # the production truncation point below (after prune) and carried into the terminal `done`
        # payload both by RunnerConfig (real done) and by the synthetic fallback below.
        inbound_truncation: Truncation | None = None

        def correlated_data(event_data: dict[str, Any]) -> dict[str, Any]:
            payload = dict(event_data)
            payload.setdefault("requestId", request_id)
            payload.setdefault("runId", run_id)
            return payload

        try:
            rag_observation: dict[str, Any] = {"phase": "rag", "matches": rag_matches}
            if rag_state is not None:
                rag_observation["state"] = rag_state
            yield render_sse("status", correlated_data(rag_observation))
            mcp_tools = await _get_tools_for_mode(tool_mode, workspace_id)
            # PLAN-0590 (decision #4): supervisor support is a run-scoped decision,
            # read from the frozen snapshot instead of an import-time global.
            if config_snapshot.get_bool("agent-runtime", "useSupervisor") and tool_mode == "workspace":
                raise ApprovalExecutorUnsupportedError("Approval is not supported by the buffered supervisor executor")
            else:
                # PLAN-0410 T2.3: the snapshot is scoped to this Run's branch;
                # CP resolves/validates the branch from the durable runId.
                context = await run_context_provider.load(session_id, after_sequence=0, run_id=run_id)
                context.runtime_state["user_name"] = user_name
                context.runtime_state["instructions"] = instructions
                context.runtime_state["toolWaits"] = tool_waits
                context.runtime_state["toolWaitOrigins"] = tool_wait_origins
                context.runtime_state["systemToolWait"] = system_tool_wait
                context.runtime_state["toolTimeouts"] = tool_timeouts
                # PLAN-0635 M2: keep the raw rows for diagnostics/replay; charging happens just
                # before the provider body is built (the ledger needs the window denominator).
                context.runtime_state["pathMentions"] = path_mentions
                context.metadata.update(
                    {
                        "requestId": request_id,
                        "runId": run_id,
                        "parentRunId": parent_run_id,
                        "sessionId": session_id,
                        "workspaceId": workspace_id,
                        "branchId": context.branch_id,
                        # PLAN-0627 D27-21: the injection-budget denominator. Same
                        # resolver as the `usage` event below (one number feeds both the
                        # ledger and the CP compaction gate); without it the ledger
                        # degrades to the absolute pool and the window clamp never engages.
                        "windowTokens": _model_window_tokens(
                            request_config.model, config_snapshot, user_overrides, workspace_overrides
                        ),
                    }
                )

                all_tools = (
                    [] if tool_mode == "none" else [approval_tool, user_question_tool, app_state.generate_image_tool]
                )
                if mcp_tools:
                    all_tools = list(mcp_tools) + all_tools
                # task-82 (D-1884): CP-owned conditional faces are granted at this assembly
                # point, because this list (and the ToolSpec rows derived from it) is what the
                # outbound provider request is built from. Granting them inside the runner made
                # them executable but invisible: measured run_tool_faces=42 against
                # chat_run_provider_requests.tool_count=36, and with only the four injected
                # board faces in the table the request carried 0. The grant set is
                # toolMode-independent by design - these faces belong to the control plane, not
                # to the workspace file sandbox - and a run whose client did not wire is granted
                # nothing, which preserves the task-188 G3-a gray behaviour.
                all_tools = attach_conditional_faces(context, all_tools)

                # PLAN-0590: owner identity comes from the same CP payload key
                # used for the run config snapshot (I2; no local derivation).
                has_owner_context = isinstance(user_id, str) and bool(workspace_id)
                if continuation is not None and not has_owner_context:
                    # 续跑必须有 owner 归属才能重验 lineage/owner：缺失即 fail closed。
                    raise CheckpointStoreError("Checkpoint owner context is unavailable")
                checkpoint_saver = None
                if has_owner_context:
                    if continuation is not None and (
                        context.branch_id != continuation["branchId"]
                        or context.latest_sequence != continuation["eventSequence"]
                    ):
                        raise CheckpointStoreError("Continuation source checkpoint is stale")
                    tool_specs = [
                        spec for tool in all_tools if isinstance((spec := getattr(tool, "spec", None)), ToolSpec)
                    ]
                    saver_args = {
                        "cp_url": CP_URL,
                        "service_token": run_token,
                        "session_id": session_id,
                        "user_id": user_id,
                        "workspace_id": workspace_id,
                        "event_sequence_provider": lambda: context.latest_sequence,
                        "tool_specs": tool_specs,
                    }
                    if continuation is None:
                        checkpoint_saver = await CpAgentCheckpointSaver.create(
                            source_run_id=run_id,
                            **saver_args,
                        )
                    else:
                        checkpoint_saver = await CpAgentCheckpointSaver.attach(
                            thread_id=continuation["threadId"],
                            source_run_id=continuation["sourceRunId"],
                            **saver_args,
                        )
                        trace = checkpoint_saver.trace_metadata
                        if (
                            checkpoint_saver.lineage_id != continuation["lineageId"]
                            or trace.get("branchId") != continuation["branchId"]
                            or trace.get("sourceRunId") != continuation["sourceRunId"]
                        ):
                            raise CheckpointStoreError("Continuation lineage does not match CP admission")
                else:
                    # PLAN-0510：checkpoint 是 owner-scoped 的；无 owner 上下文（内部/最小调用）
                    # 的 Run 保持既有非 checkpoint 行为，不因缺少归属而让整个流失败。续跑不在此列
                    # （上面已 fail closed）。属可恢复性降级，故留 WARN 以便观测。
                    logger.warning(
                        "[LIFECYCLE] service=agent event=checkpoint_saver_disabled"
                        " reason=owner_context_unavailable runId={} sessionId={}",
                        run_id,
                        session_id,
                    )

                policy = _resolve_policy_for_model(
                    model_override or request_config.model, config_snapshot, user_overrides, workspace_overrides
                )
                compaction: CompactionOutcome | None = None
                if continuation is None:
                    # task-110: hybrid compaction — the switch decides WHEN stale tool-result
                    # bodies are cleared (off / budget trigger at 0.8x window / overflow = today),
                    # never how much the inbound cap below allows. A rejected compaction returns
                    # the original history and still travels as an event (no silent downgrade).
                    compaction = apply_compaction(
                        context.messages,
                        mode=policy.compaction_mode,
                        prune_window_chars=policy.prune_window_chars,
                        max_input_tokens=policy.max_input_tokens,
                        estimated_input_tokens=_estimate_input_tokens(context.messages),
                    )
                if compaction is not None and (compaction.tombstones or compaction.reverted):
                    from datetime import UTC, datetime

                    persisted = await run_event_store.append(
                        Event(
                            aggregate_id=context.aggregate_id,
                            sequence=0,
                            type="context.prune",
                            payload={
                                "tombstones": [item.to_payload() for item in compaction.tombstones],
                                "pruned_count": compaction.pruned_count,
                                "runId": run_id,
                                # task-110: additive sub-object — mode/trigger/applied/reverted/
                                # reason/error make a rejected compaction as auditable as an applied
                                # one. The CP projection ignores unknown keys and empty tombstones.
                                "compaction": compaction.to_payload(),
                            },
                            created_at=datetime.now(UTC),
                            correlation_id=run_id,
                        )
                    )
                    if isinstance(getattr(persisted, "sequence", None), int):
                        context.set_latest_sequence(max(context.latest_sequence, persisted.sequence))
                if compaction is not None:
                    context.messages = compaction.messages
                    # PLAN-0670 T2c.1 / BL-289 — the production truncation point. Order is
                    # prune → inbound cap: prune replaces stale tool-result bodies first, so the cap
                    # measures the payload the run would actually send (capping pre-prune would drop
                    # by the larger, unpruned size). This runs before `native_history(...)` and before
                    # the runner, so both the provider body and the graph history are bounded; the
                    # same `Truncation` object feeds the WARN and the terminal payload.
                    context.messages, inbound_truncation = truncate_for_run(context.messages)

                # PLAN-0508: the model's transport collector publishes bounded
                # provider-attempt telemetry into this queue; the runner fans it
                # into the same SSE stream, and correlated_data adds
                # requestId/runId on the way out.
                transport_events = observability.TransportEventQueue()

                # PLAN-0605: image refs only (never bytes). The capability gate decides
                # first — an unsupported apiType must fail closed before any transport
                # attempt, and a supported one pulls bytes lazily over the internal route.
                image_refs = normalize_image_refs(data.get("images"))
                image_data_urls: list[str] = []
                if image_refs:
                    from xihe_agent.llm.api_sender import vision_route_supported

                    if not vision_route_supported(api_type.id, grant.get("visionSupported") is True):
                        raise ApiRequestError("LLM_VISION_ROUTE_UNSUPPORTED")
                    image_data_urls = await fetch_image_data_urls(
                        image_refs,
                        cp_url=CP_URL,
                        service_token=run_token,
                        run_id=run_id,
                        workspace_id=workspace_id,
                    )

                # PLAN-0635 M2 (D35-01): render `@文件/目录` into the template `user_input` slot.
                # Deliberately NOT into `messages`: in template mode only `user_input` reaches the
                # provider body, so `messages` would miss the model and double-count tokens.
                path_mention_block, path_mention_diagnostics = render_for_context(context, path_mentions)
                if path_mention_diagnostics["requested"]:
                    context.runtime_state["pathMentionDiagnostics"] = path_mention_diagnostics
                    logger.info(
                        "path mentions requested={} inlined={} pathOnly={} denied={} truncated={}",
                        path_mention_diagnostics["requested"],
                        path_mention_diagnostics["inlined"],
                        len(path_mention_diagnostics["pathOnly"]),
                        len(path_mention_diagnostics["denied"]),
                        len(path_mention_diagnostics["truncated"]),
                    )

                # PLAN-0628 M1 (G-0 seam): fill ${xh.skill_catalog} from the CP component source.
                # It goes into the SLOT, never into `messages`: in template mode only the slots are
                # rendered into the provider body (same finding as PLAN-0635 M2 for path mentions).
                skill_catalog_content, skill_catalog_diagnostics = render_from_component_sources(
                    context, data.get("componentSources")
                )
                if skill_catalog_diagnostics["components"]:
                    context.runtime_state["skillCatalogDiagnostics"] = skill_catalog_diagnostics
                    # PLAN-0627 收尾③: the listing is charged through `charge_assembly` on the run
                    # ledger (`context/injection_budget.py`), and this line is what makes the charge
                    # observable: `charged` alone is a renderer number, `usedTokens`/`poolTokens`
                    # are the ledger's own reading next to the run id.
                    skill_ledger = skill_catalog_diagnostics.get("ledger") or {}
                    logger.info(
                        "[LIFECYCLE] service=agent event=skill_catalog_charge requestId={} runId={}"
                        " components={} items={} status={} charged={} truncated={}"
                        " codes={} windowTokens={} poolTokens={} usedTokens={} skillsCapTokens={}",
                        request_id,
                        run_id,
                        skill_catalog_diagnostics["components"],
                        skill_catalog_diagnostics["items"],
                        skill_catalog_diagnostics["status"],
                        skill_catalog_diagnostics["charged"],
                        skill_catalog_diagnostics["truncated"],
                        ",".join(skill_catalog_diagnostics["diagnostics"]) or "-",
                        skill_ledger.get("windowTokens"),
                        skill_ledger.get("total"),
                        (skill_ledger.get("bySource") or {}).get("skills"),
                        (skill_ledger.get("caps") or {}).get("skills"),
                    )

                # PLAN-0629 M1-5: the same seam for ${xh.agent_memory}. CP already selected and
                # ordered the rows (one (principal, workspace) pair, active only); this only renders
                # them into the slot and charges the run's memory budget. Never into `messages`:
                # in template mode only the slots reach the provider body.
                memory_content, memory_diagnostics = render_memory_from_component_sources(
                    context, data.get("componentSources")
                )
                if memory_diagnostics["components"]:
                    context.runtime_state["agentMemoryDiagnostics"] = memory_diagnostics
                    logger.info(
                        "agent memory components={} entries={} status={} charged={} truncated={} unavailable={}",
                        memory_diagnostics["components"],
                        memory_diagnostics["entries"],
                        memory_diagnostics["status"],
                        memory_diagnostics["charged"],
                        memory_diagnostics["truncated"],
                        memory_diagnostics["unavailable"],
                    )

                model = ApiChatModel(
                    api_type=api_type,
                    grant=grant,
                    body_source=template_snapshot["template"]["bodySource"],
                    values={
                        "model": str(model_override),
                        "user_input": append_to_user_input(prompt_content, path_mention_block),
                        "agent_instructions": instructions,
                        "rag_context": rag_context,
                        "conversation_history": (
                            [] if continuation is not None else native_history(context.messages, api_type)
                        ),
                        "tools": native_tools(all_tools, api_type),
                        **xh_context_slots(skill_catalog=skill_catalog_content, agent_memory=memory_content),
                    },
                    request_id=request_id,
                    timeout=request_config.timeout,
                    sampling_overrides=sampling_overrides or None,
                    token_estimator=_estimate_native_body_tokens,
                    transport_sink=transport_events.sink,
                    include_initial_messages=continuation is not None,
                    image_data_urls=image_data_urls,
                    fingerprint_enabled=_resolve_provider_fingerprint_enabled(
                        config_snapshot, user_overrides, workspace_overrides
                    ),
                    audit_tier=_resolve_provider_audit_tier(
                        config_snapshot, user_overrides, workspace_overrides
                    ),
                    # task-1202 / D-1956: chat egress is CP-mediated; provider
                    # credentials never reach this process.
                    cp_url=CP_URL,
                    run_token=run_token,
                    run_id=run_id,
                )
                request_runner = LangGraphRunner(model_factory=lambda _model: model, event_store=run_event_store)
                # The Runner owns approval/durable/tool execution. This prompt is
                # its admitted event input, not a provider-neutral body builder.
                resume_pending = continuation is not None and continuation["mode"] == "resume_pending"
                messages = [] if resume_pending else [TextMessage(role="human", content=prompt_content)]
                has_template = True

                loop_thresholds, loop_exempt_tools = _resolve_loop_guard(
                    config_snapshot, user_overrides, workspace_overrides
                )
                guidance_consumer = GuidanceConsumer(
                    base_url=CP_URL,
                    service_token=run_token,
                    run_id=run_id,
                )
                config = RunnerConfig(
                    model=model_override or request_config.model,
                    system_prompt="" if has_template else instructions,
                    tools=all_tools,
                    context=context,
                    cancel_event=cancel_event,
                    # PLAN-0492 T2.1: CP-resolved cumulative budget (ceiling-clamped
                    # observation-only when 0); the runner only enforces.
                    budget=_resolve_run_budget(config_snapshot, user_overrides, workspace_overrides),
                    # PLAN-0493 T2.1/T2.2: CP-resolved loop/no-progress guard
                    # (thresholds ceiling-clamped; exempt = builtin ∪ configured).
                    loop=loop_thresholds,
                    loop_exempt_tools=loop_exempt_tools,
                    prune_window_chars=policy.prune_window_chars,
                    # task-110: 'off' is a real rollback switch for the runner-side prune too.
                    compaction_mode=policy.compaction_mode,
                    branch_id=context.branch_id,
                    template_context=has_template,
                    admitted_prompt=None if resume_pending else content,
                    # PLAN-0508: bounded provider-attempt telemetry fan-in.
                    transport_events=transport_events,
                    continuation=continuation,
                    checkpoint_saver=checkpoint_saver,
                    # PLAN-0529: Guidance consumer for the frozen consumption
                    # point (model-call pre-injection); PLAN-0543 owns its close.
                    guidance=guidance_consumer,
                    # PLAN-0670 M2c / BL-289: the runner merges this into the terminal `done`
                    # payload (wire shape already approved; absent when nothing was dropped).
                    agent_context_truncation=(inbound_truncation.to_wire() if inbound_truncation is not None else None),
                )

                llm_request_started = True
                async for event in request_runner.stream(messages, config):
                    if event.type == "token":
                        token_chars = _content_length(event.data.get("content"))
                        token_count += 1
                        event_index += 1
                        if event.data.get("hint") != "reasoning":
                            assistant_chars += token_chars
                        logger.debug(
                            "[LIFECYCLE] service=agent event=chat_stream_chunk requestId={} sessionId={} runId={} eventIndex={} tokenChars={}",
                            request_id,
                            session_id,
                            run_id,
                            event_index,
                            token_chars,
                        )
                        yield render_sse("token", correlated_data(event.data))
                    elif event.type == "error":
                        error_seen = True
                        structured_code = event.data.get("code")
                        if structured_code:
                            terminal_error_code = str(structured_code)
                            error_detail = str(event.data.get("error", "Agent stream failed"))
                            retryable = False
                        else:
                            terminal_error_code, error_detail, retryable = _classify_llm_exception(
                                RuntimeError(str(event.data.get("error", "Agent stream failed")))
                            )
                        terminal_outcome = (
                            "ambiguous"
                            if llm_request_started
                            and terminal_error_code in {LLM_PROVIDER_UNREACHABLE, "AGENT_STREAM_FAILED"}
                            else "partial"
                            if assistant_chars > 0
                            else "error"
                        )
                        if not error_sent:
                            error_sent = True
                            error_payload = {
                                "code": terminal_error_code,
                                "detail": error_detail,
                                "retryable": retryable,
                                "outcome": terminal_outcome,
                                "type": "error",
                            }
                            # PLAN-0492 T2.2: the exhausted run-budget dimension
                            # must survive the SSE mapping — the CP relay records
                            # it as the durable terminal fact (`budgetDimension`).
                            exhausted_dimension = event.data.get("dimension")
                            if isinstance(exhausted_dimension, str) and exhausted_dimension:
                                error_payload["dimension"] = exhausted_dimension
                            yield render_sse("error", correlated_data(error_payload))
                    elif event.type == "done":
                        if terminal_sent:
                            continue
                        terminal_sent = True
                        done_data = {**event.data, "type": "done", "outcome": terminal_outcome}
                        if terminal_error_code:
                            done_data["errorCode"] = terminal_error_code
                        # BL-289: the runner already merged it on `done`; this is the belt-and-braces
                        # for any done event that bypassed the runner merge (never double-attached).
                        if inbound_truncation is not None and "agentContextTruncation" not in done_data:
                            done_data["agentContextTruncation"] = inbound_truncation.to_wire()
                        yield render_sse("done", correlated_data(done_data))
                    elif event.type == "usage":
                        # PLAN-0416 T2.3: the estimate is the final serialized
                        # native request body of the steps this Run actually
                        # dispatched (tools/history/RAG/instructions/current
                        # input), recorded beside — never in place of — the
                        # provider's own counters.
                        usage_data = dict(event.data.get("usage") or {})
                        usage_data["estimatedInputTokens"] = model.estimated_input_tokens or _estimate_input_tokens(
                            messages
                        )
                        _apply_provider_usage(usage_data, model)
                        # PLAN-294 M3 (decision #5): the model window rides
                        # along so the CP compaction gate can evaluate the
                        # percentage threshold without a config dependency.
                        usage_data["windowTokens"] = _model_window_tokens(
                            request_config.model, config_snapshot, user_overrides, workspace_overrides
                        )
                        # PLAN-0343 decision #10: the model string is the
                        # aggregation key and the CP pricing lookup key.
                        # Spec key shape is provider/model; request_config.model
                        # is the bare model name, so prefix the CP provider id
                        # (matches pricing.models keys, e.g. deepseek/deepseek-v4-flash).
                        usage_model = model_override or request_config.model
                        if usage_model and request_config.provider and "/" not in usage_model:
                            usage_model = f"{request_config.provider}/{usage_model}"
                        usage_data["model"] = usage_model
                        yield render_sse("usage", correlated_data({"usage": usage_data}))
                    else:
                        yield render_sse(event.type, correlated_data(event.data))
        except ApprovalTerminalError as exc:
            error_seen = True
            terminal_error_code = exc.code
            error_detail = str(exc)
            retryable = False
            terminal_outcome = "error"
            logger.info(
                "[LIFECYCLE] service=agent event=chat_approval_terminal requestId={} sessionId={} workspaceId={} runId={} errorCode={}",
                request_id,
                session_id,
                workspace_id,
                run_id,
                terminal_error_code,
            )
            if not error_sent:
                error_sent = True
                yield render_sse(
                    "error",
                    correlated_data(
                        {
                            "code": terminal_error_code,
                            "detail": error_detail,
                            "retryable": retryable,
                            "outcome": terminal_outcome,
                            "type": "error",
                        }
                    ),
                )
        except ApiRequestError as exc:
            error_seen = True
            terminal_error_code = exc.terminal_code
            terminal_outcome = "partial" if assistant_chars else "error"
            logger.warning("API request rejected requestId={} runId={} code={}", request_id, run_id, exc.code)
            if not error_sent:
                error_sent = True
                yield render_sse(
                    "error",
                    correlated_data(
                        {
                            "code": exc.terminal_code,
                            "detail": exc.code,
                            "retryable": False,
                            "outcome": terminal_outcome,
                            "type": "error",
                        }
                    ),
                )
        except ContextBuildError as exc:
            error_seen = True
            terminal_error_code = "CONTEXT_BUILD_FAILED"
            terminal_outcome = "error"
            logger.warning(
                "Context template build failed requestId={} runId={} errorType={}",
                request_id,
                run_id,
                type(exc).__name__,
                exc_info=True,
            )
            if not error_sent:
                error_sent = True
                yield render_sse(
                    "error",
                    correlated_data(
                        {
                            "code": terminal_error_code,
                            "detail": "Context template snapshot is invalid",
                            "retryable": False,
                            "outcome": terminal_outcome,
                            "type": "error",
                        }
                    ),
                )
        except Exception as exc:
            error_seen = True
            terminal_error_code, error_detail, retryable = _classify_llm_exception(exc)
            terminal_outcome = (
                "ambiguous"
                if llm_request_started and terminal_error_code in {LLM_PROVIDER_UNREACHABLE, "AGENT_STREAM_FAILED"}
                else "partial"
                if assistant_chars > 0
                else "error"
            )
            logger.error(
                "[LIFECYCLE] service=agent event=chat_stream_failed requestId={} sessionId={} workspaceId={} runId={} errorCode={} errorType={}",
                request_id,
                session_id,
                workspace_id,
                run_id,
                terminal_error_code,
                type(exc).__name__,
            )
            if not error_sent:
                error_sent = True
                yield render_sse(
                    "error",
                    correlated_data(
                        {
                            "code": terminal_error_code,
                            "detail": error_detail,
                            "retryable": retryable,
                            "outcome": terminal_outcome,
                            "type": "error",
                        }
                    ),
                )
        finally:
            # Always drop the cancel handle when the run body ends (terminal,
            # abort, or client disconnect) so later cancels report unknown.
            run_cancel_registry.unregister(run_id)
            await _close_guidance_consumer(guidance_consumer)

        if not terminal_sent:
            terminal_sent = True
            if not error_seen:
                terminal_outcome = "ambiguous"
            done_data: dict[str, Any] = {
                "type": "done",
                "synthetic": True,
                "outcome": terminal_outcome,
            }
            if error_seen and terminal_error_code:
                done_data["errorCode"] = terminal_error_code
            if inbound_truncation is not None:
                done_data["agentContextTruncation"] = inbound_truncation.to_wire()
            yield render_sse("done", correlated_data(done_data))

        logger.info(
            "[LIFECYCLE] service=agent event=chat_stream_finished requestId={} sessionId={} workspaceId={} runId={} tokenCount={} assistantChars={} outcome={}",
            request_id,
            session_id,
            workspace_id,
            run_id,
            token_count,
            assistant_chars,
            terminal_outcome,
        )

    return StreamingResponse(event_stream(), media_type="text/event-stream")


__all__ = ["router", "_rag_config_defaults", "problem_details"]
