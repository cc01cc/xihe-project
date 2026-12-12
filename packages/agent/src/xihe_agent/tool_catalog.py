"""The CP-owned tool catalog and the stable search/call bridge.

The CP catalog arrives on the ordinary MCP ``tools/list`` reply, and every entry carries
``_meta.xihe/catalog`` (namespace, eager/deferred, alwaysLoad, bilingual names, risk). This module
does not invent a tool list: it groups the discovered CP tools by that metadata and exposes two
meta-tools.

The stable bridge keeps the provider's ``tools[]`` declaration byte-stable: deferred schemas are
returned as tool *output* from ``tool_search`` and invoked through ``tool_call``. A tool name is
only an address; the call itself goes through the same ``MCPAgentTool`` path, so policy, approval,
audit and lineage remain the normal CP pipeline.

Feature switch (single point, default on): ``XIHE_TOOL_SEARCH_ENABLED``. When it is false, every
discovered tool is handed to the provider exactly as before — there is no third tool table.
"""

from __future__ import annotations

import hashlib
import json
import os
import re
import time
from collections.abc import Iterable
from dataclasses import dataclass
from typing import Any

from loguru import logger

from xihe_agent.adapters import tool_bridge_audit
from xihe_agent.adapters.checkpoint_safe_tools import schema_for_tool
from xihe_agent.interfaces.context import AgentContext
from xihe_agent.interfaces.tool import BaseAgentTool, ToolSpec
from xihe_agent.interfaces.tool_entity_refs import TOOL_RESULT_ENTITY_REFS_KEY

#: The one kill switch. Any value other than "0"/"false"/"off" keeps the bridge enabled.
TOOL_SEARCH_ENABLED_ENV = "XIHE_TOOL_SEARCH_ENABLED"

SEARCH_TOOL_NAME = "tool_search"
CALL_TOOL_NAME = "tool_call"
MAX_SEARCH_RESULTS = 20
MAX_SEARCH_QUERY = 512
SEARCH_RESULT_STATE = "toolSearchFingerprints"
#: `tool_search` is the schema-delivery channel, so it owns its own output bound. The generic
#: tool-result clamp would silently cut a schema and leave the returned fingerprint describing
#: bytes the model never saw.
MAX_SEARCH_SCHEMA_CHARS = 4096
MAX_SEARCH_OUTPUT_CHARS = 24_000

#: A tool that stays out of the first schema must still be reachable through the bridge. The two
#: bridge entries themselves are eager; a third eager family would be a hidden catalogue again.
RESERVED_NAMES = frozenset({SEARCH_TOOL_NAME, CALL_TOOL_NAME})


def tool_search_enabled() -> bool:
    raw = (os.getenv(TOOL_SEARCH_ENABLED_ENV) or "").strip().lower()
    return raw not in {"0", "false", "off", "no"}


def _catalog_meta(tool: Any) -> dict[str, Any]:
    """Read ``_meta['xihe/catalog']`` from an MCPAgentTool's LangChain base tool."""
    base = getattr(tool, "base_tool", None)
    metadata = getattr(base, "metadata", None) if base is not None else None
    if not isinstance(metadata, dict):
        return {}
    mcp = metadata.get("mcp")
    if not isinstance(mcp, dict):
        return {}
    tool_meta = mcp.get("tool")
    if not isinstance(tool_meta, dict):
        return {}
    # `_tool_metadata` stores the MCP `meta` under `mcp.tool._meta`, so the CP namespace is one
    # level below that value — not directly at `mcp.tool._meta.xihe/catalog`.
    nested = tool_meta.get("_meta")
    if not isinstance(nested, dict):
        return {}
    entry = nested.get("xihe/catalog")
    return entry if isinstance(entry, dict) else {}


@dataclass(frozen=True)
class CatalogEntry:
    tool: Any
    name: str
    description: str
    input_schema: dict[str, Any]
    namespace: str
    loading: str
    always_load: bool
    risk: str
    display_name: dict[str, str]
    description_i18n: dict[str, str]
    fingerprint: str

    @property
    def deferred(self) -> bool:
        return self.loading == "deferred" and not self.always_load


def _fingerprint(name: str, namespace: str, schema: dict[str, Any]) -> str:
    payload = json.dumps(
        {"name": name, "namespace": namespace, "parameters": schema},
        sort_keys=True,
        separators=(",", ":"),
        ensure_ascii=False,
    )
    return hashlib.sha256(payload.encode("utf-8")).hexdigest()[:32]


