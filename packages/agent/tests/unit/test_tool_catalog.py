"""task-2230: the CP catalog projection and stable bridge must stay bounded and fail closed."""

from __future__ import annotations

import asyncio
import json
from types import SimpleNamespace
from typing import Any

import pytest

import xihe_agent.tool_catalog as catalog


def _entry(
    namespace: str,
    loading: str,
    *,
    always_load: bool = False,
    description_zh: str = "描述",
) -> dict[str, Any]:
    return {
        "namespace": namespace,
        "loading": loading,
        "alwaysLoad": always_load,
        "risk": "medium",
        "displayName": {"en": "Name", "zh": "名称"},
        "description": {"en": "description", "zh": description_zh},
    }


def _tool(
    name: str,
    schema: dict[str, Any] | None = None,
    meta: dict[str, Any] | None = None,
    execute: Any = None,
) -> SimpleNamespace:
    base = SimpleNamespace(
        name=name,
        metadata={"mcp": {"tool": {"_meta": {"xihe/catalog": meta or {}}}}} if meta else {},
    )
    spec = SimpleNamespace(
        name=name,
        description=f"{name} description",
        input_schema=schema if schema is not None else {"type": "object", "properties": {}},
    )

    async def default_execute(arguments: dict[str, Any], _context: Any) -> dict[str, Any]:
        return {"content": f"called:{name}:{json.dumps(arguments, sort_keys=True)}"}

    return SimpleNamespace(spec=spec, base_tool=base, execute=execute or default_execute)


def _context(run_id: str = "run-catalog") -> SimpleNamespace:
    return SimpleNamespace(metadata={"runId": run_id}, runtime_state={})


def _search(catalog_tools: list[Any]) -> Any:
    declared = catalog.assemble_declared_tools(catalog_tools, _context())
    return next(tool for tool in declared if tool.spec.name == catalog.SEARCH_TOOL_NAME)


def _call(catalog_tools: list[Any], context: Any) -> Any:
    declared = catalog.assemble_declared_tools(catalog_tools, context)
    return next(tool for tool in declared if tool.spec.name == catalog.CALL_TOOL_NAME)


def _payload(result: dict[str, Any]) -> dict[str, Any]:
    return json.loads(result["content"].split("\n", 1)[1])


def test_eager_deferred_and_always_load_grouping() -> None:
    tools = [
        _tool("read_file", meta=_entry("core", "eager")),
        _tool("vendor_lookup", meta=_entry("mcp:vendor", "deferred")),
        _tool("video_render", meta=_entry("media", "eager", always_load=True)),
    ]
    entries = catalog.build_catalog(tools)
    assert [(entry.name, entry.deferred) for entry in entries] == [
        ("read_file", False),
        ("vendor_lookup", True),
        ("video_render", False),
    ]


def test_always_load_overrides_deferred_loading() -> None:
    entry = catalog.build_catalog(
        [_tool("video_render", meta=_entry("media", "deferred", always_load=True))]
    )[0]
    assert entry.loading == "deferred"
    assert entry.always_load is True
    assert entry.deferred is False


def test_tool_without_catalog_metadata_stays_eager() -> None:
    entry = catalog.build_catalog([_tool("legacy_tool")])[0]
    assert entry.loading == "eager"
    assert entry.namespace == "core"
    assert entry.risk == "high"


def test_duplicate_names_keep_the_first_grant() -> None:
    first = _tool("vendor_lookup", meta=_entry("mcp:first", "deferred"))
    second = _tool("vendor_lookup", meta=_entry("mcp:second", "deferred"))
    entries = catalog.build_catalog([first, second])
    assert len(entries) == 1
    assert entries[0].tool is first


def test_reserved_bridge_names_are_ignored() -> None:
    entries = catalog.build_catalog([
        _tool(catalog.SEARCH_TOOL_NAME),
        _tool(catalog.CALL_TOOL_NAME),
        _tool("real_tool"),
    ])
    assert [entry.name for entry in entries] == ["real_tool"]


