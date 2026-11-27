import json
import re
from datetime import UTC, datetime
from typing import Any

import httpx
from fastapi import APIRouter, Depends, HTTPException, Request
from loguru import logger

from xihe_agent.llm.base import fallback_provider_configs
from xihe_agent.llm.error_classification import (
    LLM_CREDENTIALS_INVALID,
    LLM_NOT_CONFIGURED,
    LLM_PROVIDER_UNREACHABLE,
)
from xihe_agent.service_token import resolve_service_token

router = APIRouter()


def verify_service_token(request: Request) -> None:
    expected = resolve_service_token()
    if request.headers.get("Authorization") != f"Bearer {expected}":
        raise HTTPException(status_code=401, detail="Authorization required")


class _ModelsRouter:
    """Router for /v1/models endpoint, lazily bound to provider client."""

    def __init__(self):
        self.config_client = None

    def bind(self, config_client: Any) -> None:
        self.config_client = config_client


_models_router = _ModelsRouter()


def _now_iso() -> str:
    return datetime.now(UTC).isoformat().replace("+00:00", "Z")


def _context_policy_max_input(entries: dict[str, Any], model_id: str) -> int | None:
    """``maxInputTokens`` for ``model_id`` from the CP ``context-policy`` domain.

    Resolution matches ``ContextService.resolveWindowTokens`` and
    ``RunConfigSnapshot``/``context_policy.resolve_context_policy``:
    ``models.<model>.maxInputTokens`` → ``defaults.maxInputTokens``. Entries are
    JSON text (ConfigService storage contract), so each leaf is parsed as JSON.
    """

    def _leaf(key: str) -> dict[str, Any]:
        raw = entries.get(key)
        if not isinstance(raw, str) or not raw.strip():
            return {}
        try:
            parsed = json.loads(raw)
        except ValueError:
            return {}
        return parsed if isinstance(parsed, dict) else {}

    def _positive(value: Any) -> int | None:
        if isinstance(value, (int, float)) and not isinstance(value, bool) and int(value) > 0:
            return int(value)
        return None

    model_cfg = _leaf("models").get(model_id)
    if isinstance(model_cfg, dict):
        resolved = _positive(model_cfg.get("maxInputTokens"))
        if resolved is not None:
            return resolved
    return _positive(_leaf("defaults").get("maxInputTokens"))


def model_info(model_id: str) -> dict[str, Any]:
    """Model metadata for ``model_id`` from the one source CP owns (task-1290).

    Source: CP's ``context-policy`` domain — the same key ``ContextService`` uses
    for the run window, so the catalog and the run cannot disagree. An unknown
    model yields ``{}``: callers keep their conservative default instead of a
    guessed window or price.

    What is deliberately NOT here (and must not come back): the retired bundled
    SDK cost table, and the ``llm-provider.models`` map this used to read.
    ``V13__config_legacy_key_cleanup.sql`` deleted that key and
    ``config-schemas/llm-provider.json`` rejects it (``additionalProperties:
    false``), so the read could never return data — a second, empty source. Prices
    live in CP's ``pricing`` domain, consumed by ``UsageCostMapper``; the Agent
    only forwards the usage key and never computes a cost.
    """
    record: dict[str, Any] = {}
    catalog = getattr(_models_router.config_client, "effective_entries", None)
    entries: dict[str, Any] = {}
    if callable(catalog):
        try:
            domain = catalog().get("context-policy", {}) or {}
        except Exception:
            domain = {}
        if isinstance(domain, dict):
            entries = domain
    max_input = _context_policy_max_input(entries, model_id)
    if max_input is not None:
        record["max_input_tokens"] = max_input
    return record


