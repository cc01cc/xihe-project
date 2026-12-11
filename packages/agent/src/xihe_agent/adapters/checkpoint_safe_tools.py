"""Versioned checkpoint-safe schemas for a fixed set of Agent/MCP read tools.

The checkpoint boundary only proves *shape*: an explicit field allowlist, a
bounded length/count, and a version string. It does not prove that an upstream
tool is trustworthy. Registration therefore has to be per tool and minimal —
never a generic "any MCP output" schema, and never for a write/credential tool.

All schemas here share the same envelope:

* ``status``: fixed enum (``ok``/``error``);
* ``isError``: protocol failure flag, carried separately from ``status``;
* tool-specific allowlisted fields with hard upper bounds.

Unknown fields are rejected (``additionalProperties: false`` at every object).
The projection functions below are deliberately mechanical: they select only
named fields and re-apply their own bounds before the schema is consulted, so a
provider-side shape change cannot turn into an unbounded durable body.
"""

from __future__ import annotations

import json
from typing import Any

from xihe_agent.interfaces.tool import CheckpointSafeToolSchema, strict_json_loads

SCHEMA_VERSION = "xihe.read-tool-envelope.v1"

# Frozen bounds. 4096 characters is the existing model-preview budget; keeping
# the durable field at or below it means a persisted read is never larger than
# what the current turn already carries.
MAX_TEXT_CHARS = 4096
MAX_ID_CHARS = 512
MAX_PATH_CHARS = 1024
MAX_NAME_CHARS = 512
MAX_ENTRIES = 256
MAX_MATCHES = 256
MAX_PARTICIPANTS = 256
MAX_SEARCH_RESULTS = 20
MAX_REQUIRED_CHARS = 128

READ_TOOL_NAMES = frozenset(
    {
        "list_session_participants",
        "read_file",
        "read_file_range",
        "list_directory",
        "grep",
        "glob",
        "get_file_info",
        "tool_search",
    }
)

# Explicitly withheld. The rejection list is part of the contract: adding a
# write tool here without a reviewed schema would hand it arbitrary durable
# output. This list is also asserted by tests.
WITHHELD_TOOL_NAMES = frozenset(
    {
        "write_file",
        "edit_file",
        "apply_patch",
        "delete_file",
        "delete_directory",
        "move_file",
        "copy_file",
        "mkdir",
        "execute_command",
        "start_background_process",
        "acquire_credential",
        "spawn_agent",
        "dispatch_agent_task",
    }
)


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


