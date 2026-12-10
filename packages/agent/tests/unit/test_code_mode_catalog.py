"""The code-mode spike must consume the same frozen catalog, with bounded search."""

from __future__ import annotations

from typing import Any

import pytest

from xihe_agent.code_mode_spike.catalog import bindings_from_catalog, bounded_search_result, js_name_for
from xihe_agent.code_mode_spike.gateway import GatewayError, ToolGateway
from xihe_agent.tool_catalog import MAX_SEARCH_OUTPUT_CHARS, CatalogEntry


def _entry(name: str, *, schema: dict[str, Any] | None = None, deferred: bool = False) -> CatalogEntry:
    return CatalogEntry(
        tool=object(),
        name=name,
        description=f"{name} description",
        input_schema=schema or {"type": "object", "properties": {}},
        namespace="core",
        loading="deferred" if deferred else "eager",
        always_load=False,
        risk="low",
        display_name={"en": name, "zh": name},
        description_i18n={},
        fingerprint=f"fp-{name}",
    )


def test_js_name_is_stable_and_collision_free() -> None:
    assert js_name_for("read-file") == "read_file"
    assert js_name_for("9lives") == "_9lives"
    bindings = bindings_from_catalog((_entry("a-b"), _entry("a_b")))
    assert [binding.js_name for binding in bindings] == ["a_b", "a_b_2"]


def test_bindings_come_from_catalog_fingerprints() -> None:
    bindings = bindings_from_catalog((_entry("echo", deferred=True),))
    assert bindings[0].name == "echo"
    assert bindings[0].fingerprint == "fp-echo"
    assert bindings[0].deferred is True
    assert bindings[0].parameters_json_schema == {"type": "object", "properties": {}}


def test_search_result_truncates_one_schema_and_total_output() -> None:
    huge = {"type": "object", "properties": {"x": {"type": "string", "description": "x" * 20_000}}}
    text = bounded_search_result("x", [_entry("huge", schema=huge)], 1)
    assert len(text) <= MAX_SEARCH_OUTPUT_CHARS
    assert '"truncated":true' in text or '"preview":' in text
    assert "schemaFingerprint" in text

    many = [_entry(f"tool-{index}") for index in range(20)]
    capped = bounded_search_result("tool", many, 20)
    assert len(capped) <= MAX_SEARCH_OUTPUT_CHARS
    assert '"omitted":' in capped


@pytest.mark.asyncio
async def test_gateway_requires_the_run_frozen_target() -> None:
    entry = _entry("echo")
    binding = bindings_from_catalog((entry,))[0]

    async def execute(_name: str, _arguments: dict[str, Any]) -> str:
        return "ok"

    gateway = ToolGateway((binding,), execute, frozen_catalog=(entry,))
    assert await gateway.dispatch(binding.js_name, {}) == "ok"

    tampered = binding.__class__(**{**binding.__dict__, "fingerprint": "changed"})
    with pytest.raises(GatewayError):
        await ToolGateway((tampered,), execute, frozen_catalog=(entry,)).dispatch(tampered.js_name, {})

