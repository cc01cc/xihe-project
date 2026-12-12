"""Versioned checkpoint-safe output schemas for a fixed set of Agent/MCP read tools.

The checkpoint boundary only proves *shape*: an explicit field allowlist, a
bounded length/count, and a version string. It does not prove that an upstream
tool is trustworthy. Registration therefore has to be per tool and minimal —
never a generic "any MCP output" schema, and never for a write/credential tool.

All schemas here share the same envelope:

* ``status``: fixed enum (``ok``/``error``);
* ``isError``: protocol failure flag, carried separately from ``status``;
* tool-specific allowlisted fields with hard upper bounds.

Unknown fields are rejected (``additionalProperties: false`` at every object).
The projection functions (``checkpoint_safe_projections``) are deliberately
mechanical: they select only named fields and re-apply their own bounds before
the schema is consulted, so a provider-side shape change cannot turn into an
unbounded durable body.
"""

from __future__ import annotations

from typing import Any

from xihe_agent.adapters.checkpoint_safe_limits import (
    MAX_ENTRIES,
    MAX_ID_CHARS,
    MAX_MATCHES,
    MAX_NAME_CHARS,
    MAX_PARTICIPANTS,
    MAX_PATH_CHARS,
    MAX_SEARCH_RESULTS,
    MAX_TEXT_CHARS,
    SCHEMA_VERSION,
    WITHHELD_TOOL_NAMES,
)
from xihe_agent.interfaces.tool import CheckpointSafeToolSchema


def _envelope(fields: dict[str, Any], required: list[str]) -> dict[str, Any]:
    properties = {
        "status": {"type": "string", "enum": ["ok", "error"], "maxLength": 8},
        "isError": {"type": "boolean"},
        **fields,
    }
    return {
        "type": "object",
        "properties": properties,
        "required": ["status", *required],
        "additionalProperties": False,
    }


def _text(max_length: int = MAX_TEXT_CHARS) -> dict[str, Any]:
    return {"type": "string", "maxLength": max_length}


def _optional_text(max_length: int = MAX_TEXT_CHARS) -> dict[str, Any]:
    return _text(max_length)


def _file_info() -> dict[str, Any]:
    return {
        "type": "object",
        "properties": {
            "name": _text(MAX_NAME_CHARS),
            "path": _text(MAX_PATH_CHARS),
            "is_dir": {"type": "boolean"},
            "is_symlink": {"type": "boolean"},
            "size": {"type": "integer", "minimum": 0},
            "modified": _text(64),
            "created": _text(64),
        },
        "required": ["name", "path", "is_dir", "is_symlink", "size", "modified"],
        "additionalProperties": False,
    }


_COMMON_INPUT: dict[str, Any] = {
    "type": "object",
    "properties": {
        "path": _text(MAX_PATH_CHARS),
        "file_path": _text(MAX_PATH_CHARS),
        "pattern": _text(MAX_TEXT_CHARS),
        "offset": {"type": "integer", "minimum": 0},
        "limit": {"type": "integer", "minimum": 0},
        "query": _text(MAX_TEXT_CHARS),
        "rootId": _text(MAX_ID_CHARS),
        "root_id": _text(MAX_ID_CHARS),
    },
    "required": [],
    "additionalProperties": False,
}


def _read_input(*required: str) -> dict[str, Any]:
    return {
        "type": "object",
        "properties": dict(_COMMON_INPUT["properties"]),
        "required": list(required),
        "additionalProperties": False,
    }