def test_bm25_orders_by_name_and_description_relevance() -> None:
    tools = [
        _tool("pdf_reader", meta=_entry("documents", "deferred", description_zh="读取 PDF 文档")),
        _tool("weather_lookup", meta=_entry("web", "deferred", description_zh="查询天气")),
        _tool("read_file", meta=_entry("core", "eager", description_zh="读取文件")),
    ]
    entries = catalog.build_catalog(tools)
    matches = catalog._bm25("pdf", entries, 10)
    assert [entry.name for entry in matches][:2] == ["pdf_reader"]


def test_exact_name_match_gets_a_bonus() -> None:
    tools = [
        _tool("vendor_lookup", meta=_entry("mcp:vendor", "deferred")),
        _tool("lookup_vendor_history", meta=_entry("mcp:vendor", "deferred")),
    ]
    entries = catalog.build_catalog(tools)
    matches = catalog._bm25("vendor_lookup", entries, 10)
    assert matches[0].name == "vendor_lookup"


def test_search_limit_cannot_exceed_twenty() -> None:
    tools = [_tool(f"tool_{index}", meta=_entry("bulk", "deferred")) for index in range(30)]
    search = _search(tools)
    result = asyncio.run(search.execute({"query": "tool", "limit": 999}, _context()))
    assert len(_payload(result)["results"]) <= catalog.MAX_SEARCH_RESULTS


def test_fingerprint_is_stable_and_changes_with_schema() -> None:
    schema = {"type": "object", "properties": {"q": {"type": "string"}}}
    entry_a = catalog.build_catalog([_tool("vendor_lookup", schema, _entry("mcp:vendor", "deferred"))])[0]
    entry_b = catalog.build_catalog([_tool("vendor_lookup", dict(schema), _entry("mcp:vendor", "deferred"))])[0]
    number_schema = {"type": "object", "properties": {"q": {"type": "number"}}}
    entry_c = catalog.build_catalog(
        [_tool("vendor_lookup", number_schema, _entry("mcp:vendor", "deferred"))]
    )[0]
    assert entry_a.fingerprint == entry_b.fingerprint
    assert entry_a.fingerprint != entry_c.fingerprint
    assert len(entry_a.fingerprint) == 32


def test_call_refuses_an_eager_tool() -> None:
    context = _context()
    call = _call([_tool("read_file", meta=_entry("core", "eager"))], context)
    result = asyncio.run(call.execute(
        {"name": "read_file", "arguments": {}, "schemaFingerprint": "any"}, context
    ))
    assert result["is_error"] is True
    assert "eager" in result["content"]


def test_call_refuses_before_search() -> None:
    context = _context()
    call = _call([_tool("vendor_lookup", meta=_entry("mcp:vendor", "deferred"))], context)
    result = asyncio.run(call.execute(
        {"name": "vendor_lookup", "arguments": {}, "schemaFingerprint": "any"}, context
    ))
    assert result["is_error"] is True
    assert "search first" in result["content"]


def test_call_refuses_a_stale_fingerprint() -> None:
    context = _context()
    tools = [_tool("vendor_lookup", meta=_entry("mcp:vendor", "deferred"))]
    call = _call(tools, context)
    search = _search(tools)
    asyncio.run(search.execute({"query": "vendor"}, context))
    result = asyncio.run(call.execute(
        {"name": "vendor_lookup", "arguments": {}, "schemaFingerprint": "not-the-search-result"}, context
    ))
    assert result["is_error"] is True
    assert "schema changed" in result["content"]


def test_call_refuses_a_name_outside_the_frozen_catalog() -> None:
    context = _context()
    tools = [_tool("vendor_lookup", meta=_entry("mcp:vendor", "deferred"))]
    call = _call(tools, context)
    result = asyncio.run(call.execute(
        {"name": "other_tool", "arguments": {}, "schemaFingerprint": "any"}, context
    ))
    assert result["is_error"] is True
    assert "unknown tool" in result["content"]


