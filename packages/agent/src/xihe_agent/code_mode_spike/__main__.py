"""Run the Phase 2 spike demo from the Agent package.

Usage: `uv run python -m xihe_agent.code_mode_spike`
"""

from __future__ import annotations

import asyncio
import json
from typing import Any

from xihe_agent.code_mode_spike.catalog import bindings_from_catalog
from xihe_agent.code_mode_spike.host import run_code_mode
from xihe_agent.tool_catalog import CatalogEntry

ECHO = CatalogEntry(
    tool=object(),
    name="echo",
    description="Return the supplied text.",
    input_schema={
        "type": "object",
        "properties": {"text": {"type": "string"}},
        "required": ["text"],
        "additionalProperties": False,
    },
    namespace="core",
    loading="eager",
    always_load=False,
    risk="low",
    display_name={"en": "Echo", "zh": "回显"},
    description_i18n={},
    fingerprint="spike-echo-fingerprint",
)


async def _echo(_name: str, arguments: dict[str, Any]) -> str:
    return str(arguments.get("text", ""))


async def main() -> None:
    entries = (ECHO,)
    result = await run_code_mode(
        "const seen = ALL_TOOLS.map((tool) => ({ name: tool.name, deferred: tool.deferred }));\n"
        "const value = await tools.echo({ text: 'hello' });\n"
        "text(JSON.stringify({ seen, value }));",
        bindings_from_catalog(entries),
        _echo,
        run_id="code-mode-phase2-spike",
    )
    print(json.dumps(result, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    asyncio.run(main())

