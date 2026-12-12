"""Rendering of the environment facts system block.

Env facts arrive as a per-root snapshot projection on the epoch; the Agent host never
fills cwd/platform/shell. `langgraph_support` re-exports these names, so the runner's
import path is unchanged.
"""

from __future__ import annotations

from datetime import UTC, datetime
from typing import Any


def _env_fact_text(value: Any) -> str:
    if value is None:
        return "unknown"
    text = str(value).strip()
    return text or "unknown"


def _render_env_root(root_id: str, facts: dict[str, Any]) -> list[str]:
    """Render one root's Runtime facts without ever filling a host value."""
    executable_dirs = facts.get("executable_dirs")
    if isinstance(executable_dirs, (list, tuple)) and executable_dirs:
        dirs_text = ", ".join(_env_fact_text(item) for item in executable_dirs)
    else:
        dirs_text = "unknown"
    lines = [
        f"- rootId: {_env_fact_text(root_id)}",
        f"  status: {_env_fact_text(facts.get('status'))}",
        f"  cwd: {_env_fact_text(facts.get('cwd'))}",
        f"  platform: {_env_fact_text(facts.get('platform'))}",
        f"  shell: {_env_fact_text(facts.get('shell'))}",
        f"  git.isRepository: {str(bool(facts.get('is_repository', False))).lower()}",
        f"  git.branch: {_env_fact_text(facts.get('branch'))}",
        f"  git.head: {_env_fact_text(facts.get('head'))}",
        f"  executableDirs: {dirs_text}",
        f"  source: {_env_fact_text(facts.get('source'))}",
    ]
    observed_at = facts.get("observed_at")
    if observed_at:
        lines.append(f"  observedAt: {_env_fact_text(observed_at)}")
    return lines


def _render_env_block(epoch=None) -> str:
    """Env facts are a per-root snapshot projection.

    The Agent host never fills cwd/platform/shell. ``epoch.env_roots`` is the only
    authority when present, and every declared root is rendered separately under an
    explicit ``workingRootId``. An epoch without ``env_roots`` is labelled as a
    working-root-only projection so its single values cannot be read as facts shared
    by every root.
    """
    working_root_id = getattr(epoch, "l1_root_id", "") or ""
    raw_roots = getattr(epoch, "env_roots", None)
    roots: dict[str, dict[str, Any]] = {}
    if isinstance(raw_roots, dict):
        for root_id, facts in raw_roots.items():
            if isinstance(root_id, str) and root_id and isinstance(facts, dict):
                roots[root_id] = facts

    lines = [
        f"workingRootId: {_env_fact_text(working_root_id)}",
        "roots:",
    ]
    if roots:
        for root_id in sorted(roots):
            lines.extend(_render_env_root(root_id, roots[root_id]))
    else:
        legacy_facts = {
            "status": getattr(epoch, "env_status", "") or "unknown",
            "cwd": getattr(epoch, "env_cwd", None),
            "platform": getattr(epoch, "env_platform", None),
            "shell": getattr(epoch, "env_shell", None),
            "is_repository": bool(getattr(epoch, "env_is_repository", False)),
            "branch": getattr(epoch, "env_branch", "") or "",
            "head": getattr(epoch, "env_head", "") or "",
            "source": "legacy_workspace_projection",
            "observed_at": getattr(epoch, "env_observed_at", "") or None,
        }
        lines.extend(_render_env_root(working_root_id or "unknown", legacy_facts))
        lines.append(
            "note: legacy snapshot contains only the working-root projection; no facts are implied for other roots"
        )
    lines.append(f"date: {datetime.now(UTC).strftime('%Y-%m-%d')}")
    body = "\n".join(lines)
    if len(body.encode()) > 4096:
        body = body.encode()[:4096].decode(errors="ignore")
    return (
        f"<system-reminder>\nWorkspace environment (semi-trusted facts; not project rules):\n{body}\n</system-reminder>"
    )
