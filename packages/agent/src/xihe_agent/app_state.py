"""Agent process-wide singletons, env constants, and shared helpers.

PLAN-0473 M1 (spec/agent-module-boundaries.md): `main.py` narrows to the app
composition root; the module-level runtime objects (clients, tools, cancel
registry, RAG components, readiness/config state) and the pure helpers shared
by route modules live here. Ownership and refresh semantics are moved verbatim;
`reload_runtime_config` in `main.py` keeps swapping these module globals
atomically (design §行为不变量).
"""

import asyncio
import os
from typing import Any
from uuid import uuid4

from loguru import logger

from xihe_agent.adapters.approval_tool import ApprovalTool
from xihe_agent.adapters.user_question_tool import UserQuestionTool
from xihe_agent.cancel_registry import RunCancelRegistry
from xihe_agent.config_client import ConfigClient, SyncReport
from xihe_agent.config_snapshot import (
    ConfigSnapshotUnavailableError,
    RunConfigResolver,
    RunConfigSnapshot,
)
from xihe_agent.context import (
    CPContextServiceClient,
    CPEventStoreClient,
    CrashRecovery,
    EventSourcedContextProvider,
)
from xihe_agent.llm.base import (
    LLMConfig,
    LLMRouteConfigError,
    create_llm,
)
from xihe_agent.llm.error_classification import (
    LLM_CREDENTIALS_INVALID,
    LLM_NOT_CONFIGURED,
    LLM_PROVIDER_UNREACHABLE,
    LLM_REQUEST_REJECTED,
    classify_provider_exception,
)
from xihe_agent.llm.models import _models_router
from xihe_agent.llm.token_counter import TokenCounter
from xihe_agent.mcp_shards import (
    CP_API_TOKEN,
    CP_URL,
    MCP_RETRY_INTERVAL,
    MCP_URL,
    McpCompatView,
    McpShard,
    McpShardNotFoundError,
    ShardedMcpRegistry,
    approval_tool,
    get_int_env,
    resolve_cp_url,  # noqa: F401  re-exported (test seam + route modules)
)
from xihe_agent.rag import VectorStore  # noqa: F401  (test seam; request-scoped since PLAN-0485)
from xihe_agent.run_overrides import (
    _log_token_usage,
    _merge_run_domain,
    _normalize_run_overrides,
    _normalize_tool_timeouts,
    _validate_run_overrides,
)

# task-1335: run-budget / loop-guard / token-estimation helpers moved to
# runtime_limits; re-exported so existing imports and monkeypatch targets
# (app_state._resolve_run_budget, app_state._RUN_BUDGET_KEYS, ...) keep resolving.
from xihe_agent.runtime_limits import (  # noqa: F401 - re-exported
    _LOOP_CEILING_KEYS,
    _LOOP_CODE_DEFAULTS,
    _LOOP_VALUE_KEYS,
    _PROVIDER_AUDIT_KEY,
    _PROVIDER_FINGERPRINT_KEY,
    _RUN_BUDGET_CEILING_KEYS,
    _RUN_BUDGET_CODE_DEFAULTS,
    _RUN_BUDGET_KEYS,
    _content_length,
    _deserialize_messages,
    _estimate_input_tokens,
    _estimate_native_body_tokens,
    _model_window_tokens,
    _parse_budget_int,
    _parse_loop_int,
    _resolve_loop_guard,
    _resolve_provider_audit_tier,
    _resolve_provider_fingerprint_enabled,
    _resolve_run_budget,
    _to_langchain_messages,
)
from xihe_agent.tools import GenerateImageAgentTool, GenerateImageTool, ProviderManager

# Re-exported so the route modules (and tests that patched `main.create_llm`
# pre-split) keep the late-bound provider-construction semantics.
__all__ = [
    "create_llm",
    "CP_API_TOKEN",
    "CP_URL",
    "MCP_RETRY_INTERVAL",
    "MCP_URL",
    "PG_DSN",
    "AGENT_HOST",
    "AGENT_PORT",
    "AGENT_USER_NAME",
    "SyncReport",
    "ConfigSnapshotUnavailableError",
    "RunConfigResolver",
    "RunConfigSnapshot",
    "run_config_resolver",
    "approval_tool",
    "user_question_tool",
    "legacy_approval_tool",
    "mcp_manager",
    "mcp_shard_registry",
    "McpCompatView",
    "McpShard",
    "McpShardNotFoundError",
    "ShardedMcpRegistry",
    "config_client",
    "llm_config",
    "image_provider_manager",
    "generate_image_tool",
    "legacy_generate_image_tool",
    "cp_context_service_client",
    "cp_event_store_client",
    "context_provider",
    "crash_recovery",
    "run_cancel_registry",
    "_agent_status",
    "_llm_ready",
    "_llm_verified_at",
    "_runtime_config_revision",
    "_model_catalog",
    "get_model_catalog",
    "_runtime_refresh_lock",
    "_instance_id",
    "embedding_model",
    "embedding_enabled",
    "shared_pg_engine",
    "_token_counter",
    "get_env",
    "get_int_env",
    "_parse_recover_session_ids",
    "_log_token_usage",
    "_derive_llm_ready",
    "_llm_readiness_error_code",
    "_has_instance_fallback_credentials",
    "_validate_run_overrides",
    "_normalize_run_overrides",
    "_normalize_tool_timeouts",
    "_merge_run_domain",
    "_classify_llm_exception",
    "_enrich_with_rag_context",
    "_get_mcp_tools",
    "_get_tools_for_mode",
    "get_llm_initialization_status",
    "_refresh_embedding_config",
    "_resolve_policy_for_model",
    "_resolve_run_budget",
    "_resolve_loop_guard",
    "_model_window_tokens",
    "_estimate_input_tokens",
    "_estimate_native_body_tokens",
    "_content_length",
    "_deserialize_messages",
    "_to_langchain_messages",
    "_token_counter",
]


