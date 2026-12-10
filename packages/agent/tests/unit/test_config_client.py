"""Tests for xihe_agent.config_client — effective config sync, cache, and resolution.

PLAN-0307 decisions #19 (layer encapsulation) / #37 (three layers server-side):
the client fetches per-domain *effective* values from
`GET /internal/v1/config/effective/{domain}` and never selects layers itself.
"""

from unittest.mock import AsyncMock, MagicMock, patch

import pytest

from xihe_agent.config_client import (
    CONFIG_DOMAINS,
    ConfigClient,
)


def _effective(entries: dict, revision: str = "r1", source: str = "instance") -> dict:
    return {
        "domain": "model-config",
        "revision": revision,
        "source": source,
        "entries": entries,
    }


@pytest.fixture
def client():
    return ConfigClient(cp_url="http://test-cp:8080", api_token="test-token")


class TestConfigClientInit:
    def test_initial_state_empty(self, client):
        assert client._effective_cache == {}
        assert client.get_domain("model-config") == {}
        assert client._last_fetch == 0.0
        assert client.config_revision == ""
        assert client.last_sync_report["ok"] is False
        assert client.workspace_id is None

    def test_stores_constructor_args(self):
        c = ConfigClient(
            cp_url="http://test-cp:8080",
            api_token="test-token",
            workspace_id="ws-1",
        )
        assert c.cp_url == "http://test-cp:8080"
        assert c.api_token == "test-token"
        assert c.workspace_id == "ws-1"

    def test_domains_are_the_process_level_consumers(self):
        assert CONFIG_DOMAINS == (
            "model-config",
            "logging",
            "agent-config",
            "agent-profile",
        )


class TestConfigClientGet:
    def test_get_effective_value(self, client):
        client._effective_cache["logging"] = {"logLevel": "debug"}
        assert client.get("logging", "logLevel") == "debug"

    def test_get_missing_domain_returns_none(self, client):
        assert client.get("nonexistent", "key") is None

    def test_get_missing_key_returns_none(self, client):
        client._effective_cache["logging"] = {"logLevel": "info"}
        assert client.get("logging", "missingKey") is None

    def test_get_empty_string_is_kept(self, client):
        client._effective_cache["model-config"] = {"temperature": ""}
        assert client.get("model-config", "temperature") == ""


class TestConfigClientGetDomain:
    """PLAN-0307 T2.13: credentials left ConfigClient; domains are exposed raw."""

    def test_get_domain_returns_entries(self, client):
        client._effective_cache["model-config"] = {
            "profile": '{"providerId":"xiaomi","connectionKey":"default","model":"mimo-v2.5"}',
            "temperature": "0.5",
        }
        assert client.get_domain("model-config") == {
            "profile": '{"providerId":"xiaomi","connectionKey":"default","model":"mimo-v2.5"}',
            "temperature": "0.5",
        }

    def test_get_domain_missing_returns_empty(self, client):
        assert client.get_domain("approval-policy") == {}

    def test_get_domain_returns_copy(self, client):
        client._effective_cache["logging"] = {"levelAgent": "debug"}
        snapshot = client.get_domain("logging")
        snapshot["levelAgent"] = "info"
        assert client.get("logging", "levelAgent") == "debug"


class TestConfigClientGetBool:
    def test_get_bool_true_values(self, client):
        client._effective_cache["agent-config"] = {"useRegistry": "true"}
        assert client.get_bool("agent-config", "useRegistry") is True

    def test_get_bool_false_values(self, client):
        client._effective_cache["agent-config"] = {"useRegistry": "false"}
        assert client.get_bool("agent-config", "useRegistry") is False

    def test_get_bool_numeric_true(self, client):
        client._effective_cache["agent-config"] = {"flag": "1"}
        assert client.get_bool("agent-config", "flag") is True

    def test_get_bool_missing_returns_false(self, client):
        assert client.get_bool("agent-config", "nonexistent") is False


class TestConfigClientProvidersRemoved:
    """PLAN-0307 T2.13: no provider/key cache on ConfigClient (decision #21).

    Provider credentials are CP-owned; the Agent has no env-keyed registry.
    """

    def test_provider_cache_api_is_gone(self, client):
        assert not hasattr(client, "get_providers")
        assert not hasattr(client, "get_provider")
        assert not hasattr(client, "_rebuild_provider_cache")
        assert not hasattr(client, "_provider_cache")


def _mock_response(status_code=200, json_data=None):
    """Create a sync Mock that mimics httpx.Response for testing."""
    resp = MagicMock(spec=[])
    resp.status_code = status_code
    resp.json = MagicMock(return_value=json_data or {})
    return resp