def build_catalog(tools: Iterable[Any]) -> list[CatalogEntry]:
    """Group the discovered tools by CP metadata; tools without metadata are eager."""
    entries: list[CatalogEntry] = []
    seen: set[str] = set()
    for tool in tools:
        spec = getattr(tool, "spec", None)
        if spec is None or getattr(spec, "name", None) in RESERVED_NAMES:
            continue
        if spec.name in seen:
            # The provider table cannot carry two functions with one name; keep the first grant.
            logger.warning(
                "[LIFECYCLE] service=agent event=tool_catalog_duplicate name={}", spec.name
            )
            continue
        seen.add(spec.name)
        meta = _catalog_meta(tool)
        namespace = str(meta.get("namespace") or "core")
        always_load = bool(meta.get("alwaysLoad"))
        # A tool without CP metadata is an older catalogue entry: keep it eager rather than hiding
        # it, so the bridge never turns an unlabelled tool into an unreachable one.
        loading = str(meta.get("loading") or "eager")
        raw_display = meta.get("displayName")
        raw_description = meta.get("description")
        display: dict[str, Any] = raw_display if isinstance(raw_display, dict) else {}
        description: dict[str, Any] = (
            raw_description if isinstance(raw_description, dict) else {}
        )
        schema = spec.input_schema if isinstance(spec.input_schema, dict) else {}
        entries.append(CatalogEntry(
            tool=tool,
            name=spec.name,
            description=str(getattr(spec, "description", "") or ""),
            input_schema=schema,
            namespace=namespace,
            loading=loading,
            always_load=always_load,
            risk=str(meta.get("risk") or "high"),
            display_name={str(k): str(v) for k, v in display.items()},
            description_i18n={str(k): str(v) for k, v in description.items()},
            fingerprint=_fingerprint(spec.name, namespace, schema),
        ))
    return entries


def _words(value: str) -> list[str]:
    return [word for word in re.split(r"[^A-Za-z0-9_./:-]+", value.lower()) if word]


def _bm25(query: str, entries: list[CatalogEntry], limit: int) -> list[CatalogEntry]:
    """Small, dependency-free BM25 over name + namespace + bilingual descriptions."""
    terms = _words(query)
    if not terms:
        return []
    documents: list[list[str]] = []
    for entry in entries:
        text = " ".join([
            entry.name,
            entry.namespace,
            entry.description,
            entry.display_name.get("en", ""),
            entry.display_name.get("zh", ""),
            entry.description_i18n.get("en", ""),
            entry.description_i18n.get("zh", ""),
        ])
        documents.append(_words(text))
    average = sum(len(document) for document in documents) / max(1, len(documents))
    document_frequency = {term: sum(1 for doc in documents if term in doc) for term in terms}
    k1, b = 1.5, 0.75
    scored: list[tuple[float, str, CatalogEntry]] = []
    for entry, document in zip(entries, documents):
        score = 0.0
        length = len(document)
        for term in terms:
            frequency = document.count(term)
            if frequency == 0:
                continue
            df = document_frequency.get(term, 0)
            idf = 1.0 + (len(documents) - df + 0.5) / (df + 0.5)
            score += idf * frequency * (k1 + 1) / (
                frequency + k1 * (1 - b + b * length / max(1.0, average))
            )
        if entry.name.lower() == query.strip().lower():
            score += 8.0
        elif query.strip().lower() in entry.name.lower():
            score += 3.0
        if score > 0:
            scored.append((score, entry.name, entry))
    scored.sort(key=lambda item: (-item[0], item[1]))
    return [entry for _, _, entry in scored[:limit]]


def _bounded_schema(schema: dict[str, Any], limit: int = MAX_SEARCH_SCHEMA_CHARS) -> dict[str, Any]:
    encoded = json.dumps(schema, ensure_ascii=False, separators=(",", ":"))
    if len(encoded) <= limit:
        return schema
    return {
        "truncated": True,
        "originalChars": len(encoded),
        "preview": encoded[:limit],
        "note": "Schema shortened for context; schemaFingerprint covers the full schema.",
    }


def _search_result(query: str, matches: list[CatalogEntry], total: int) -> tuple[str, list[str]]:
    prefix = (
        "Tool search results (schemas are output, not a new tools[] declaration). "
        "Call a hidden tool through tool_call with its name, arguments and schemaFingerprint.\n"
    )
    included: list[dict[str, Any]] = []
    omitted = 0

    def render() -> str:
        payload: dict[str, Any] = {
            "query": query,
            "total": total,
            "results": included,
            "omitted": omitted,
        }
        if omitted:
            payload["note"] = "Output capped; narrow the query to see the omitted tools."
        return prefix + json.dumps(payload, ensure_ascii=False, separators=(",", ":"))

    for entry in matches:
        included.append({
            "name": entry.name,
            "namespace": entry.namespace,
            "description": entry.description,
            "displayName": entry.display_name,
            "risk": entry.risk,
            "inputSchema": _bounded_schema(entry.input_schema),
            "schemaFingerprint": entry.fingerprint,
        })
        candidate = render()
        if len(candidate) > MAX_SEARCH_OUTPUT_CHARS:
            included.pop()
            omitted += 1
    while omitted and len(render()) > MAX_SEARCH_OUTPUT_CHARS and included:
        included.pop()
        omitted += 1
    # Only the entries actually present in the output may be called: storing a fingerprint for an
    # omitted schema would let the model call a tool it was never shown.
    return render(), [row["name"] for row in included]