def _model_capabilities(_provider: str, model_id: str) -> dict[str, bool]:
    # PLAN-0364 M4: only `chat` is derived here. Model-level `vision`/`tools` are
    # no longer guessed (they were hardcoded False yet read as authoritative);
    # provider-level capability display comes from the CP catalog `supports`.
    # The connection Catalog, rather than a provider allowlist, remains the
    # authority for which adapters are enabled; keep the conservative suffix
    # exclusions for endpoints that are clearly not chat models.
    # BL-95 / PLAN-0718: match the asr/tts segment anywhere at the tail --
    # plain -asr/-tts and variants such as -tts-voiceclone / -asr-realtime /
    # _tts_v2. A plain -chat or a bare model id must stay chat-capable.
    chat = not bool(re.search(r"(?:-|_)(?:asr|tts)(?:[-_].*)?$", model_id, re.IGNORECASE))
    return {"chat": chat}


# PLAN-0523 T1.1: conservative image-model name fallback for models without
# catalog metadata (the name pattern is the only signal we own).
_IMAGE_MODEL_PATTERN = re.compile(
    r"(?:^|[-_])(?:dall[-_]?e|image|imagen|flux|sdxl|kolors|midjourney)",
    re.IGNORECASE,
)


def _model_record(provider_id: str, model_id: str) -> dict[str, Any]:
    """Build one catalog model record (PLAN-0523 T1.1, additive).

    Only two metadata facts have a source we own (task-1290): the configured
    context window (CP ``context-policy``) and the image capability (the name
    fallback below, PLAN-0523 decision). Modalities, max-output and pricing were
    derived from the retired SDK cost table via a ``llm-provider.models`` key CP
    rejects, i.e. from nothing; they are gone on purpose (D-1953) rather than
    kept as a dead second source. Unknown models carry no metadata and the UI
    renders 未知.
    """
    record: dict[str, Any] = {
        "name": model_id,
        "capabilities": {
            **_model_capabilities(provider_id, model_id),
            "image": bool(_IMAGE_MODEL_PATTERN.search(model_id)),
        },
    }
    try:
        info = model_info(model_id)
    except Exception:
        info = {}
    context = info.get("max_input_tokens") if isinstance(info, dict) else None
    if isinstance(context, int) and not isinstance(context, bool) and context > 0:
        record["contextWindowTokens"] = context
    return record


async def fetch_model_catalog(config_client: Any) -> dict[str, Any]:
    """Fetch provider models while preserving actionable status semantics."""
    if config_client is None:
        return {"models": {}, "providers": {}, "configRevision": ""}

    providers = fallback_provider_configs()
    results: dict[str, list[str]] = {}
    provider_catalog: dict[str, dict[str, Any]] = {}
    async with httpx.AsyncClient() as client:
        for provider_id, cfg in providers.items():
            api_key = cfg.get("apiKey") or cfg.get("api_key", "")
            base_url = (cfg.get("baseUrl") or cfg.get("base_url", "")).rstrip("/")
            if not api_key:
                results[provider_id] = []
                provider_catalog[provider_id] = {
                    "status": "missing_credentials",
                    "reasonCode": LLM_NOT_CONFIGURED,
                    "models": [],
                    "verifiedAt": None,
                    "configRevision": config_client.config_revision,
                }
                continue

            status = "ready"
            reason_code = None
            models: list[dict[str, Any]] = []
            try:
                resp = await client.get(
                    f"{base_url}/models",
                    headers={"Authorization": f"Bearer {api_key}"},
                    timeout=5,
                )
                if resp.status_code in (401, 403):
                    status = "invalid_credentials"
                    reason_code = LLM_CREDENTIALS_INVALID
                elif resp.status_code >= 400:
                    status = "unreachable"
                    reason_code = LLM_PROVIDER_UNREACHABLE
                else:
                    data = resp.json()
                    raw_models = data.get("data") if isinstance(data, dict) else None
                    if not isinstance(raw_models, list):
                        status = "invalid_response"
                        reason_code = "LLM_MODEL_CATALOG_INVALID"
                    else:
                        model_ids: list[str] = []
                        for item in raw_models:
                            model_id = item.get("id") if isinstance(item, dict) else None
                            if isinstance(model_id, str) and model_id:
                                model_ids.append(model_id)
                        if len(model_ids) != len(raw_models):
                            status = "invalid_response"
                            reason_code = "LLM_MODEL_CATALOG_INVALID"
                        else:
                            results[provider_id] = model_ids
                            models = [
                                _model_record(provider_id, model_id)
                                for model_id in model_ids
                            ]
            except httpx.TimeoutException:
                status = "unreachable"
                reason_code = "LLM_PROVIDER_TIMEOUT"
            except Exception as exc:
                logger.warning(
                    "Failed to fetch models from provider={} status=unreachable error={}",
                    provider_id,
                    exc,
                )
                status = "unreachable"
                reason_code = LLM_PROVIDER_UNREACHABLE

            results.setdefault(provider_id, [])
            provider_catalog[provider_id] = {
                "status": status,
                "reasonCode": reason_code,
                "models": models,
                "verifiedAt": _now_iso() if status == "ready" else None,
                "configRevision": config_client.config_revision,
            }
            logger.info(
                "Model catalog provider={} status={} modelCount={} reasonCode={}",
                provider_id,
                status,
                len(models),
                reason_code or "none",
            )

    return {
        "models": results,
        "providers": provider_catalog,
        "configRevision": config_client.config_revision,
    }