class TestConfigClientSync:
    @patch("httpx.AsyncClient")
    async def test_sync_uses_the_agent_service_token_and_no_run_lease(self, mock_httpx):
        mock_client = AsyncMock()
        mock_httpx.return_value.__aenter__.return_value = mock_client
        seen_headers: list[dict[str, str]] = []

        async def mock_get(url, **kwargs):
            seen_headers.append(dict(kwargs.get("headers") or {}))
            if url.endswith("/effective/model-config"):
                return _mock_response(200, _effective({"temperature": "0.5"}))
            return _mock_response(404)

        mock_client.get = mock_get

        c = ConfigClient("http://cp:8080", "agent-service-token", workspace_id="ws-42")
        await c.sync()

        assert seen_headers
        assert all(
            headers.get("Authorization") == "Bearer agent-service-token"
            for headers in seen_headers
        )
        assert all("x-xh-run-lease" not in headers for headers in seen_headers)

    @patch("httpx.AsyncClient")
    async def test_sync_populates_effective_cache(self, mock_httpx):
        mock_client = AsyncMock()
        mock_httpx.return_value.__aenter__.return_value = mock_client

        async def mock_get(url, **kwargs):
            if url.endswith("/effective/logging"):
                return _mock_response(200, _effective({"logLevel": "debug"}))
            if url.endswith("/effective/model-config"):
                return _mock_response(200, _effective({"openaiApiKey": "sk-test"}))
            return _mock_response(404)

        mock_client.get = mock_get

        c = ConfigClient("http://cp:8080", "token")
        report = await c.sync()

        assert c._effective_cache.get("logging") == {"logLevel": "debug"}
        assert c._effective_cache.get("model-config") == {"openaiApiKey": "sk-test"}
        assert c._last_fetch > 0
        assert report["ok"] is True
        assert report["domains"]["model-config"]["status"] == "ok"
        # CP-supplied revision is used when present.
        assert report["revision"] == c.config_revision
        assert c.config_revision != ""

    @patch("httpx.AsyncClient")
    async def test_sync_passes_workspace_id(self, mock_httpx):
        mock_client = AsyncMock()
        mock_httpx.return_value.__aenter__.return_value = mock_client
        seen_params: list[dict] = []

        async def mock_get(url, **kwargs):
            seen_params.append(kwargs.get("params") or {})
            if url.endswith("/effective/model-config"):
                return _mock_response(200, _effective({"openaiApiKey": "sk-test"}))
            return _mock_response(404)

        mock_client.get = mock_get

        c = ConfigClient("http://cp:8080", "token", workspace_id="ws-42")
        await c.sync()

        assert seen_params and all(p.get("workspaceId") == "ws-42" for p in seen_params)

    @patch("httpx.AsyncClient")
    async def test_sync_records_source(self, mock_httpx):
        mock_client = AsyncMock()
        mock_httpx.return_value.__aenter__.return_value = mock_client

        async def mock_get(url, **kwargs):
            if url.endswith("/effective/model-config"):
                return _mock_response(200, _effective({"openaiApiKey": "sk-test"}, source="workspace"))
            return _mock_response(404)

        mock_client.get = mock_get

        c = ConfigClient("http://cp:8080", "token")
        report = await c.sync()

        assert report["domains"]["model-config"]["source"] == "workspace"

    @patch("httpx.AsyncClient")
    async def test_agent_config_runtime_entries_are_not_degraded(self, mock_httpx):
        mock_client = AsyncMock()
        mock_httpx.return_value.__aenter__.return_value = mock_client

        async def mock_get(url, **kwargs):
            if url.endswith("/effective/model-config"):
                return _mock_response(200, _effective({"temperature": "0.5"}))
            if url.endswith("/effective/agent-config"):
                return _mock_response(
                    200,
                    {
                        "domain": "agent-config",
                        "revision": "agent-r1",
                        "source": "workspace",
                        "entries": {"runMaxTurns": "17", "useSupervisor": "false"},
                    },
                )
            return _mock_response(404)

        mock_client.get = mock_get

        c = ConfigClient("http://cp:8080", "token", workspace_id="ws-42")
        report = await c.sync()

        assert report["ok"] is True
        assert report["degraded"] == []
        assert report["domains"]["agent-config"]["status"] == "ok"
        assert c.get("agent-config", "runMaxTurns") == "17"
        assert c.get_bool("agent-config", "useSupervisor") is False

    @patch("httpx.AsyncClient")
    async def test_sync_handles_non_200_gracefully(self, mock_httpx):
        mock_client = AsyncMock()
        mock_httpx.return_value.__aenter__.return_value = mock_client

        async def mock_get(url, **kwargs):
            return _mock_response(500)

        mock_client.get = mock_get

        c = ConfigClient("http://cp:8080", "token")
        report = await c.sync()

        assert c._effective_cache == {}
        assert report["ok"] is False
        assert report["domains"]["model-config"]["status"] == "unreachable"

    @patch("httpx.AsyncClient")
    async def test_sync_handles_connection_error(self, mock_httpx):
        mock_client = AsyncMock()
        mock_httpx.return_value.__aenter__.return_value = mock_client

        async def mock_get(url, **kwargs):
            raise ConnectionError("connection refused")

        mock_client.get = mock_get

        c = ConfigClient("http://cp:8080", "token")
        report = await c.sync()

        assert c._effective_cache == {}
        assert report["ok"] is False
        assert report["domains"]["model-config"]["status"] == "unreachable"

    @patch("httpx.AsyncClient")
    async def test_sync_rejects_non_object_entries(self, mock_httpx):
        mock_client = AsyncMock()
        mock_httpx.return_value.__aenter__.return_value = mock_client

        async def mock_get(url, **kwargs):
            if url.endswith("/effective/model-config"):
                return _mock_response(200, {"entries": ["not", "a", "map"]})
            return _mock_response(404)

        mock_client.get = mock_get

        c = ConfigClient("http://cp:8080", "token")
        report = await c.sync()

        assert report["ok"] is False
        assert report["domains"]["model-config"]["status"] == "invalid_response"

    @patch("httpx.AsyncClient")
    async def test_sync_failure_keeps_previous_snapshot(self, mock_httpx):
        mock_client = AsyncMock()
        mock_httpx.return_value.__aenter__.return_value = mock_client

        async def successful_get(url, **kwargs):
            if url.endswith("/effective/model-config"):
                return _mock_response(200, _effective({"temperature": "0.5"}))
            return _mock_response(404)

        mock_client.get = successful_get
        c = ConfigClient("http://cp:8080", "token")
        await c.sync()
        previous_revision = c.config_revision

        async def failed_get(url, **kwargs):
            if url.endswith("/effective/model-config"):
                return _mock_response(500)
            return _mock_response(404)

        mock_client.get = failed_get
        report = await c.sync()

        assert report["ok"] is False
        assert c.get("model-config", "temperature") == "0.5"
        assert c.config_revision == previous_revision

    @patch("httpx.AsyncClient")
    async def test_non_required_domain_transient_failure_keeps_previous_value(self, mock_httpx):
        """CFG-2: a blip on a non-required domain must not drop its values."""
        mock_client = AsyncMock()
        mock_httpx.return_value.__aenter__.return_value = mock_client

        async def first_get(url, **kwargs):
            if url.endswith("/effective/model-config"):
                return _mock_response(200, _effective({"temperature": "0.5"}))
            if url.endswith("/effective/logging"):
                return _mock_response(200, _effective({"logLevel": "debug"}, revision="log-r1"))
            return _mock_response(404)

        mock_client.get = first_get
        c = ConfigClient("http://cp:8080", "token")
        await c.sync()
        assert c.get("logging", "logLevel") == "debug"

        async def transient_logging_failure(url, **kwargs):
            if url.endswith("/effective/model-config"):
                return _mock_response(200, _effective({"temperature": "0.5"}))
            if url.endswith("/effective/logging"):
                return _mock_response(500)
            return _mock_response(404)

        mock_client.get = transient_logging_failure
        report = await c.sync()

        assert report["ok"] is True
        assert c.get("logging", "logLevel") == "debug", (
            "transient non-required failure must keep the last known-good value"
        )
        assert report["domains"]["logging"]["status"] == "unreachable"
        assert "logging" in report["degraded"]


class TestConfigClientSyncWithRetry:
    @patch("httpx.AsyncClient")
    async def test_retry_succeeds_on_first_try(self, mock_httpx):
        mock_client = AsyncMock()
        mock_httpx.return_value.__aenter__.return_value = mock_client

        async def mock_get(url, **kwargs):
            return _mock_response(200, _effective({"logLevel": "info"}))

        mock_client.get = mock_get

        c = ConfigClient("http://cp:8080", "token")
        await c.sync_with_retry(max_retries=3)

        assert c._effective_cache.get("logging") is not None

    @patch("httpx.AsyncClient")
    async def test_retry_succeeds_after_failure(self, mock_httpx):
        mock_client = AsyncMock()
        mock_httpx.return_value.__aenter__.return_value = mock_client

        call_count = 0

        async def mock_get(url, **kwargs):
            nonlocal call_count
            call_count += 1
            if call_count == 1:
                raise ConnectionError("first failure")
            return _mock_response(200, _effective({"logLevel": "info"}))

        mock_client.get = mock_get

        c = ConfigClient("http://cp:8080", "token")
        await c.sync_with_retry(max_retries=3)

        assert call_count > 1
        assert c._effective_cache.get("logging") is not None
