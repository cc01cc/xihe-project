import json
import re
from typing import Any


class _ModelsRouter:
    """Catalog router, lazily bound to the process config client."""

    def __init__(self):
        self.config_client = None

    def bind(self, config_client: Any) -> None:
        self.config_client = config_client


_models_router = _ModelsRouter()


def _context_policy_max_input(entries: dict[str, Any], model_id: str) -> int | None:
    """``maxInputTokens`` for ``model_id`` from the CP ``model-config`` domain.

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
    """Model metadata for ``model_id`` from the one source CP owns.

    Source: CP's ``model-config`` domain — the same key ``ContextService`` uses
    for the run window, so the catalog and the run cannot disagree. An unknown
    model yields ``{}``: callers keep their conservative default instead of a
    guessed window or price.

    What is deliberately NOT here (and must not be added back): a bundled
    SDK cost table and the ``model-config.models`` map it would read. The cleanup
    migration deleted that key and ``config-schemas/model-config.json`` rejects it
    (``additionalProperties: false``), so the read could never return data. Prices
    live in CP's ``pricing`` domain, consumed by ``UsageCostMapper``; the Agent
    only forwards the usage key and never computes a cost.
    """
    record: dict[str, Any] = {}
    catalog = getattr(_models_router.config_client, "effective_entries", None)
    entries: dict[str, Any] = {}
    if callable(catalog):
        try:
            domain = catalog().get("model-config", {}) or {}
        except Exception:
            domain = {}
        if isinstance(domain, dict):
            entries = domain
    max_input = _context_policy_max_input(entries, model_id)
    if max_input is not None:
        record["max_input_tokens"] = max_input
    return record


def _model_capabilities(_provider: str, model_id: str) -> dict[str, bool]:
    # Only `chat` is derived here. Model-level `vision`/`tools` are
    # not guessed — a hardcoded False would read as authoritative;
    # provider-level capability display comes from the CP catalog `supports`.
    # The connection Catalog, rather than a provider allowlist, remains the
    # authority for which adapters are enabled; keep the conservative suffix
    # exclusions for endpoints that are clearly not chat models.
    # Match the asr/tts segment anywhere at the tail --
    # plain -asr/-tts and variants such as -tts-voiceclone / -asr-realtime /
    # _tts_v2. A plain -chat or a bare model id must stay chat-capable.
    chat = not bool(re.search(r"(?:-|_)(?:asr|tts)(?:[-_].*)?$", model_id, re.IGNORECASE))
    return {"chat": chat}


# Conservative image-model name fallback for models without
# catalog metadata (the name pattern is the only signal we own).
_IMAGE_MODEL_PATTERN = re.compile(
    r"(?:^|[-_])(?:dall[-_]?e|image|imagen|flux|sdxl|kolors|midjourney)",
    re.IGNORECASE,
)


def _model_record(provider_id: str, model_id: str) -> dict[str, Any]:
    """Build one catalog model record.

    Only two metadata facts have a source we own: the configured
    context window (CP ``model-config``) and the image capability (the name
    fallback below). Modalities, max-output and pricing have no source the
    Agent can trust: they are absent on purpose rather than kept as a dead
    second source. Unknown models carry no metadata and the UI renders 未知.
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
    """Return the process-level catalog without any provider egress.

    Model discovery is CP-owned. The Agent keeps only the
    readiness-facing empty catalog; it has no model-directory endpoint and
    never redeems a provider lease for discovery.
    """
    if config_client is None:
        return {"models": {}, "providers": {}, "configRevision": ""}
    return {"models": {}, "providers": {}, "configRevision": config_client.config_revision}