_COMMON_INPUT = {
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
                            "name", "namespace", "description", "risk", "schemaFingerprint",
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


def _bounded_text(value: Any, limit: int = MAX_TEXT_CHARS) -> str:
    if not isinstance(value, str):
        return ""
    return value if len(value) <= limit else value[: limit - 24] + "\n[truncated]"


def _json_body(content: str) -> Any:
    """Parse strict JSON; also accept the tool_search explanatory prefix."""
    try:
        return strict_json_loads(content)
    except ValueError:
        pass
    if "\n" in content:
        first, rest = content.split("\n", 1)
        if first.startswith("Tool search results"):
            try:
                return strict_json_loads(rest)
            except ValueError:
                return None
    return None


def _status(is_error: bool, body_status: Any = None) -> str:
    return "error" if is_error or body_status == "error" else "ok"


def _required_list(body: dict[str, Any], key: str) -> list[Any] | None:
    value = body.get(key)
    return value if isinstance(value, list) else None


def _project_roster(body: dict[str, Any], is_error: bool) -> dict[str, Any] | None:
    participants = body.get("participants")
    if participants is None and body.get("status") == "error":
        participants = []
    if not isinstance(participants, list):
        return None
    rows: list[dict[str, Any]] = []
    for peer in participants[:MAX_PARTICIPANTS]:
        if not isinstance(peer, dict):
            continue
        rows.append(
            {
                "display_name": _bounded_text(peer.get("display_name"), MAX_NAME_CHARS),
                "kind": _bounded_text(peer.get("kind"), 32),
                "role": _bounded_text(peer.get("role"), 32),
                "disabled": bool(peer.get("disabled")),
                "default_to": bool(peer.get("default_to")),
            }
        )
    result: dict[str, Any] = {
        "status": _status(is_error, body.get("status")),
        "isError": bool(is_error),
        "participants": rows,
        "default_to": [
            _bounded_text(name, MAX_NAME_CHARS)
            for name in (body.get("default_to") or [])
            if isinstance(name, str)
        ][:MAX_PARTICIPANTS],
    }
    if isinstance(body.get("code"), str):
        result["code"] = _bounded_text(body.get("code"), 64)
    if isinstance(body.get("message"), str):
        result["message"] = _bounded_text(body.get("message"))
    return result


def _project_read_file_range(body: dict[str, Any], is_error: bool) -> dict[str, Any]:
    return {
        "status": _status(is_error),
        "isError": bool(is_error),
        "content": _bounded_text(body.get("content")),
        "total_lines": int(body.get("total_lines") or 0),
        "is_binary": bool(body.get("is_binary")),
    }


def _project_list_directory(body: dict[str, Any], is_error: bool) -> dict[str, Any] | None:
    entries = _required_list(body, "entries")
    if entries is None:
        return None
    return {
        "status": _status(is_error),
        "isError": bool(is_error),
        "entries": _project_file_infos(entries),
    }


def _project_glob(body: dict[str, Any], is_error: bool) -> dict[str, Any] | None:
    matches = _required_list(body, "matches")
    if matches is None:
        return None
    return {
        "status": _status(is_error),
        "isError": bool(is_error),
        "matches": [
            _bounded_text(item, MAX_PATH_CHARS)
            for item in matches[:MAX_MATCHES]
            if isinstance(item, str)
        ],
    }


def _project_grep(body: dict[str, Any], is_error: bool) -> dict[str, Any] | None:
    matches = _required_list(body, "matches")
    if matches is None:
        return None
    rows: list[dict[str, Any]] = []
    for item in matches[:MAX_MATCHES]:
        if not isinstance(item, dict):
            continue
        rows.append(
            {
                "file": _bounded_text(item.get("file"), MAX_PATH_CHARS),
                "line": int(item.get("line") or 0),
                "column": int(item.get("column") or 0),
                "content": _bounded_text(item.get("content")),
            }
        )
    return {"status": _status(is_error), "isError": bool(is_error), "matches": rows}


def _project_tool_search(body: dict[str, Any], is_error: bool) -> dict[str, Any] | None:
    results = _required_list(body, "results")
    if results is None:
        return None
    rows: list[dict[str, Any]] = []
    for item in results[:MAX_SEARCH_RESULTS]:
        if not isinstance(item, dict):
            continue
        schema = item.get("inputSchema")
        rows.append(
            {
                "name": _bounded_text(item.get("name"), MAX_NAME_CHARS),
                "namespace": _bounded_text(item.get("namespace"), 64),
                "description": _bounded_text(item.get("description")),
                "risk": _bounded_text(item.get("risk"), 32),
                "schemaFingerprint": _bounded_text(item.get("schemaFingerprint"), 64),
                "inputSchemaJson": _bounded_text(
                    json.dumps(schema, ensure_ascii=False, sort_keys=True, separators=(",", ":")),
                ),
            }
        )
    result: dict[str, Any] = {
        "status": _status(is_error),
        "isError": bool(is_error),
        "query": _bounded_text(body.get("query"), 512),
        "total": int(body.get("total") or 0),
        "results": rows,
        "omitted": int(body.get("omitted") or 0),
    }
    if isinstance(body.get("note"), str):
        result["note"] = _bounded_text(body.get("note"), 256)
    return result


_BODY_PROJECTORS = {
    "read_file_range": _project_read_file_range,
    "list_directory": _project_list_directory,
    "glob": _project_glob,
    "grep": _project_grep,
    "tool_search": _project_tool_search,
}


def project_read_tool_output(name: str, content: Any, *, is_error: bool = False) -> dict[str, Any] | None:
    """Build a minimal object for a registered read tool, or ``None`` to withhold.

    ``None`` is deliberate for a malformed body: the adapter then emits the
    existing "validation failed" placeholder instead of inventing a shape.
    """
    if name not in READ_TOOL_SCHEMAS:
        return None
    text = content if isinstance(content, str) else json.dumps(
        content, ensure_ascii=False, sort_keys=True
    )
    if name == "read_file":
        return {
            "status": _status(is_error),
            "isError": bool(is_error),
            "content": _bounded_text(text),
        }
    body = _json_body(text)
    if not isinstance(body, dict):
        return None
    if name == "list_session_participants":
        return _project_roster(body, is_error)
    if name == "get_file_info":
        return {
            "status": _status(is_error),
            "isError": bool(is_error),
            **_project_file_info(body),
        }
    projector = _BODY_PROJECTORS.get(name)
    return projector(body, is_error) if projector is not None else None


def _project_file_info(value: Any) -> dict[str, Any]:
    if not isinstance(value, dict):
        return {}
    return {
        "name": _bounded_text(value.get("name"), MAX_NAME_CHARS),
        "path": _bounded_text(value.get("path"), MAX_PATH_CHARS),
        "is_dir": bool(value.get("is_dir")),
        "is_symlink": bool(value.get("is_symlink")),
        "size": int(value.get("size") or 0),
        "modified": _bounded_text(value.get("modified"), 64),
        **({"created": _bounded_text(value.get("created"), 64)} if isinstance(value.get("created"), str) else {}),
    }


def _project_file_infos(values: list[Any]) -> list[dict[str, Any]]:
    result: list[dict[str, Any]] = []
    for value in values[:MAX_ENTRIES]:
        info = _project_file_info(value)
        if info.get("name") or info.get("path"):
            result.append(info)
    return result
