"""task-1860: the per-layer override channel is retired; the frozen runConfig is the only base."""

import pytest

import xihe_agent.app_state as main
from xihe_agent.config_snapshot import RunConfigSnapshot, process_config_snapshot
from xihe_agent.llm.base import LLMConfig

PROVIDER_ENV_KEYS = (
    "XIHE_DEEPSEEK_API_KEY",
    "XIHE_OPENAI_API_KEY",
    "XIHE_ANTHROPIC_API_KEY",
    "XIHE_XIAOMI_API_KEY",
    "XIHE_DASHSCOPE_API_KEY",
)


def _snapshot():
    return process_config_snapshot(main.config_client)


class TestLegacyRunOverrideFields:
    def test_absent_fields_are_valid(self):
        assert main._legacy_run_override_fields({"content": "hi"}) == ()

    def test_each_legacy_field_is_reported(self):
        assert main._legacy_run_override_fields({"userOverrides": {}}) == ("userOverrides",)
        assert main._legacy_run_override_fields({"workspaceOverrides": {}}) == ("workspaceOverrides",)
        assert main._legacy_run_override_fields(
            {"userOverrides": {}, "workspaceOverrides": {}}
        ) == ("userOverrides", "workspaceOverrides")

    def test_non_object_payload_has_no_fields(self):
        assert main._legacy_run_override_fields(["x"]) == ()


class TestFrozenSnapshotIsTheOnlyBase:
    def test_domain_entries_come_only_from_the_frozen_document(self, monkeypatch: pytest.MonkeyPatch):
        monkeypatch.setattr(
            main.config_client,
            "_effective_cache",
            {"model-config": {"temperature": "0.9", "timeout": "30"}},
        )
        frozen = RunConfigSnapshot(
            workspace_id="ws",
            user_id="u",
            fetched_at=0.0,
            entries={"model-config": {"temperature": "0.1", "maxTokens": "2048"}},
            revisions={},
        )
        assert frozen.domain_entries("model-config") == {"temperature": "0.1", "maxTokens": "2048"}
        assert frozen.domain_entries("unknown") == {}


class TestLLMConfigFromEntries:
    def test_reads_profile_unit(self, monkeypatch: pytest.MonkeyPatch):
        for env_name in PROVIDER_ENV_KEYS:
            monkeypatch.delenv(env_name, raising=False)

        cfg = LLMConfig.from_entries(
            {
                "profile": '{"providerId":"openai","connectionKey":"default","model":"gpt-4o-mini"}',
                # PLAN-0523 T3.6: layer-global sampling keys are retired — they
                # must be ignored (defaults win), never read.
                "timeout": "120",
                "maxTokens": "2048",
                "temperature": "0.1",
            }
        )

        assert cfg.provider == "openai"
        assert cfg.model == "gpt-4o-mini"
        assert cfg.timeout == 60.0
        assert cfg.max_tokens == 4096
        assert cfg.temperature == 0.7

    def test_profile_ignores_env_provider_key_and_legacy_keys(self, monkeypatch: pytest.MonkeyPatch):
        for env_name in PROVIDER_ENV_KEYS:
            monkeypatch.delenv(env_name, raising=False)
        monkeypatch.setenv("XIHE_XIAOMI_API_KEY", "sk-mimo")

        cfg = LLMConfig.from_entries(
            {
                "profile": '{"providerId":"xiaomi","connectionKey":"default","model":"mimo-v2.5"}',
                "defaultProvider": "deepseek",
                "xiaomiModel": "legacy-model-must-be-ignored",
                "xiaomiApiBase": "https://legacy.example/v1",
                "baseUrl": "https://legacy-shared.example/v1",
            }
        )

        assert cfg.provider == "xiaomi"
        assert cfg.model == "mimo-v2.5"

    def test_no_profile_has_no_implicit_default(self, monkeypatch: pytest.MonkeyPatch):
        """PLAN-0504 decision #10: empty identity, readiness fails closed."""
        for env_name in PROVIDER_ENV_KEYS:
            monkeypatch.delenv(env_name, raising=False)

        cfg = LLMConfig.from_entries({})

        assert cfg.provider == ""
        assert cfg.model == ""

    def test_malformed_profile_degrades_to_no_identity(self):
        cfg = LLMConfig.from_entries({"profile": "not-json"})

        assert cfg.provider == ""
        assert cfg.model == ""

    def test_partial_profile_degrades_to_no_identity(self):
        cfg = LLMConfig.from_entries({"profile": '{"providerId":"openai","model":"gpt-4o"}'})

        assert cfg.provider == ""
        assert cfg.model == ""
