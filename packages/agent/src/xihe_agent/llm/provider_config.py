"""Offline provider defaults, profile/modelParams parsing, fallback credentials.

Split out of `llm/base.py` (task-1268) so the `LLMConfig` model and the
provider-defaults table no longer cohabit one module. Behavior moved verbatim;
`llm.base` re-exports every public name below so existing imports stay valid.
"""

import json
import math
import os
from collections.abc import Mapping
from typing import Any, cast

from loguru import logger

ProviderName = str

# PLAN-0307 decisions #21/#39: the config table holds no provider credentials.
# These env keys are the offline fallback (dev / CP unavailable); the normal
# credential path is the per-run provider connection lease issued by CP.
ENV_PROVIDER_KEY_MAP: dict[str, str] = {
    "deepseek": "XIHE_DEEPSEEK_API_KEY",
    "openai": "XIHE_OPENAI_API_KEY",
    "anthropic": "XIHE_ANTHROPIC_API_KEY",
    "xiaomi": "XIHE_XIAOMI_API_KEY",
    "dashscope": "XIHE_DASHSCOPE_API_KEY",
}


def env_api_key(provider: str) -> str:
    """Offline fallback credential lookup (PLAN-0307 decision #21)."""
    return os.getenv(ENV_PROVIDER_KEY_MAP.get(provider, ""), "") or ""


def parse_llm_profile(raw: str | None) -> dict[str, str] | None:
    """Parse the whole `model-config` profile unit (PLAN-0504).

    Returns the validated ``{providerId, connectionKey, model}`` unit, or
    ``None`` when absent/blank/malformed. A malformed stored value degrades to
    "no profile" (readiness is fail-closed and the per-run path never depends
    on this identity), with a warning that never includes the raw value.
    """
    if raw is None or not raw.strip():
        return None
    try:
        parsed = json.loads(raw)
    except (TypeError, ValueError):
        logger.warning("model-config profile is not valid JSON; treating as absent")
        return None
    if not isinstance(parsed, dict):
        logger.warning("model-config profile is not an object; treating as absent")
        return None
    provider_id = parsed.get("providerId")
    connection_key = parsed.get("connectionKey")
    model = parsed.get("model")
    if not (
        isinstance(provider_id, str)
        and provider_id.strip()
        and isinstance(connection_key, str)
        and connection_key.strip()
        and isinstance(model, str)
        and model.strip()
    ):
        logger.warning("model-config profile is incomplete; treating as absent")
        return None
    return {"providerId": provider_id, "connectionKey": connection_key, "model": model}


def parse_model_params(entries: Mapping[str, str], model: str) -> dict[str, float | int] | None:
    """Resolve this model's sampling overrides from the `modelParams` layer map (PLAN-0523).

    `modelParams` is a layer-scoped ``Record<模型名, {maxTokens?, temperature?, timeout?}>``
    (decisions #9/#12/#14): whole-domain replacement at the writing layer, looked up
    here per run by bare model name. Returns only schema-valid keys (positive
    ``maxTokens``/``timeout``, finite ``temperature``); returns ``None`` when the map
    is absent, the model has no entry, or no valid key remains — callers then keep
    API/template defaults. Malformed stored values degrade to "no overrides" with a
    warning that never includes the raw value.
    """
    raw = entries.get("modelParams")
    if raw is None or not raw.strip():
        return None
    try:
        parsed = json.loads(raw)
    except (TypeError, ValueError):
        logger.warning("model-config modelParams is not valid JSON; ignoring")
        return None
    if not isinstance(parsed, dict):
        logger.warning("model-config modelParams is not an object; ignoring")
        return None
    candidates = (model, model.split("/", 1)[1] if "/" in model else None)
    entry: Any = None
    for candidate in candidates:
        if candidate and isinstance(parsed.get(candidate), dict):
            entry = parsed[candidate]
            break
    if entry is None:
        return None
    overrides: dict[str, float | int] = {}
    max_tokens = entry.get("maxTokens")
    if isinstance(max_tokens, int) and not isinstance(max_tokens, bool) and max_tokens > 0:
        overrides["maxTokens"] = max_tokens
    temperature = entry.get("temperature")
    if isinstance(temperature, (int, float)) and not isinstance(temperature, bool) and math.isfinite(temperature):
        overrides["temperature"] = float(temperature)
    timeout = entry.get("timeout")
    if isinstance(timeout, (int, float)) and not isinstance(timeout, bool) and math.isfinite(timeout) and timeout > 0:
        overrides["timeout"] = float(timeout)
    return overrides or None


