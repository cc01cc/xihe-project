"""Tests for llm/models.py - routing + httpx logic."""

from unittest.mock import AsyncMock, MagicMock, patch

import pytest

PROVIDER_ENV_KEYS = (
    "XIHE_DEEPSEEK_API_KEY",
    "XIHE_OPENAI_API_KEY",
    "XIHE_ANTHROPIC_API_KEY",
    "XIHE_XIAOMI_API_KEY",
    "XIHE_DASHSCOPE_API_KEY",
)


def _clear_provider_env(monkeypatch: pytest.MonkeyPatch) -> None:
    for env_name in PROVIDER_ENV_KEYS:
        monkeypatch.delenv(env_name, raising=False)
    # PLAN-0504 decision #9: the fallback registry endpoint is env-only.
    monkeypatch.delenv("XIHE_API_BASE", raising=False)


@pytest.fixture
def patch_config_client():
    """Mock the _models_router.config_client to return test providers.
    get_domain() is sync, so use MagicMock (not AsyncMock)."""
    with patch("xihe_agent.llm.models._models_router") as mock_router:
        mock_router.config_client = MagicMock()
        mock_router.config_client.get_domain.return_value = {}
        yield mock_router


@pytest.mark.asyncio
async def test_list_models_no_config_returns_empty(patch_config_client):
    from xihe_agent.llm.models import list_models

    patch_config_client.config_client = None
    result = await list_models()
    assert result == {"models": {}, "providers": {}, "configRevision": ""}


@pytest.mark.asyncio
async def test_list_models_does_not_probe_provider_from_env_key(patch_config_client, monkeypatch):
    import xihe_agent.llm.models as models_module
    from xihe_agent.llm.models import list_models

    _clear_provider_env(monkeypatch)
    monkeypatch.setenv("XIHE_OPENAI_API_KEY", "sk-test")
    patch_config_client.config_client.config_revision = "rev-env"
    result = await list_models()

    assert not hasattr(models_module, "httpx")
    assert result == {"models": {}, "providers": {}, "configRevision": "rev-env"}


@pytest.mark.asyncio
async def test_list_models_empty_providers(patch_config_client, monkeypatch):
    from xihe_agent.llm.models import list_models

    _clear_provider_env(monkeypatch)
    patch_config_client.config_client.get_domain.return_value = {}
    patch_config_client.config_client.config_revision = ""
    result = await list_models()
    assert result == {"models": {}, "providers": {}, "configRevision": ""}


@pytest.mark.asyncio
async def test_list_models_ignores_all_provider_env_keys(patch_config_client, monkeypatch):
    import xihe_agent.llm.models as models_module
    from xihe_agent.llm.models import list_models

    _clear_provider_env(monkeypatch)
    for env_name in PROVIDER_ENV_KEYS:
        monkeypatch.setenv(env_name, "sk-test")
    patch_config_client.config_client.config_revision = "rev-1"
    result = await list_models()

    assert not hasattr(models_module, "httpx")
    assert result["providers"] == {}
    assert result["models"] == {}


@pytest.mark.asyncio
async def test_scoped_catalog_is_cp_unmeasured_without_egress():
    from xihe_agent.llm.models import fetch_connection_catalog

    config_client = MagicMock()
    config_client.config_revision = "connection-rev"
    config_client.redeem_provider_lease = AsyncMock()

    result = await fetch_connection_catalog(
        config_client,
        [
            {
                "lease": "pl-test",
                "runId": "catalog-run",
                "connectionId": "conn-1",
                "connectionKey": "default",
                "providerId": "deepseek",
                "apiTypeId": "openai-chat-completions",
                "apiTypeVersion": 1,
                "operation": "chat",
                "scope": "USER",
                "displayName": "DeepSeek",
                "connectionRevision": 4,
            },
            {
                "lease": "pl-2",
                "runId": "catalog-run",
                "connectionId": "conn-2",
                "connectionKey": "secondary",
                "providerId": "deepseek",
                "apiTypeId": "openai-chat-completions",
                "apiTypeVersion": 1,
                "operation": "chat",
                "scope": "WORKSPACE",
                "displayName": "DeepSeek Secondary",
                "connectionRevision": 9,
            },
        ],
    )

    config_client.redeem_provider_lease.assert_not_awaited()
    assert result["models"] == {"conn-1": [], "conn-2": []}
    assert result["providers"]["conn-1"]["status"] == "unavailable"
    assert result["providers"]["conn-1"]["reasonCode"] == "LLM_MODEL_CATALOG_CP_OWNED"
    assert result["providers"]["conn-1"]["connectionKey"] == "default"
    assert result["providers"]["conn-2"]["connectionKey"] == "secondary"
    assert result["providers"]["conn-2"]["scope"] == "WORKSPACE"


