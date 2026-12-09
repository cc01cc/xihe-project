"""task-2207: the Skill catalog and `skill_read` are one layer.

`toolMode=none` means no MCP client, so `skill_read` is not in the tool table. Injecting the
listing anyway advertises a capability the model cannot use. This pins the suppression for all
four `none` sources, because they all reach the same seam.
"""

from __future__ import annotations

from typing import Any

from xihe_agent.api.chat_helpers import (
    SKILL_CATALOG_SKIPPED_NONE,
    render_skill_catalog_for_mode,
)


class _RunContext:
    def __init__(self) -> None:
        self.metadata: dict[str, Any] = {}
        self.runtime_state: dict[str, Any] = {}


def _source(lines: list[str]) -> dict[str, Any]:
    return {"source": "skill_bindings", "status": "ready", "items": lines, "truncated": False}


def test_none_mode_suppresses_the_listing() -> None:
    content, diagnostics = render_skill_catalog_for_mode(
        "none", _RunContext(), {"slot": _source(["alpha — first"])}
    )
    assert content == ""
    assert diagnostics["status"] == "skipped"
    assert diagnostics["items"] == 0
    assert SKILL_CATALOG_SKIPPED_NONE in diagnostics["diagnostics"]


def test_workspace_mode_renders_the_listing() -> None:
    content, diagnostics = render_skill_catalog_for_mode(
        "workspace", _RunContext(), {"slot": _source(["alpha — first"])}
    )
    assert "alpha — first" in content
    assert diagnostics["status"] == "ready"
    assert SKILL_CATALOG_SKIPPED_NONE not in diagnostics["diagnostics"]