async def fetch_connection_catalog(
    config_client: Any,
    connections: list[dict[str, Any]],
) -> dict[str, Any]:
    """Fetch a user-scoped catalog using CP-issued credential leases.

    Model identity is concrete connectionId + modelId. The envelope shape stays
    {models, providers, configRevision}; maps are keyed by connectionId so two
    connections of the same provider remain separate.
    """
    results: dict[str, list[str]] = {}
    provider_catalog: dict[str, dict[str, Any]] = {}
    async with httpx.AsyncClient() as client:
        for descriptor in connections:
            provider_id = str(descriptor.get("providerId", ""))
            connection_id = str(descriptor.get("connectionId", ""))
            connection_key = str(descriptor.get("connectionKey", ""))
            api_type_id = str(descriptor.get("apiTypeId", ""))
            api_type_version = int(descriptor.get("apiTypeVersion", 0) or 0)
            operation = str(descriptor.get("operation", ""))
            catalog_key = connection_id
            if not provider_id or not connection_id or catalog_key in provider_catalog:
                continue
            try:
                grant = await config_client.redeem_provider_lease(
                    {
                        "lease": descriptor.get("lease"),
                        "runId": descriptor.get("runId", ""),
                        "providerConnectionId": connection_id,
                        "providerId": provider_id,
                        "model": "*",
                        "connectionRevision": int(descriptor.get("connectionRevision", 0)),
                    }
                )
                status = "ready"
                reason_code = None
                models: list[dict[str, Any]] = []
                manual_models = grant.get("manualModels")
                if grant.get("modelDiscovery") == "manual" and isinstance(manual_models, list):
                    models = [
                        _model_record(provider_id, str(model_id))
                        for model_id in manual_models
                        if isinstance(model_id, str) and model_id
                    ]
                    if not models:
                        status = "invalid_response"
                        reason_code = "LLM_MODEL_CATALOG_INVALID"
                else:
                    api_key = grant.get("apiKey") or ""
                    base_url = str(grant.get("baseUrl") or "").rstrip("/")
                    if not base_url:
                        raise RuntimeError("Provider Base URL is missing")
                    headers = {"Authorization": f"Bearer {api_key}"} if api_key else {}
                    response = await client.get(
                        f"{base_url}/models",
                        headers=headers,
                        timeout=5,
                    )
                    if response.status_code in (401, 403):
                        status = "invalid_credentials"
                        reason_code = LLM_CREDENTIALS_INVALID
                    elif response.status_code >= 400:
                        status = "unreachable"
                        reason_code = LLM_PROVIDER_UNREACHABLE
                    else:
                        data = response.json()
                        raw_models = data.get("data") if isinstance(data, dict) else None
                        if not isinstance(raw_models, list):
                            status = "invalid_response"
                            reason_code = "LLM_MODEL_CATALOG_INVALID"
                        else:
                            for item in raw_models:
                                model_id = item.get("id") if isinstance(item, dict) else None
                                if not isinstance(model_id, str) or not model_id:
                                    status = "invalid_response"
                                    reason_code = "LLM_MODEL_CATALOG_INVALID"
                                    models = []
                                    break
                                models.append(_model_record(provider_id, model_id))
                results[catalog_key] = [model["name"] for model in models]
                provider_catalog[catalog_key] = {
                    "connectionId": connection_id,
                    "connectionKey": connection_key,
                    "providerId": provider_id,
                    "apiTypeId": api_type_id,
                    "apiTypeVersion": api_type_version,
                    "operation": operation,
                    "scope": descriptor.get("scope", "USER"),
                    "displayName": descriptor.get("displayName", provider_id),
                    "status": status,
                    "reasonCode": reason_code,
                    "models": models,
                    "verifiedAt": _now_iso() if status == "ready" else None,
                    "connectionRevision": descriptor.get("connectionRevision"),
                    "configRevision": config_client.config_revision,
                }
            except Exception as exc:
                logger.warning(
                    "Scoped model catalog failed provider={} connectionId={} errorType={}",
                    provider_id,
                    connection_id,
                    type(exc).__name__,
                )
                results[catalog_key] = []
                provider_catalog[catalog_key] = {
                    "connectionId": connection_id,
                    "connectionKey": connection_key,
                    "providerId": provider_id,
                    "apiTypeId": api_type_id,
                    "apiTypeVersion": api_type_version,
                    "operation": operation,
                    "scope": descriptor.get("scope", "USER"),
                    "displayName": descriptor.get("displayName", provider_id),
                    "status": "unreachable",
                    "reasonCode": LLM_PROVIDER_UNREACHABLE,
                    "models": [],
                    "verifiedAt": None,
                    "connectionRevision": descriptor.get("connectionRevision"),
                    "configRevision": config_client.config_revision,
                }
    return {
        "models": results,
        "providers": provider_catalog,
        "configRevision": config_client.config_revision,
    }


