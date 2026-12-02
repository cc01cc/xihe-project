"""Tests for the Agent's read-only model metadata helpers."""

from unittest.mock import MagicMock

import pytest


@pytest.mark.asyncio
async def test_process_catalog_is_empty_and_has_no_provider_client():
    import xihe_agent.llm.models as models_module

    config_client = MagicMock()
    config_client.config_revision = "rev-1"
    result = await models_module.fetch_model_catalog(config_client)

    assert result == {"models": {}, "providers": {}, "configRevision": "rev-1"}
    assert not hasattr(models_module, "httpx")
    assert not hasattr(models_module, "router")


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

    config_client = MagicMock()
    config_client.effective_entries.return_value = {
        "model-config": {"models": json.dumps(models)},
    }
    monkeypatch.setattr("xihe_agent.llm.models._models_router.config_client", config_client)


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
