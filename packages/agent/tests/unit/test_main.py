"""Tests for Agent readiness and request-boundary helpers."""

import pytest

import xihe_agent.app_state as main_module
from xihe_agent.app_state import (
    _classify_llm_exception,
    _derive_llm_ready,
    _has_instance_fallback_credentials,
    _llm_readiness_error_code,
)
from xihe_agent.llm.base import LLMConfig


def _report(status: str, source: str = "instance") -> dict:
    """SyncReport with the real production shape (CFG-1).

    Domain entries carry `status`/`revision`/`source`. The old fixture used a
    separate `effective` key that `ConfigClient.sync()` never writes, which hid
    the readiness guard reading a dead key.

    `source` is the CP layer name (`ConfigController` writes
    `effective.source()`: `workspace` / `workspace-default` / `user` /
    `instance` / `default`). An empty string is **not** a production shape —
    task-925's fake-green guard treats `None`/`""`/`default` as "no business
    config", so a `""` fixture would trip the very guard it is meant to test.
    """
    ok = status == "ok"
    return {
        "ok": ok,
        "domains": {"model-config": {"status": status, "revision": "", "source": source}},
        "revision": "",
        "refreshed": ok,
    }


def test_derive_llm_ready_requires_verified_default_model():
    config = LLMConfig(
        provider="openai",
        model="gpt-test",
    )
    catalog = {
        "providers": {
            "openai": {
                "status": "ready",
                "verifiedAt": "2026-09-05T13:00:00Z",
                "models": [{"name": "gpt-test", "capabilities": {"chat": True}}],
            },
        },
    }

    readiness, verified_at = _derive_llm_ready(_report("ok"), catalog, config)

    assert readiness == "ready"
    assert verified_at == "2026-09-05T13:00:00Z"


def test_derive_llm_ready_does_not_fail_open_on_sync_failure():
    config = LLMConfig(provider="openai", model="gpt-test")
    catalog = {
        "providers": {
            "openai": {"status": "ready", "models": [{"name": "gpt-test"}]},
        },
    }

    readiness, _ = _derive_llm_ready(_report("unreachable"), catalog, config)

    assert readiness == "unknown"


def test_derive_llm_ready_is_ready_without_instance_fallback_credentials():
    """PLAN-0307 T2.13: readiness must not depend on instance keys (BYOK).

    Credentials are enforced per run (lease or env fallback) at /chat.
    """
    config = LLMConfig(provider="xiaomi", model="mimo-v2.5")
    catalog = {"providers": {}}

    readiness, verified_at = _derive_llm_ready(_report("ok"), catalog, config)

    assert readiness == "ready"
    assert verified_at is None


def test_derive_llm_ready_fails_closed_without_profile():
    """PLAN-0504 decision #10: no profile → no implicit default → not ready.

    `LLMConfig.from_entries` with no profile leaves the provider empty; that
    must map to `missing_credentials` / LLM_NOT_CONFIGURED, never mock=ready.
    """
    config = LLMConfig(provider="", model="")
    catalog = {"providers": {}}

    readiness, verified_at = _derive_llm_ready(_report("ok"), catalog, config)

    assert readiness == "missing_credentials"
    assert _llm_readiness_error_code(readiness) == "LLM_NOT_CONFIGURED"
    assert verified_at is None


@pytest.mark.parametrize("source", ["default", "", None])
def test_derive_llm_ready_treats_code_defaults_as_unconfigured(source):
    """task-925 fake-green guard: a reachable CP that only serves code defaults
    must never be reported ready (provider/model would exist only in code).

    `ConfigController` emits layer names or `default`; `None`/`""` are the
    "field missing" shapes from older payloads. All three mean "not configured".
    """
    config = LLMConfig(
        provider="openai",
        model="gpt-test",
    )
    catalog = {
        "providers": {
            "openai": {"status": "ready", "models": [{"name": "gpt-test"}]},
        },
    }

    readiness, verified_at = _derive_llm_ready(_report("ok", source=source), catalog, config)

    assert readiness == "missing_credentials"
    assert verified_at is None


def test_instance_fallback_credentials_are_mock_only():
    assert _has_instance_fallback_credentials(LLMConfig(provider="mock")) is True
    assert _has_instance_fallback_credentials(LLMConfig(provider="xiaomi")) is False


# ---------------------------------------------------------------------------
# PLAN-0307 T2.15 (decision #23): logging.levelAgent hot reload
# ---------------------------------------------------------------------------


def test_configure_log_level_is_idempotent(monkeypatch):
    from xihe_agent import main as agent_composition

    calls: list[str] = []
    monkeypatch.setattr(agent_composition.logger, "remove", lambda *args, **kwargs: calls.append("remove"))
    monkeypatch.setattr(agent_composition.logger, "add", lambda *args, **kwargs: calls.append("add"))
    monkeypatch.setattr(agent_composition, "_APPLIED_LOG_LEVEL", "info")

    agent_composition._configure_log_level("info")
    assert calls == []

    agent_composition._configure_log_level("debug")
    assert calls == ["remove", "add", "add"]


@pytest.mark.asyncio
async def test_apply_cp_log_level_reads_logging_domain(monkeypatch):
    from xihe_agent import main as agent_composition

    applied: list[str] = []
    monkeypatch.setattr(agent_composition, "_configure_log_level", lambda level: applied.append(level))
    monkeypatch.setattr(
        main_module.config_client,
        "get",
        lambda domain, key: "debug" if (domain, key) == ("logging", "levelAgent") else None,
    )

    await agent_composition._apply_cp_log_level()

    assert applied == ["debug"]


