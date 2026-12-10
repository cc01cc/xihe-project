"""task-2227: the stable search/call bridge.

The first schema must contain only eager tools plus ``tool_search`` and ``tool_call``; deferred
schemas are output-only. ``tool_call`` must not create a second privilege path: it invokes the
same MCP tool, which means the normal CP tools/call (and its approval gate) is what the model
reaches.
"""

from __future__ import annotations

import asyncio
from types import SimpleNamespace

import pytest

import xihe_agent.tool_catalog as catalog


def _entry(namespace: str, loading: str, always_load: bool = False) -> dict:
    return {
        "namespace": namespace,
        "loading": loading,
        "alwaysLoad": always_load,
        "risk": "high",
        "displayName": {"en": "name", "zh": "名称"},
        "description": {"en": "description", "zh": "描述"},
    }


def _tool(name: str, schema: dict, entry: dict, execute=None):
    base = SimpleNamespace(name=name, metadata={"mcp": {"tool": {"_meta": {"xihe/catalog": entry}}}})
    spec = SimpleNamespace(name=name, description=f"{name} description", input_schema=schema)
    async def default_execute(arguments, context):
        return {"content": f"called:{arguments}"}
    return SimpleNamespace(spec=spec, base_tool=base, execute=execute or default_execute)


@pytest.fixture
def context():
    return SimpleNamespace(metadata={"runId": "run-1"}, runtime_state={})


def _catalog_tools() -> list:
    return [
        _tool("read_file", {"type": "object"}, _entry("core", "eager")),
        _tool(
            "vendor_lookup",
            {"type": "object", "properties": {"q": {"type": "string"}}},
            _entry("mcp:vendor", "deferred"),
        ),
        _tool(
            "video_render",
            {"type": "object"},
            _entry("media", "eager", always_load=True),
        ),
    ]


def test_declared_table_has_eager_plus_bridge_and_no_deferred_schema(context):
    declared = catalog.assemble_declared_tools(_catalog_tools(), context)
    names = [tool.spec.name for tool in declared]

    assert names == ["read_file", "video_render", "tool_search", "tool_call"]
    assert "vendor_lookup" not in names
    for tool in declared:
        assert tool.spec.input_schema["type"] == "object"


def test_kill_switch_returns_the_legacy_full_table(context, monkeypatch):
    monkeypatch.setenv(catalog.TOOL_SEARCH_ENABLED_ENV, "0")
    tools = _catalog_tools()
    assert catalog.assemble_declared_tools(tools, context) == tools


def test_default_is_enabled(monkeypatch):
    monkeypatch.delenv(catalog.TOOL_SEARCH_ENABLED_ENV, raising=False)
    assert catalog.tool_search_enabled() is True


def test_search_only_returns_tools_in_this_runs_catalog(context):
    declared = catalog.assemble_declared_tools(_catalog_tools(), context)
    search = next(tool for tool in declared if tool.spec.name == catalog.SEARCH_TOOL_NAME)

    result = asyncio.run(search.execute({"query": "vendor"}, context))
    payload = result["content"].split("\n", 1)[1]
    import json
    parsed = json.loads(payload)

    assert [row["name"] for row in parsed["results"]] == ["vendor_lookup"]
    assert "read_file" not in result["content"]


def test_search_result_carries_schema_and_fingerprint(context):
    declared = catalog.assemble_declared_tools(_catalog_tools(), context)
    search = next(tool for tool in declared if tool.spec.name == catalog.SEARCH_TOOL_NAME)
    result = asyncio.run(search.execute({"query": "vendor"}, context))
    import json
    parsed = json.loads(result["content"].split("\n", 1)[1])
    row = parsed["results"][0]

    assert row["inputSchema"]["properties"]["q"]["type"] == "string"
    assert row["schemaFingerprint"] == context.runtime_state[catalog.SEARCH_RESULT_STATE]["vendor_lookup"]


def test_tool_call_refuses_an_unsearched_tool(context):
    declared = catalog.assemble_declared_tools(_catalog_tools(), context)
    call = next(tool for tool in declared if tool.spec.name == catalog.CALL_TOOL_NAME)

    result = asyncio.run(call.execute(
        {"name": "vendor_lookup", "arguments": {}, "schemaFingerprint": "x"}, context
    ))
    assert result["is_error"] is True
    assert "search first" in result["content"]


