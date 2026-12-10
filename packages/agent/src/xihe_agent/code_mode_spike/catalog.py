"""Bind the code-mode spike to the same frozen catalog as Phase 1.

There is no second tool list. A code-mode Run receives a snapshot of
``tool_catalog.CatalogEntry`` values; these helpers derive the guest's binding
metadata from that snapshot, and the gateway re-checks the frozen fingerprint
immediately before dispatch.

Search output uses the Phase 1 bounds directly: one schema has its own cap and
all matches together have a total cap. A truncated schema is replaced by a
marker that keeps the fingerprint needed for ``tool_call``.
"""

from __future__ import annotations

import re
from collections.abc import Iterable
from typing import Any

from xihe_agent.code_mode_spike.protocol import ToolBinding
from xihe_agent.tool_catalog import (
    MAX_SEARCH_RESULTS,
    RESERVED_NAMES,
    CatalogEntry,
    _bm25,
    _search_result,
)

_JS_NAME = re.compile(r"[^A-Za-z0-9_$]")


def js_name_for(tool_name: str) -> str:
    """Return a stable identifier usable as ``tools.<name>``.

    The underlying MCP name is never changed; only the guest's property name
    is normalized. A collision is resolved deterministically by the caller.
    """
    name = _JS_NAME.sub("_", tool_name)
    if not name:
        return "_"
    if name[0].isdigit():
        return f"_{name}"
    return name


def signature_for(tool_name: str, schema: dict[str, Any]) -> str:
    """A compact TypeScript-like signature for ALL_TOOLS, not a validator."""
    properties = schema.get("properties")
    required = schema.get("required")
    required_names = set(required) if isinstance(required, list) else set()
    if not isinstance(properties, dict) or not properties:
        return f"{tool_name}(args: object): unknown"
    parts: list[str] = []
    for key in sorted(properties, key=str):
        detail = properties[key]
        kind = detail.get("type") if isinstance(detail, dict) else None
        parts.append(f"{key}{'' if key in required_names else '?'}: {kind or 'unknown'}")
    return f"{tool_name}({', '.join(parts)}): unknown"


def bindings_from_catalog(entries: Iterable[CatalogEntry]) -> tuple[ToolBinding, ...]:
    """Derive the child's binding table from the Run's frozen entries."""
    bindings: list[ToolBinding] = []
    used: set[str] = set()
    for entry in entries:
        if entry.name in RESERVED_NAMES:
            continue
        base = js_name_for(entry.name)
        js_name = base
        suffix = 2
        while js_name in used:
            js_name = f"{base}_{suffix}"
            suffix += 1
        used.add(js_name)
        bindings.append(
            ToolBinding(
                name=entry.name,
                js_name=js_name,
                description=entry.description,
                signature=signature_for(js_name, entry.input_schema),
                parameters_json_schema=entry.input_schema,
                deferred=entry.deferred,
                namespace=entry.namespace,
                fingerprint=entry.fingerprint,
                risk=entry.risk,
            )
        )
    return tuple(bindings)


def search_matches(query: str, entries: list[CatalogEntry], limit: int) -> list[CatalogEntry]:
    capped = max(1, min(limit, MAX_SEARCH_RESULTS))
    return _bm25(query, entries, capped)


def bounded_search_result(query: str, matches: list[CatalogEntry], total: int) -> str:
    """Reuse the Phase 1 search bounds; do not maintain a second search format."""
    rendered = _search_result(query, matches, total)
    # Phase 1 returns (text, included_names) so its bridge can bind search to
    # call. The spike only needs the model-facing text.
    return rendered[0] if isinstance(rendered, tuple) else rendered