def test_readiness_error_codes_are_actionable():
    # `missing_credentials` is a defensive contract mapping retained for
    # cross-version/remote catalog sources (review 2026-09-12).
    assert _llm_readiness_error_code("missing_credentials") == "LLM_NOT_CONFIGURED"
    assert _llm_readiness_error_code("invalid_credentials") == "LLM_CREDENTIALS_INVALID"
    assert _llm_readiness_error_code("unknown") == "AGENT_UNAVAILABLE"


def test_classify_llm_exception_preserves_provider_failure_class():
    assert _classify_llm_exception(RuntimeError("Missing credentials"))[0] == "LLM_NOT_CONFIGURED"
    assert _classify_llm_exception(RuntimeError("Authentication failed"))[0] == "LLM_CREDENTIALS_INVALID"
    assert _classify_llm_exception(TimeoutError("request timed out"))[0] == "LLM_PROVIDER_UNREACHABLE"


def test_classify_llm_exception_maps_provider_400_to_request_rejected():
    # PLAN-0364 hotfix: provider 4xx (rejected payload) must not fall through to the
    # generic, retryable AGENT_STREAM_FAILED — it is deterministic and non-retryable.
    # task-1203: the litellm exception class is gone, so this feeds the shape the
    # raw-httpx sender actually raises — a status-carrying exception — to prove the
    # mapping does not depend on a library-specific class name.
    class ProviderStatusError(Exception):
        status_code = 400

    error = ProviderStatusError("Invalid request parameters")
    code, detail, retryable = _classify_llm_exception(error)
    assert code == "LLM_REQUEST_REJECTED"
    assert retryable is False
    assert detail


@pytest.mark.asyncio
async def test_pure_chat_does_not_initialize_mcp(monkeypatch):
    import xihe_agent.app_state as agent_main

    async def unexpected_initialize(_workspace_id):
        raise AssertionError("MCP must not initialize for pure chat")

    # PLAN-0588: discovery goes through the shard registry, never through a
    # process-bound manager.
    monkeypatch.setattr(agent_main.mcp_shard_registry, "get_or_create", unexpected_initialize)

    assert await agent_main._get_tools_for_mode("none", "workspace-a") == []


@pytest.mark.asyncio
async def test_two_workspaces_get_isolated_shards(monkeypatch):
    import xihe_agent.app_state as agent_main

    class _Manager:
        def __init__(self, workspace_id):
            self.workspace_id = workspace_id
            self.tools = [type("Tool", (), {"spec": type("Spec", (), {"name": f"{workspace_id}-tool"})()})()]

    class _Registry:
        def __init__(self):
            self.calls = []

        async def get_or_create(self, workspace_id):
            self.calls.append(workspace_id)
            manager = _Manager(workspace_id)
            return type("Shard", (), {"manager": manager})()

    registry = _Registry()
    monkeypatch.setattr(agent_main, "mcp_shard_registry", registry)

    tools_a = await agent_main._get_tools_for_mode("workspace", "workspace-a")
    tools_b = await agent_main._get_tools_for_mode("workspace", "workspace-b")

    assert registry.calls == ["workspace-a", "workspace-b"]
    assert [tool.spec.name for tool in tools_a] == ["workspace-a-tool"]
    assert [tool.spec.name for tool in tools_b] == ["workspace-b-tool"], "no cross-workspace reuse"


@pytest.mark.asyncio
async def test_workspace_mode_with_an_empty_external_grant_still_discovers(monkeypatch):
    import xihe_agent.app_state as agent_main

    class _Registry:
        def __init__(self):
            self.calls = []

        async def get_or_create(self, workspace_id):
            self.calls.append(workspace_id)
            return type("Shard", (), {"manager": type("Manager", (), {"tools": []})()})()

    registry = _Registry()
    monkeypatch.setattr(agent_main, "mcp_shard_registry", registry)

    tools = await agent_main._get_tools_for_mode("workspace", "workspace-a")

    assert registry.calls == ["workspace-a"], (
        "an empty external grant is a workspace tool face with built-in tools, not none"
    )
    assert tools == []


@pytest.mark.asyncio
async def test_workspace_tool_mode_requires_workspace_id():
    import xihe_agent.app_state as agent_main

    with pytest.raises(RuntimeError, match="workspaceId is required"):
        await agent_main._get_tools_for_mode("workspace", None)


@pytest.mark.asyncio
async def test_workspace_mcp_initialization_failure_is_not_silenced(monkeypatch):
    import xihe_agent.app_state as agent_main

    async def failed_initialize(_workspace_id):
        raise OSError("runtime unavailable")

    monkeypatch.setattr(agent_main.mcp_shard_registry, "get_or_create", failed_initialize)

    with pytest.raises(RuntimeError, match="MCP workspace initialization failed"):
        await agent_main._get_tools_for_mode("workspace", "workspace-a")


def test_health_reports_stable_process_instance_id():
    import uuid

    import xihe_agent.app_state as agent_main

    first = uuid.UUID(agent_main._instance_id)
    second = uuid.UUID(agent_main._instance_id)

    assert first == second
    assert agent_main._instance_id == str(first)
