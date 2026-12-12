"""Mechanical projections from raw read-tool output to the checkpoint-safe envelope.

Each projector selects only the fields its reviewed schema declares and re-applies
the frozen bounds from ``checkpoint_safe_limits`` before the schema is consulted.
``project_read_tool_output`` is the single entry point: ``None`` means withhold.
"""

from __future__ import annotations

import json
from typing import Any

from xihe_agent.adapters.checkpoint_safe_limits import (
    MAX_ENTRIES,
    MAX_MATCHES,
    MAX_NAME_CHARS,
    MAX_PARTICIPANTS,
    MAX_PATH_CHARS,
    MAX_SEARCH_RESULTS,
    MAX_TEXT_CHARS,
)
from xihe_agent.adapters.checkpoint_safe_schemas import READ_TOOL_SCHEMAS
from xihe_agent.interfaces.tool import strict_json_loads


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
            _bounded_text(name, MAX_NAME_CHARS) for name in (body.get("default_to") or []) if isinstance(name, str)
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
        "matches": [_bounded_text(item, MAX_PATH_CHARS) for item in matches[:MAX_MATCHES] if isinstance(item, str)],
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
    text = content if isinstance(content, str) else json.dumps(content, ensure_ascii=False, sort_keys=True)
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
