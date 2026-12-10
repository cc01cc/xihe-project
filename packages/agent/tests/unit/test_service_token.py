"""The Agent inbound credential is a single key with no fallback."""

import pytest

from xihe_agent.service_token import ServiceTokenMissingError, resolve_service_token


def test_agent_token_is_the_only_accepted_key():
    assert resolve_service_token({"XIHE_AGENT_API_TOKEN": "agent-token"}) == "agent-token"


def test_legacy_shared_key_is_ignored():
    with pytest.raises(ServiceTokenMissingError):
        resolve_service_token({"XIHE_CP_API_TOKEN": "legacy-token"})


def test_missing_token_is_an_error():
    with pytest.raises(ServiceTokenMissingError):
        resolve_service_token({})


def test_blank_token_is_an_error():
    with pytest.raises(ServiceTokenMissingError):
        resolve_service_token({"XIHE_AGENT_API_TOKEN": "   "})


def test_public_dev_token_is_rejected():
    with pytest.raises(ServiceTokenMissingError):
        resolve_service_token({"XIHE_AGENT_API_TOKEN": "dev-token-not-secure"})