class ToolSearchBridge(BaseAgentTool):
    """``tool_search``: search only the Run's own (grant-filtered) catalog."""

    _DESCRIPTION = (
        "Search this Run's effective tool catalog. Returns matching tool names, descriptions and "
        "full input schemas as tool output; it never changes the declared tools list. Use the "
        "returned schemaFingerprint on tool_call. Deferred tools are not offered in the first "
        "schema, so search before calling them."
    )
    _SCHEMA: dict[str, Any] = {
        "type": "object",
        "properties": {
            "query": {"type": "string", "minLength": 1, "maxLength": MAX_SEARCH_QUERY},
            "limit": {"type": "integer", "minimum": 1, "maximum": MAX_SEARCH_RESULTS},
        },
        "required": ["query"],
        "additionalProperties": False,
    }

    def __init__(self, catalog: list[CatalogEntry]) -> None:
        self.catalog = catalog

    @property
    def spec(self) -> ToolSpec:
        return ToolSpec(
            name=SEARCH_TOOL_NAME,
            description=self._DESCRIPTION,
            input_schema=self._SCHEMA,
            checkpoint_safe_schema=schema_for_tool(SEARCH_TOOL_NAME),
        )

    async def execute(self, input: dict[str, Any], context: AgentContext) -> dict[str, Any]:
        query = input.get("query")
        limit = input.get("limit", 10)
        started = time.monotonic()
        clean = str(query or "").strip()
        if not clean or len(clean) > MAX_SEARCH_QUERY:
            return {"content": "Tool error: query must be 1..511 characters", "is_error": True}
        if type(limit) is not int:
            return {"content": "Tool error: limit must be an integer", "is_error": True}
        capped = max(1, min(limit, MAX_SEARCH_RESULTS))
        matches = _bm25(clean, self.catalog, capped)
        content, included_names = _search_result(clean, matches, len(self.catalog))
        # Store only the fingerprints this search actually returned. `tool_call` then checks
        # against that Run's last search instead of a schema the catalogue had at assembly time.
        by_name = {entry.name: entry for entry in matches}
        context.runtime_state[SEARCH_RESULT_STATE] = {
            name: by_name[name].fingerprint for name in included_names
        }
        await tool_bridge_audit.report(
            context,
            event=SEARCH_TOOL_NAME,
            result="ok",
            query_hash=tool_bridge_audit.query_digest(clean),
            query_length=len(clean),
            match_count=len(included_names),
            candidate_count=len(self.catalog),
        )
        logger.info(
            "[LIFECYCLE] service=agent event=tool_search runId={} queryLength={} matches={} candidates={} elapsedMs={}",
            context.metadata.get("runId"), len(clean), len(matches), len(self.catalog),
            int((time.monotonic() - started) * 1000),
        )
        return {"content": content}


