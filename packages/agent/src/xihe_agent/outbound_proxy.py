"""D-2034 outbound proxy mode shared by Agent-side HTTP clients.

The Agent's provider request is an internal Agent -> CP hop. CP owns the actual provider
egress and applies ``system``/``direct``. The internal hop must stay direct even when the host
sets ``HTTP(S)_PROXY``; otherwise a host proxy could intercept CP authentication or loop back
onto itself.
"""

from __future__ import annotations

import os
from collections.abc import Mapping

MODE_ENV = "XIHE_OUTBOUND_PROXY_MODE"
SYSTEM = "system"
DIRECT = "direct"
VALID_MODES = frozenset({SYSTEM, DIRECT})


def outbound_proxy_mode(environ: Mapping[str, str] | None = None) -> str:
    """Return the configured mode. Blank means the MVP default ``system``."""
    source = os.environ if environ is None else environ
    raw = source.get(MODE_ENV, "").strip().lower()
    if not raw:
        return SYSTEM
    if raw not in VALID_MODES:
        raise ValueError("OUTBOUND_PROXY_MODE_INVALID: expected 'system' or 'direct'")
    return raw


def internal_hop_trust_env(environ: Mapping[str, str] | None = None) -> bool:
    """The Agent -> CP hop never inherits host proxies, in either mode."""
    outbound_proxy_mode(environ)
    return False
