"""Shared TypedDicts for the config client and its transport helpers (task-1268).

Defined separately so `config_client` and `config_transport` can share them
without importing each other. Behavior/fields moved verbatim.
"""

from typing import TypedDict


class DomainSyncResult(TypedDict):
    status: str
    revision: str
    source: str


class EffectiveDomainResult(TypedDict):
    """One effective-domain pull result (PLAN-0590 run snapshot, spec §3)."""

    status: str
    entries: dict[str, str] | None
    revision: str
    source: str


class SyncReport(TypedDict):
    ok: bool
    domains: dict[str, DomainSyncResult]
    revision: str
    refreshed: bool
    degraded: list[str]


class ProviderLeaseError(RuntimeError):
    """Safe CP lease classification, without copying untrusted error detail."""

    def __init__(self, code: str, status: int):
        self.code = code
        self.status = status
        super().__init__(code)
