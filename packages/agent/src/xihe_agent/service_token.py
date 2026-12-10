"""Agent inbound service-token resolution.

PLAN-0537: every Agent-side verifier and client resolves the token through this
single function. Kept in a leaf module (no ``app_state`` import) to avoid a
circular import with ``xihe_agent.llm.models``.
"""

import os
from collections.abc import Mapping

_PUBLIC_DEV_TOKEN = "dev-token-not-secure"


class ServiceTokenMissingError(RuntimeError):
    """The Agent's inbound credential is absent, blank, or a public placeholder."""


def resolve_service_token(env: Mapping[str, str] | None = None) -> str:
    """Return the internal service token.

    Only ``XIHE_AGENT_API_TOKEN`` is read. Legacy shared credentials and public
    dev defaults are rejected instead of being used as fallbacks.
    """
    source = os.environ if env is None else env
    token = (source.get("XIHE_AGENT_API_TOKEN") or "").strip()
    if not token:
        raise ServiceTokenMissingError("XIHE_AGENT_API_TOKEN is required")
    if token == _PUBLIC_DEV_TOKEN:
        raise ServiceTokenMissingError("XIHE_AGENT_API_TOKEN must not use the public dev token")
    return token