READ_TOOL_SCHEMAS: dict[str, CheckpointSafeToolSchema] = {
    "list_session_participants": CheckpointSafeToolSchema(
        version=SCHEMA_VERSION,
        input_schema={
            "type": "object",
            "properties": {},
            "required": [],
            "additionalProperties": False,
        },
        output_schema=_envelope(
            {
                "participants": {
                    "type": "array",
                    "maxItems": MAX_PARTICIPANTS,
                    "items": {
                        "type": "object",
                        "properties": {
                            "display_name": _text(MAX_NAME_CHARS),
                            "kind": _text(32),
                            "role": _text(32),
                            "disabled": {"type": "boolean"},
                            "default_to": {"type": "boolean"},
                        },
                        "required": ["display_name", "kind", "role", "disabled", "default_to"],
                        "additionalProperties": False,
                    },
                },
                "default_to": {
                    "type": "array",
                    "maxItems": MAX_PARTICIPANTS,
                    "items": _text(MAX_NAME_CHARS),
                },
                "code": _text(64),
                "message": _text(MAX_TEXT_CHARS),
            },
            ["participants", "default_to"],
        ),
    ),
    "read_file": CheckpointSafeToolSchema(
        version=SCHEMA_VERSION,
        input_schema=_read_input("path"),
        output_schema=_envelope({"content": _text()}, ["content"]),
    ),
    "read_file_range": CheckpointSafeToolSchema(
        version=SCHEMA_VERSION,
        input_schema=_read_input("path"),
        output_schema=_envelope(
            {
                "content": _text(),
                "total_lines": {"type": "integer", "minimum": 0},
                "is_binary": {"type": "boolean"},
            },
            ["content", "total_lines", "is_binary"],
        ),
    ),
    "list_directory": CheckpointSafeToolSchema(
        version=SCHEMA_VERSION,
        input_schema=_read_input("path"),
        output_schema=_envelope(
            {
                "entries": {
                    "type": "array",
                    "maxItems": MAX_ENTRIES,
                    "items": _file_info(),
                },
            },
            ["entries"],
        ),
    ),
    "glob": CheckpointSafeToolSchema(
        version=SCHEMA_VERSION,
        input_schema=_read_input("pattern", "path"),
        output_schema=_envelope(
            {
                "matches": {
                    "type": "array",
                    "maxItems": MAX_MATCHES,
                    "items": _text(MAX_PATH_CHARS),
                },
            },
            ["matches"],
        ),
    ),
    "grep": CheckpointSafeToolSchema(
        version=SCHEMA_VERSION,
        input_schema=_read_input("pattern", "path"),
        output_schema=_envelope(
            {
                "matches": {
                    "type": "array",
                    "maxItems": MAX_MATCHES,
                    "items": {
                        "type": "object",
                        "properties": {
                            "file": _text(MAX_PATH_CHARS),
                            "line": {"type": "integer", "minimum": 0},
                            "column": {"type": "integer", "minimum": 0},
                            "content": _text(),
                        },
                        "required": ["file", "line", "column", "content"],
                        "additionalProperties": False,
                    },
                },
            },
            ["matches"],
        ),
    ),
    "get_file_info": CheckpointSafeToolSchema(
        version=SCHEMA_VERSION,
        input_schema=_read_input("path"),
        output_schema=_envelope(
            _file_info()["properties"],
            ["name", "path", "is_dir", "is_symlink", "size", "modified"],
        ),
    ),
    "tool_search": CheckpointSafeToolSchema(
        version=SCHEMA_VERSION,
        input_schema={
            "type": "object",
            "properties": {
                "query": _text(512),
                "limit": {"type": "integer", "minimum": 1, "maximum": MAX_SEARCH_RESULTS},
            },
            "required": ["query"],
            "additionalProperties": False,
        },
        output_schema=_envelope(
            {
                "query": _text(512),
                "total": {"type": "integer", "minimum": 0},
                "results": {
                    "type": "array",
                    "maxItems": MAX_SEARCH_RESULTS,
                    "items": {
                        "type": "object",
                        "properties": {
                            "name": _text(MAX_NAME_CHARS),
                            "namespace": _text(64),
                            "description": _text(MAX_TEXT_CHARS),
                            "risk": _text(32),
                            "schemaFingerprint": _text(64),
                            "inputSchemaJson": _text(MAX_TEXT_CHARS),
                        },
                        "required": [
                            "name",
                            "namespace",
                            "description",
                            "risk",
                            "schemaFingerprint",
                            "inputSchemaJson",
                        ],
                        "additionalProperties": False,
                    },
                },
                "omitted": {"type": "integer", "minimum": 0},
                "note": _text(256),
            },
            ["query", "total", "results", "omitted"],
        ),
    ),
}


def schema_for_tool(name: str) -> CheckpointSafeToolSchema | None:
    """Return the reviewed schema for a read tool; everything else is withheld."""
    if name in WITHHELD_TOOL_NAMES:
        return None
    return READ_TOOL_SCHEMAS.get(name)