def get_env(name: str) -> str | None:
    value = os.getenv(name)
    if value is None or value == "":
        return None
    return value


AGENT_HOST = get_env("XIHE_AGENT_HOST") or "0.0.0.0"
AGENT_PORT = get_int_env("XIHE_AGENT_PORT", 12632)
def _parse_recover_session_ids() -> list[str]:
    raw = get_env("XIHE_RECOVER_SESSION_IDS") or ""
    return [s.strip() for s in raw.split(",") if s.strip()]


# PLAN-0660 M5-C (T5.14): the ask_user primitive is a sibling singleton, never the approval
# waiter — the two tools keep separate pending maps and separate event types.
user_question_tool = UserQuestionTool()


# PLAN-0588: one MCP tool context per workspace (replaces the process-bound
# singleton). `mcp_manager` stays as the read-only compatibility view.
mcp_shard_registry = ShardedMcpRegistry()
mcp_manager = McpCompatView(mcp_shard_registry)
legacy_approval_tool = ApprovalTool()
config_client = ConfigClient(
    cp_url=CP_URL,
    api_token=CP_API_TOKEN,
    workspace_id=get_env("XIHE_WORKSPACE_ID"),
)
# PLAN-0590: per-run `(workspaceId, userId)` config snapshots (spec §4). The
# process-bound ConfigClient above stays for instance/readiness consumers only.
run_config_resolver = RunConfigResolver(config_client)
_models_router.bind(config_client)

llm_config = LLMConfig.from_config_client(config_client)
image_provider_manager = ProviderManager.from_env(config_client.get("llm-provider", "imageProvider"))
generate_image_tool = GenerateImageAgentTool(provider_manager=image_provider_manager)
legacy_generate_image_tool = GenerateImageTool(provider_manager=image_provider_manager)

cp_context_service_client = CPContextServiceClient(base_url=CP_URL, api_token=CP_API_TOKEN)
cp_event_store_client = CPEventStoreClient(base_url=CP_URL, api_token=CP_API_TOKEN)
context_provider = EventSourcedContextProvider(cp_context_service_client)
crash_recovery = CrashRecovery(cp_event_store_client)

# PLAN-290 M0.3: active-run cancel registry shared by /chat stream and
# POST /internal/v1/agent/runs/{runId}/cancel (CP forwards from chat cancel).
run_cancel_registry = RunCancelRegistry()

# RAG
PG_DSN = get_env("XIHE_PG_DSN") or "postgresql+psycopg://xihe:@localhost:12634/xihe"
embedding_model: str | None = None
embedding_enabled = False
# PLAN-0485: the process shares only the DB engine/pool. Embedding adapters,
# credential grants and per-profile stores are request-scoped; the legacy
# global credential-bound singleton is retired from RAG routes (T3.1).
_shared_engine: Any = None


def _async_pg_dsn(dsn: str) -> str:
    """Force an asyncpg driver for the async RAG engine.

    The process DSN may use psycopg (sync runtime paths); psycopg async cannot
    run on the Windows ProactorEventLoop, so the async RAG engine always uses
    asyncpg regardless of the incoming driver.
    """
    for prefix in ("postgresql+psycopg://", "postgresql+psycopg2://"):
        if dsn.startswith(prefix):
            return "postgresql+asyncpg://" + dsn[len(prefix):]
    if dsn.startswith("postgresql://"):
        return "postgresql+asyncpg://" + dsn[len("postgresql://"):]
    return dsn


def shared_pg_engine() -> Any:
    """Process-shared SQLAlchemy async engine/pool for RAG stores."""
    global _shared_engine
    if _shared_engine is None:
        from sqlalchemy.ext.asyncio import create_async_engine

        _shared_engine = create_async_engine(_async_pg_dsn(PG_DSN))
    return _shared_engine


