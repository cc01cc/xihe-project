"""Entry point for checkpoint-safe read tools: frozen bounds, reviewed schemas, projection.

The module keeps the public surface that callers (``tool_catalog``, ``handoff_tools``,
``mcp_client``, ``interfaces/tool``) import; the parts live in three lower modules so
neither the schema table nor the projections has to import the other:

* ``checkpoint_safe_limits`` — frozen bounds and the read/withheld tool-name registries;
* ``checkpoint_safe_schemas`` — the per-tool envelope schemas and ``schema_for_tool``;
* ``checkpoint_safe_projections`` — the mechanical output projections and the single
  ``project_read_tool_output`` entry point.

The checkpoint boundary only proves *shape*: an explicit field allowlist, a bounded
length/count, and a version string. It does not prove that an upstream tool is
trustworthy. Registration therefore has to be per tool and minimal — never a generic
"any MCP output" schema, and never for a write/credential tool. Unknown fields are
rejected (``additionalProperties: false`` at every object).
"""

from __future__ import annotations

from xihe_agent.adapters.checkpoint_safe_limits import (
    MAX_ENTRIES,
    MAX_ID_CHARS,
    MAX_MATCHES,
    MAX_NAME_CHARS,
    MAX_PARTICIPANTS,
    MAX_PATH_CHARS,
    MAX_REQUIRED_CHARS,
    MAX_SEARCH_RESULTS,
    MAX_TEXT_CHARS,
    READ_TOOL_NAMES,
    SCHEMA_VERSION,
    WITHHELD_TOOL_NAMES,
)
from xihe_agent.adapters.checkpoint_safe_projections import project_read_tool_output
from xihe_agent.adapters.checkpoint_safe_schemas import READ_TOOL_SCHEMAS, schema_for_tool

__all__ = [
    "MAX_ENTRIES",
    "MAX_ID_CHARS",
    "MAX_MATCHES",
    "MAX_NAME_CHARS",
    "MAX_PARTICIPANTS",
    "MAX_PATH_CHARS",
    "MAX_REQUIRED_CHARS",
    "MAX_SEARCH_RESULTS",
    "MAX_TEXT_CHARS",
    "READ_TOOL_NAMES",
    "READ_TOOL_SCHEMAS",
    "SCHEMA_VERSION",
    "WITHHELD_TOOL_NAMES",
    "project_read_tool_output",
    "schema_for_tool",
]