class ToolCallBridge(BaseAgentTool):
    """``tool_call``: invoke one deferred tool through the ordinary CP pipeline.

    Nothing here bypasses policy: the target tool is the same ``MCPAgentTool`` the MCP client
    exposes, so approval/audit/lineage see an ordinary CP tools/call.
    """

    _DESCRIPTION = (
        "Call one deferred tool discovered through tool_search. Pass the tool name, its arguments "
        "object and the schemaFingerprint returned by search; a changed schema is refused and must "
        "be searched again. The call takes the ordinary policy, approval and audit path."
    )
    _SCHEMA: dict[str, Any] = {
        "type": "object",
        "properties": {
            "name": {"type": "string", "minLength": 1, "maxLength": 255},
            "arguments": {"type": "object"},
            "schemaFingerprint": {"type": "string", "minLength": 1, "maxLength": 64},
        },
        "required": ["name", "arguments", "schemaFingerprint"],
        "additionalProperties": False,
    }

    def __init__(self, catalog: list[CatalogEntry]) -> None:
        self.catalog = catalog
        #: Membership is captured once, when the Run's catalogue is frozen. A later mutation of
        #: the shared list must not turn `tool_call` into an authorization source.
        self._frozen_names = frozenset(entry.name for entry in catalog)
        self._frozen_fingerprints = {entry.name: entry.fingerprint for entry in catalog}

    @property
    def spec(self) -> ToolSpec:
        return ToolSpec(name=CALL_TOOL_NAME, description=self._DESCRIPTION, input_schema=self._SCHEMA)

    async def execute(self, input: dict[str, Any], context: AgentContext) -> dict[str, Any]:
        name = input.get("name")
        arguments = input.get("arguments")
        fingerprint = input.get("schemaFingerprint")
        if not isinstance(name, str) or not name:
            return await self._refused(context, None, None, "name must be a non-empty string")
        target = next((entry for entry in self.catalog if entry.name == name), None)
        reason = self._refusal(name, arguments, target)
        if reason is not None:
            return await self._refused(context, name, target, reason)
        searched = context.runtime_state.get(SEARCH_RESULT_STATE)
        expected = searched.get(name) if isinstance(searched, dict) else None
        if not isinstance(expected, str):
            return await self._refused(
                context, name, target,
                f"tool {name} was not returned by a search in this Run; search first",
            )
        if not isinstance(fingerprint, str) or fingerprint != expected:
            return await self._refused(
                context, name, target,
                f"tool schema changed for {name}; call tool_search again before tool_call"
            )
        if target is None:  # narrowed for the type checker; _refusal already rejected this
            return await self._refused(context, name, None, f"unknown tool: {name}")
        await tool_bridge_audit.report(
            context,
            event=CALL_TOOL_NAME,
            result="ok",
            tool_name=name,
            namespace=target.namespace,
            risk=target.risk,
            schema_fingerprint=target.fingerprint,
        )
        logger.info(
            "[LIFECYCLE] service=agent event=tool_call runId={} name={} namespace={} risk={} schemaFingerprint={}",
            context.metadata.get("runId"), name, target.namespace, target.risk, target.fingerprint,
        )
        # `_refusal` returned None, so it already validated the inputs: arguments is an object.
        assert isinstance(arguments, dict)
        result = await target.tool.execute(dict(arguments), context)
        content = result.get("content") if isinstance(result, dict) else result
        bridged: dict[str, Any] = {"content": str(content if content is not None else "")}
        if isinstance(result, dict):
            for key in ("is_error", "refusal_code", TOOL_RESULT_ENTITY_REFS_KEY):
                if key in result:
                    bridged[key] = result[key]
        return bridged

    async def _refused(self, context: AgentContext, name: str | None, target: CatalogEntry | None,
                       reason: str) -> dict[str, Any]:
        await tool_bridge_audit.report(
            context,
            event=CALL_TOOL_NAME,
            result="rejected",
            tool_name=name,
            namespace=target.namespace if target is not None else None,
            risk=target.risk if target is not None else None,
            schema_fingerprint=target.fingerprint if target is not None else None,
            reason=reason,
        )
        return _bridge_error(reason)

    def _refusal(
        self,
        name: Any,
        arguments: Any,
        target: CatalogEntry | None,
    ) -> str | None:
        if not isinstance(name, str) or not name:
            return "name must be a non-empty string"
        if target is None or name not in self._frozen_names:
            return f"unknown tool: {name}"
        current = _fingerprint(target.name, target.namespace, target.input_schema)
        if current != self._frozen_fingerprints[name]:
            return f"tool {name} is outside the Run's frozen catalog; search again"
        if not target.deferred:
            return (f"tool {name} is eager and is already in the declared tools list; "
                    "call it directly")
        if not isinstance(arguments, dict):
            return "arguments must be an object"
        return None


def _bridge_error(detail: str) -> dict[str, Any]:
    """A bridge refusal is a model-visible failed tool result, never a stream-fatal exception."""
    return {"content": f"Tool error: {detail}", "is_error": True}


def assemble_declared_tools(tools: Iterable[Any], context: AgentContext, *, enabled: bool | None = None) -> list[Any]:
    """Return the provider-facing tool table. With the switch off, the plain full table.

    With the switch on: eager tools + two bridge entries. Deferred tools remain reachable only
    through ``tool_call`` and their schemas only as ``tool_search`` output, so the declared list
    is byte-stable for a Run.
    """
    original = list(tools)
    if enabled is None:
        enabled = tool_search_enabled()
    if not enabled or not original:
        # A workspace-less Session (`toolMode=none`) reaches this seam with an empty table:
        # injecting bridge entries here
        # would give a none-mode Run a search capability over an empty catalogue.
        return original
    catalog = build_catalog(original)
    declared: list[Any] = []
    deferred = 0
    for entry in catalog:
        if entry.deferred:
            deferred += 1
        else:
            declared.append(entry.tool)
    declared.append(ToolSearchBridge(catalog))
    declared.append(ToolCallBridge(catalog))
    logger.info(
        "[LIFECYCLE] service=agent event=tool_catalog_declared runId={} declared={} deferred={} total={}",
        context.metadata.get("runId"),
        len(declared),
        deferred,
        len(catalog),
    )
    return declared