@pytest.mark.parametrize(
    ("model_id", "expected_chat"),
    [
        ("mimo-tts-voiceclone", False),
        ("mimo-asr-realtime", False),
        ("mimo_tts_v2", False),
        ("mimo-v2.5-tts", False),
        ("mimo-v2.5", True),
        ("mimo-v2.5-chat", True),
    ],
)
def test_chat_capability_matches_asr_tts_segment_variants(model_id, expected_chat):
    """BL-95 / PLAN-0718: audio model suffixes must be excluded from chat candidates.

    Covers the legacy -asr/-tts suffixes and the variants that used to leak
    through (-tts-voiceclone, -asr-realtime, _tts_v2), plus the pure-id and
    -chat negatives that must remain chat-capable.
    """
    from xihe_agent.llm.models import _model_capabilities

    assert _model_capabilities("test", model_id)["chat"] is expected_chat


def test_model_record_reads_context_window_from_context_policy(monkeypatch):
    """task-1290: the window is CP `model-config`, the same key the run uses.

    The former source was a `model-config.models` map, a key V13 deleted and the
    model-config schema rejects — a second *empty* source. Only the window survives
    as metadata; modality/pricing had no real source and are not emitted.
    """
    _patch_catalog_models(monkeypatch, {"gpt-4o": {"maxInputTokens": 128000}})
    from xihe_agent.llm.models import _model_record

    record = _model_record("openai", "gpt-4o")
    assert record["capabilities"] == {"chat": True, "image": False}
    assert record["contextWindowTokens"] == 128000
    for key in ("inputModalities", "outputModalities", "maxOutputTokens", "pricing"):
        assert key not in record


def _patch_catalog_models(monkeypatch: pytest.MonkeyPatch, models: dict) -> None:
    """Point `model_info`'s only data source at a fixed CP `model-config.models` map."""
    import json
    from unittest.mock import MagicMock, patch

    config_client = MagicMock()
    config_client.effective_entries.return_value = {
        "model-config": {"models": json.dumps(models)},
    }
    monkeypatch.setattr("xihe_agent.llm.models._models_router.config_client", config_client)
    _ = patch  # keep import parity with the module under test


def test_model_record_omits_metadata_for_unknown_model(monkeypatch):
    _patch_catalog_models(monkeypatch, {})
    from xihe_agent.llm.models import _model_record

    record = _model_record("test", "totally-unknown-model")
    assert record["capabilities"] == {"chat": True, "image": False}
    for key in ("inputModalities", "outputModalities", "contextWindowTokens", "maxOutputTokens", "pricing"):
        assert key not in record


def test_model_record_image_capability_from_litellm_mode(monkeypatch):
    """task-1203: `mode` no longer exists; image capability is name-pattern only now.

    Kept as a reverse assertion naming the removed behaviour: a non-matching
    name with no catalog metadata must NOT be reported as an image model.
    """
    _patch_catalog_models(monkeypatch, {})
    from xihe_agent.llm.models import _model_record

    record = _model_record("test", "seedream-4")  # name does NOT match the fallback pattern
    assert record["capabilities"]["image"] is False
    assert "outputModalities" not in record


def test_model_record_image_capability_name_fallback(monkeypatch):
    _patch_catalog_models(monkeypatch, {})
    from xihe_agent.llm.models import _model_record

    assert _model_record("openai", "dall-e-3")["capabilities"]["image"] is True
    assert _model_record("deepseek", "deepseek-chat")["capabilities"]["image"] is False