def resolve_provider_base_url(provider: str, fallback: str | None = "") -> str | None:
    """PLAN-0504 decision #9: env-only endpoint precedence.

    The `model-config` config domain no longer carries base URLs, so the
    precedence collapses to ``XIHE_API_BASE`` > caller fallback. Runtime chat
    requests take their endpoint from the connection grant; this helper only
    serves the offline/fallback registry (model-directory probing).
    """
    return os.getenv("XIHE_API_BASE", "") or fallback


def fallback_provider_configs() -> dict[str, dict[str, Any]]:
    """Offline provider registry: env keys + env-only endpoint (decision #9).

    Providers without an env fallback key are absent — under BYOK (decision
    #37) per-run credentials arrive through the provider connection lease.
    The model stays empty (decision #9): this path only probes the model
    directory and never picks a default model.
    """
    registry: dict[str, dict[str, Any]] = {}
    for provider, env_name in ENV_PROVIDER_KEY_MAP.items():
        api_key = os.getenv(env_name, "")
        if not api_key:
            continue
        base_url = resolve_provider_base_url(provider, default_api_base(provider))
        registry[provider] = {
            "provider": provider,
            "apiKey": api_key,
            "baseUrl": base_url,
            "model": "",
        }
    return registry


# PLAN-0531 decision #3: this table is the **single** product-default
# definition. Two fields, two different lifecycles:
#   - ``model`` is a product default and is consumed **exclusively** by
#     :meth:`LLMConfig.from_env` (offline / dev path). :meth:`from_entries`
#     must never read it — the runtime identity comes from the
#     ``model-config.profile`` unit (PLAN-0504, decision #10).
#   - ``api_base`` is an env-only fallback consumed by both paths.
# Adding/renaming a provider default must not require editing any other file.
PROVIDER_DEFAULTS: dict[str, dict[str, Any]] = {
    "deepseek": {
        "api_base": "https://api.deepseek.com/v1",
        "model": "deepseek-flash",
    },
    "openai": {
        "api_base": "https://api.openai.com/v1",
        "model": "gpt-4o",
    },
    "anthropic": {
        "api_base": "https://api.anthropic.com/v1",
        "model": "claude-sonnet-4-20250514",
    },
    "xiaomi": {
        "api_base": "https://api.xiaomimimo.com/v1",
        "model": "mimo-v2.6-flash",
    },
    "dashscope": {
        "api_base": "https://dashscope.aliyuncs.com/compatible-mode/v1",
        "model": "",
    },
    "ollama": {
        "api_base": "http://localhost:11434/v1",
        "model": "llama3",
    },
    "mock": {},
}


def default_api_base(provider: str) -> str:
    """Single source of truth for code-default provider endpoints."""
    return str(PROVIDER_DEFAULTS.get(provider, {}).get("api_base", ""))


def _provider_for_model(model_id: str) -> str:
    model_lower = model_id.lower()
    if "mimo" in model_lower or "xiaomi" in model_lower:
        return "xiaomi"
    if model_lower.startswith("deepseek"):
        return "deepseek"
    if any(kw in model_lower for kw in ("gpt", "o1", "o3")):
        return "openai"
    if any(kw in model_lower for kw in ("claude", "anthropic")):
        return "anthropic"
    if any(kw in model_lower for kw in ("llama", "mistral", "qwen", "gemma")):
        return "ollama"
    return cast(ProviderName, os.getenv("XIHE_LLM_PROVIDER", "deepseek") or "deepseek")