def _refresh_embedding_config() -> None:
    global embedding_model
    global embedding_enabled

    embedding_model = config_client.get("embedding", "profile")
    # The embedding domain now carries only the whole-profile unit; the legacy
    # free-text model/dimensions keys no longer exist. The process-global
    # adapter no longer performs provider I/O for RAG routes; a scoped probe
    # remains for lifecycle gating only (no credential held).
    embedding_enabled = bool(embedding_model)


_refresh_embedding_config()

_token_counter = TokenCounter()

AGENT_USER_NAME = config_client.get("agent-profile", "userName") or "User"
_agent_status: str = "starting"  # starting | ok | degraded
_llm_ready: str = "unknown"
_llm_verified_at: str | None = None
_runtime_config_revision: str = ""
_model_catalog: dict[str, Any] = {"models": {}, "providers": {}, "configRevision": ""}
_runtime_refresh_lock = asyncio.Lock()
_instance_id: str = str(uuid4())


def _derive_llm_ready(
    report: SyncReport,
    catalog: dict[str, Any],
    config: LLMConfig,
) -> tuple[str, str | None]:
    llm_domain = report["domains"].get("llm-provider")
    required_status: str = llm_domain["status"] if llm_domain else "unknown"
    if required_status in {"unreachable", "unauthorized", "invalid_response"}:
        return "unknown", None
    # task-925 fake-green guard: a reachable CP that answers `source=default`
    # supplied no business config. Reporting ready here would let CP gate chat on
    # a provider/model that only exist as code defaults — the readiness answer
    # must stay degraded until the domain is actually configured.
    if llm_domain and llm_domain.get("source") in (None, "", "default"):
        return "missing_credentials", None
    if not config.provider:
        # PLAN-0504 decision #10: no profile (and no explicit env identity) —
        # no implicit default. Readiness fails closed and maps to
        # LLM_NOT_CONFIGURED via _llm_readiness_error_code.
        return "missing_credentials", None
    if config.provider == "mock":
        return "ready", None

    provider_info = catalog.get("providers", {}).get(config.provider)
    if not isinstance(provider_info, dict):
        # PLAN-0307 T2.13: no instance-level fallback credential for this
        # provider (BYOK, decision #37). Credential readiness is per-run via the
        # provider connection lease and is enforced at /internal/v1/agent/chat;
        # service readiness itself must not depend on instance keys.
        return "ready", None

    provider_status = provider_info.get("status")
    if provider_status == "missing_credentials":
        # Defensive contract mapping (review 2026-09-12): current catalog
        # sources only emit keyed providers, so this status is not produced by
        # the present call chain. It stays because `missing_credentials` is part
        # of the documented llmReady contract (AGENTS.md) and keeps cross-version
        # / remote catalog sources compatible.
        return "missing_credentials", None
    if provider_status == "invalid_credentials":
        return "invalid_credentials", None
    if provider_status == "unreachable":
        return "unreachable", None
    if provider_status == "invalid_response":
        return "model_unavailable", None
    if provider_status != "ready":
        return "unknown", None

    model_entries = provider_info.get("models", [])
    model_names = {
        item.get("name") for item in model_entries if isinstance(item, dict) and isinstance(item.get("name"), str)
    }
    chat_models = {
        item.get("name")
        for item in model_entries
        if isinstance(item, dict) and item.get("capabilities", {}).get("chat") is True
    }
    if config.model and config.model not in model_names:
        return "model_unavailable", provider_info.get("verifiedAt")
    if config.model and config.model not in chat_models:
        return "model_unavailable", provider_info.get("verifiedAt")
    return "ready", provider_info.get("verifiedAt")


def _llm_readiness_error_code(readiness: str) -> str:
    # `missing_credentials` is retained as a defensive/contract mapping (see
    # `_derive_llm_ready`); the live per-run gap is reported by the
    # LLM_NOT_CONFIGURED response inside `/chat`.
    return {
        "missing_credentials": LLM_NOT_CONFIGURED,
        "invalid_credentials": LLM_CREDENTIALS_INVALID,
        "unreachable": LLM_PROVIDER_UNREACHABLE,
        "model_unavailable": "LLM_MODEL_UNAVAILABLE",
    }.get(readiness, "AGENT_UNAVAILABLE")


def _has_instance_fallback_credentials(config: LLMConfig) -> bool:
    """True when a keyless run can still call the provider (mock or env key)."""
    return config.provider == "mock" or bool(config.api_key)