def test_call_refuses_a_catalog_mutated_after_freeze() -> None:
    context = _context()
    entry = catalog.build_catalog([_tool("vendor_lookup", meta=_entry("mcp:vendor", "deferred"))])[0]
    call = catalog.ToolCallBridge([entry])
    entry.tool.spec.input_schema["properties"]["late"] = {"type": "string"}
    context.runtime_state[catalog.SEARCH_RESULT_STATE] = {"vendor_lookup": entry.fingerprint}
    result = asyncio.run(call.execute(
        {"name": "vendor_lookup", "arguments": {}, "schemaFingerprint": entry.fingerprint}, context
    ))
    assert result["is_error"] is True
    assert "frozen catalog" in result["content"]


def test_call_invokes_the_same_tool_object() -> None:
    calls: list[dict[str, Any]] = []

    async def execute(arguments: dict[str, Any], _context: Any) -> dict[str, Any]:
        calls.append(arguments)
        return {"content": "vendor-ok", "is_error": False, "refusal_code": "none"}

    context = _context()
    tools = [_tool("vendor_lookup", meta=_entry("mcp:vendor", "deferred"), execute=execute)]
    search = _search(tools)
    call = _call(tools, context)
    asyncio.run(search.execute({"query": "vendor"}, context))
    fingerprint = context.runtime_state[catalog.SEARCH_RESULT_STATE]["vendor_lookup"]
    result = asyncio.run(call.execute(
        {"name": "vendor_lookup", "arguments": {"q": "44"}, "schemaFingerprint": fingerprint}, context
    ))
    assert result == {"content": "vendor-ok", "is_error": False, "refusal_code": "none"}
    assert calls == [{"q": "44"}]


def test_search_truncates_one_large_schema_and_caps_total_output() -> None:
    huge = {"type": "object", "properties": {"blob": {"type": "string", "description": "x" * 10_000}}}
    context = _context()
    search = _search([_tool("huge_tool", huge, _entry("bulk", "deferred"))])
    result = asyncio.run(search.execute({"query": "huge"}, context))
    body = result["content"]
    assert len(body) <= catalog.MAX_SEARCH_OUTPUT_CHARS
    row = _payload(result)["results"][0]
    assert row["inputSchema"]["truncated"] is True
    assert row["inputSchema"]["originalChars"] > catalog.MAX_SEARCH_SCHEMA_CHARS
    assert row["schemaFingerprint"] == context.runtime_state[catalog.SEARCH_RESULT_STATE]["huge_tool"]


def test_search_caps_total_output_across_many_results() -> None:
    schema = {"type": "object", "properties": {"q": {"type": "string", "description": "y" * 2_000}}}
    tools = [_tool(f"bulk_tool_{index}", schema, _entry("bulk", "deferred")) for index in range(20)]
    context = _context()
    search = _search(tools)
    result = asyncio.run(search.execute({"query": "bulk", "limit": 20}, context))
    assert len(result["content"]) <= catalog.MAX_SEARCH_OUTPUT_CHARS
    payload = _payload(result)
    assert payload["total"] == 20
    assert payload.get("omitted", 0) > 0


def test_search_total_cap_binds_even_if_no_single_schema_exceeds_its_limit() -> None:
    schema = {
        "type": "object",
        "properties": {
            f"p{index}": {"type": "string", "description": "z" * 1_800}
            for index in range(3)
        },
    }
    tools = [_tool(f"caps_tool_{index}", schema, _entry("caps", "deferred")) for index in range(20)]
    context = _context()
    search = _search(tools)
    result = asyncio.run(search.execute({"query": "caps", "limit": 20}, context))
    assert len(result["content"]) <= catalog.MAX_SEARCH_OUTPUT_CHARS
    assert _payload(result)["omitted"] > 0


def test_kill_switch_returns_the_full_table_including_deferred(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv(catalog.TOOL_SEARCH_ENABLED_ENV, "0")
    tools = [
        _tool("read_file", meta=_entry("core", "eager")),
        _tool("vendor_lookup", meta=_entry("mcp:vendor", "deferred")),
    ]
    declared = catalog.assemble_declared_tools(tools, _context())
    assert [tool.spec.name for tool in declared] == ["read_file", "vendor_lookup"]
    assert catalog.SEARCH_TOOL_NAME not in [tool.spec.name for tool in declared]


def test_empty_catalog_gets_no_bridge_entries() -> None:
    assert catalog.assemble_declared_tools([], _context()) == []
