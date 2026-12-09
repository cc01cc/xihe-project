"""Run configuration consumed from CP's admission-frozen snapshot.

CP freezes the Session configuration into ``runConfig`` and dispatches it with
each Run. The Agent only projects that document for lookup; it never resolves
layers or pulls a live ``(workspaceId, userId)`` snapshot on the Run path.
"""

from __future__ import annotations

from collections.abc import Mapping
from dataclasses import dataclass
from typing import Any

from xihe_agent.config_client import ConfigClient

#: Domains with per-run Agent consumers. CP projects exactly these domains.
RUN_CONFIG_DOMAINS: tuple[str, ...] = (
    "model-config",
    "agent-config",
)

@dataclass(frozen=True)
class RunConfigSnapshot:
    """Immutable configuration document carried by one Run."""

    workspace_id: str | None
    user_id: str | None
    entries: dict[str, dict[str, str]]

    def domain_entries(self, domain: str) -> dict[str, str]:
        return dict(self.entries.get(domain, {}))

    def get(self, domain: str, key: str) -> str | None:
        return self.entries.get(domain, {}).get(key)

    def get_bool(self, domain: str, key: str) -> bool:
        value = self.get(domain, key)
        return value is not None and value.lower() in ("true", "1", "yes")

    def merge(
        self,
        domain: str,
        user_overrides: Mapping[str, Mapping[str, str]] | None = None,
        workspace_overrides: Mapping[str, Mapping[str, str]] | None = None,
    ) -> dict[str, str]:
        """Snapshot -> user overrides -> workspace overrides (decision #3)."""
        merged = self.domain_entries(domain)
        if user_overrides:
            merged.update(user_overrides.get(domain, {}))
        if workspace_overrides:
            merged.update(workspace_overrides.get(domain, {}))
        return merged

def process_config_snapshot(client: ConfigClient) -> RunConfigSnapshot:
    """Snapshot of the process-wide config cache (instance/readiness paths only).

    Used by the periodic runtime refresh (log level, tokenizer ref, readiness) —
    never by a chat run, which must resolve its own snapshot (I1/I3).
    """
    all_entries = client.effective_entries()
    return RunConfigSnapshot(
        workspace_id=client.workspace_id,
        user_id=None,
        entries={domain: dict(all_entries.get(domain, {})) for domain in RUN_CONFIG_DOMAINS},
    )


def run_payload_snapshot(payload: Any, workspace_id: str | None, user_id: str | None) -> RunConfigSnapshot | None:
    """CP admission-frozen Run configuration, projected to the Agent domain map.

    ``None`` means the dispatch does not carry a ``runConfig`` (startup/readiness callers
    are unaffected); the chat route treats that as fail-closed rather than falling back
    to a live effective fetch. Only ``values`` is consumed; the CP-provided
    ``boundsRevision``/``digest`` stay on the wire for audit, not for re-resolution.
    """
    if not isinstance(payload, dict):
        return None
    raw_values = payload.get("values")
    if not isinstance(raw_values, dict):
        return None
    entries: dict[str, dict[str, str]] = {}
    for domain, domain_values in raw_values.items():
        if not isinstance(domain_values, dict):
            continue
        entries[str(domain)] = {
            str(key): str(value)
            for key, value in domain_values.items()
            if value is not None
        }
    return RunConfigSnapshot(
        workspace_id=workspace_id,
        user_id=user_id,
        entries=entries,
    )


__all__ = [
    "RUN_CONFIG_DOMAINS",
    "RunConfigSnapshot",
    "process_config_snapshot",
    "run_payload_snapshot",
]