def get_model_catalog() -> dict[str, Any]:
    """Current runtime model catalog.

    `main.reload_runtime_config` hot-swaps the catalog by rebinding the module
    attribute (`state._model_catalog = staged_catalog`). Callers must read it
    through this accessor; a top-level `from app_state import _model_catalog`
    would keep the initial empty snapshot forever and reject every
    cross-provider Chat with LLM_MODEL_UNAVAILABLE.
    """
    return _model_catalog


def _classify_llm_exception(error: Exception) -> tuple[str, str, bool]:
    """Map provider failures to safe, stable client-facing error semantics.

    task-27/Q-45: the mapping itself is the shared table in
    ``xihe_agent.llm.error_classification``. This provider-direct bypass (judge / worker /
    summarize) used to carry its own hand-written chain, so a provider overflow
    reported here could never become CONTEXT_OVERFLOW while the raw-httpx sender
    reported something else for the same body. Only the exception object is read
    here; the decision is shared, one implementation.
    """
    provider_status = getattr(error, "status_code", None)
    if not isinstance(provider_status, int):
        provider_status = getattr(getattr(error, "response", None), "status_code", None)
    error_type = "LLMRouteConfigError" if isinstance(error, LLMRouteConfigError) else type(error).__name__
    failure = classify_provider_exception(
        status_code=provider_status if isinstance(provider_status, int) else None,
        message=str(error),
        error_type=error_type,
    )
    if failure.code == LLM_REQUEST_REJECTED:
        # Provider detail can echo prompt data or credentials. Keep only the
        # classification and exception type in diagnostics.
        logger.error("[LLM] provider rejected the request errorType={}", type(error).__name__)
    # LLM_BASE_URL_MISSING keeps carrying the route error text (it names the
    # resolved route, not the provider payload).
    detail = failure.detail if failure.detail is not None else str(error)
    return failure.code, detail, failure.retryable


async def _enrich_with_rag_context(content: str, instructions: str) -> str:
    """Chat-time RAG handoff (PLAN-0485/0416 boundary).

    The Agent must not fall back to a global adapter: without a per-Run
    embeddingProfile + embeddingCredentialLease from the CP internal chat
    request there is no profile to partition by, so enrichment is skipped.
    PLAN-0416 T3.1: retrieved context must never fill the authority slot -
    returned instructions are the CP-owned baseline, passed through unchanged;
    RAG context belongs in its own ``xh.rag_context`` slot (PLAN-0416 M1).
    """
    if not embedding_enabled:
        return instructions
    logger.debug("RAG enrichment skipped: chat-time query handoff is owned by PLAN-0416")
    return instructions


async def _get_mcp_tools(workspace_id: str | None) -> list[Any]:
    """Load the MCP tools of the run's own workspace shard (PLAN-0588 I2)."""
    if not workspace_id:
        return []

    try:
        shard = await mcp_shard_registry.get_or_create(workspace_id)
    except Exception as e:
        logger.warning(
            "[LIFECYCLE] service=agent event=mcp_request_init_failed workspaceId={} error={}",
            workspace_id,
            e,
        )
        raise RuntimeError("MCP workspace initialization failed") from e
    return shard.manager.tools


async def _get_tools_for_mode(tool_mode: str, workspace_id: str | None) -> list[Any]:
    """Keep the pure chat path free of MCP discovery and tool construction."""
    if tool_mode == "none":
        return []
    if tool_mode == "workspace" and not workspace_id:
        raise RuntimeError("workspaceId is required for workspace tool mode")
    return await _get_mcp_tools(workspace_id)


def get_llm_initialization_status() -> dict[str, Any]:
    return {
        "provider": llm_config.provider,
        "model": llm_config.model,
        # Readiness-derived (PLAN-0307 T2.13): credentials are per-run leases
        # under BYOK, so status must not inspect the instance API key.
        "configured": _llm_ready == "ready",
        "readiness": _llm_ready,
        "configRevision": _runtime_config_revision,
        "verifiedAt": _llm_verified_at,
    }


def _resolve_policy_for_model(
    model: str | None,
    snapshot: RunConfigSnapshot,
    user_overrides: dict[str, dict[str, str]] | None = None,
    workspace_overrides: dict[str, dict[str, str]] | None = None,
):
    """PLAN-0341 T1.6 / PLAN-0590: effective context-policy for this run."""
    from xihe_agent.context_policy import resolve_context_policy

    entries = snapshot.merge("context-policy", user_overrides, workspace_overrides)
    policy = resolve_context_policy(model, entries)
    logger.info(
        "[LIFECYCLE] service=agent event=context_policy_resolved workspaceId={} userId={} model={} source={} maxInputTokens={} pruneWindowChars={} recoveryBand={}",
        snapshot.workspace_id or "none",
        snapshot.user_id or "none",
        model,
        policy.source,
        policy.max_input_tokens,
        policy.prune_window_chars,
        policy.recovery_band,
    )
    return policy