@router.get("/internal/v1/agent/models")
async def list_models(_token: None = Depends(verify_service_token)):
    """Proxy to each provider's /v1/models and preserve status semantics."""
    cc = _models_router.config_client
    return await fetch_model_catalog(cc)


@router.post("/internal/v1/agent/models")
async def list_scoped_models(request: Request, _token: None = Depends(verify_service_token)):
    cc = _models_router.config_client
    data = await request.json()
    connections = data.get("connections", []) if isinstance(data, dict) else []
    if not isinstance(connections, list):
        raise HTTPException(status_code=400, detail="connections must be an array")
    return await fetch_connection_catalog(cc, connections)


@router.get("/internal/v1/agent/embedding-models")
async def list_embedding_models(_token: None = Depends(verify_service_token)):
    """List embedding models declared by the configured providers (task-1203).

    The former source was a bundled SDK cost map's ``mode == embedding`` rows. That
    table is gone and there is no CP-side replacement yet (the model-metadata card
    covers it), so the list is now driven by what the operator configured —
    ``embeddingModels`` on an ``llm-provider`` entry. Empty config means empty list:
    we never invent provider/model rows, and callers treat empty as "not available".
    """
    cc = _models_router.config_client
    if cc is None:
        return {"models": []}
    entries: list[dict[str, Any]] = []
    try:
        entries = list(cc.effective_entries().values())
    except Exception:
        entries = []
    result: list[dict[str, Any]] = []
    for entry in entries:
        declared = entry.get("embeddingModels") if isinstance(entry, dict) else None
        if not isinstance(declared, str) or not declared.strip():
            continue
        try:
            parsed = json.loads(declared)
        except ValueError:
            logger.warning("embeddingModels is not valid JSON; skipping entry")
            continue
        if not isinstance(parsed, list):
            continue
        for item in parsed:
            if not isinstance(item, dict) or not item.get("model"):
                continue
            result.append(
                {
                    "model": str(item["model"]),
                    "provider": str(item.get("provider") or ""),
                    "dimensions": item.get("dimensions"),
                }
            )
    return {"models": result}