def test_tool_call_refuses_a_stale_fingerprint(context):
    declared = catalog.assemble_declared_tools(_catalog_tools(), context)
    search = next(tool for tool in declared if tool.spec.name == catalog.SEARCH_TOOL_NAME)
    call = next(tool for tool in declared if tool.spec.name == catalog.CALL_TOOL_NAME)
    asyncio.run(search.execute({"query": "vendor"}, context))

    result = asyncio.run(call.execute(
        {"name": "vendor_lookup", "arguments": {}, "schemaFingerprint": "deadbeef"}, context
    ))
    assert result["is_error"] is True
    assert "schema changed" in result["content"]


def test_tool_call_invokes_the_original_tool_path(context):
    calls: list[dict] = []

    async def execute(arguments, ctx):
        calls.append(arguments)
        return {"content": "vendor-ok", "is_error": False}

    tools = _catalog_tools()
    tools[1] = _tool(
        "vendor_lookup",
        {"type": "object", "properties": {"q": {"type": "string"}}},
        _entry("mcp:vendor", "deferred"),
        execute,
    )
    declared = catalog.assemble_declared_tools(tools, context)
    search = next(tool for tool in declared if tool.spec.name == catalog.SEARCH_TOOL_NAME)
    call = next(tool for tool in declared if tool.spec.name == catalog.CALL_TOOL_NAME)
    asyncio.run(search.execute({"query": "vendor"}, context))
    fingerprint = context.runtime_state[catalog.SEARCH_RESULT_STATE]["vendor_lookup"]

    result = asyncio.run(call.execute(
        {"name": "vendor_lookup", "arguments": {"q": "44"}, "schemaFingerprint": fingerprint}, context
    ))
    assert result["content"] == "vendor-ok"
    assert calls == [{"q": "44"}]


def test_tool_call_keeps_cp_refusal_and_approval_semantics(context):
    """The bridge must surface the original call result, not invent a local bypass.

    A CP policy denial arrives as the ordinary failed MCP tool result; an approval gate raises
    the same ``ApprovalTerminalError`` the MCP tool raises. Both must still be the thing the
    model and the runner see after the bridge.
    """
    from xihe_agent.adapters.approval_tool import ApprovalTerminalError

    async def denied(arguments, ctx):
        return {"content": "Tool error: policy denied (403)", "is_error": True, "refusal_code": "deny"}

    tools = _catalog_tools()
    tools[1] = _tool("vendor_lookup", {"type": "object"}, _entry("mcp:vendor", "deferred"), denied)
    declared = catalog.assemble_declared_tools(tools, context)
    search = next(tool for tool in declared if tool.spec.name == catalog.SEARCH_TOOL_NAME)
    call = next(tool for tool in declared if tool.spec.name == catalog.CALL_TOOL_NAME)
    asyncio.run(search.execute({"query": "vendor"}, context))
    fingerprint = context.runtime_state[catalog.SEARCH_RESULT_STATE]["vendor_lookup"]

    result = asyncio.run(call.execute(
        {"name": "vendor_lookup", "arguments": {}, "schemaFingerprint": fingerprint}, context
    ))
    assert result["is_error"] is True
    assert result["refusal_code"] == "deny"
    assert result["content"] == "Tool error: policy denied (403)"

    async def gated(arguments, ctx):
        raise ApprovalTerminalError("APPROVAL_REQUIRED")

    tools[1] = _tool("vendor_lookup", {"type": "object"}, _entry("mcp:vendor", "deferred"), gated)
    declared = catalog.assemble_declared_tools(tools, context)
    call = next(tool for tool in declared if tool.spec.name == catalog.CALL_TOOL_NAME)
    with pytest.raises(ApprovalTerminalError):
        asyncio.run(call.execute(
            {"name": "vendor_lookup", "arguments": {}, "schemaFingerprint": fingerprint}, context
        ))


def test_tool_call_refuses_an_eager_tool(context):
    declared = catalog.assemble_declared_tools(_catalog_tools(), context)
    call = next(tool for tool in declared if tool.spec.name == catalog.CALL_TOOL_NAME)

    result = asyncio.run(call.execute(
        {"name": "read_file", "arguments": {}, "schemaFingerprint": "x"}, context
    ))
    assert result["is_error"] is True
    assert "eager" in result["content"]


def test_none_mode_gets_no_bridge_entries(context):
    declared = catalog.assemble_declared_tools([], context)
    assert declared == []


def test_feature_off_keeps_every_discovered_tool_visible(context, monkeypatch):
    monkeypatch.setenv(catalog.TOOL_SEARCH_ENABLED_ENV, "false")
    tools = _catalog_tools()
    declared = catalog.assemble_declared_tools(tools, context)
    assert [tool.spec.name for tool in declared] == [tool.spec.name for tool in tools]
