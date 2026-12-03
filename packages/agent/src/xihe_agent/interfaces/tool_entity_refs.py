"""Normalize navigable entity references carried by tool results.

The wire shape is intentionally small:

``entityRefs: [{kind, id, workspaceId?, label?}]``

Only the five product entity kinds are emitted. Unknown kinds, URL/path-like
ids, credential-shaped labels, and malformed values are dropped; the original
tool result remains the plain-text fallback. This module never reads or rewrites
the unrelated numeric ``refs`` field used by some tools (for example browser
snapshots).
"""

from __future__ import annotations

import json
import re
from collections.abc import Mapping, Sequence
from typing import Any

TOOL_RESULT_ENTITY_REFS_KEY = "entityRefs"
MAX_ENTITY_REFS = 20

_KINDS = frozenset({"task", "decision", "calendar", "session", "run"})
_SAFE_ID = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,127}\Z")
_URI_LABEL = re.compile(r"(?i)(?:https?|file|javascript|data|mailto):")
_SECRET_LABEL = re.compile(
    r"(?i)(?:sk-[A-Za-z0-9_-]{12,}|Bearer\s+\S{8,}|AKIA[0-9A-Z]{16}|"
    r"(?:api[_-]?key|access[_-]?token|secret[_-]?key|client[_-]?secret|password)"
    r"\s*[=:]\s*\S+)"
)
_MAX_LABEL_CHARS = 200
_MAX_DEPTH = 6


def normalize_entity_refs(
    value: Any,
    *,
    tool_name: str | None = None,
    workspace_id: str | None = None,
) -> list[dict[str, str]]:
    """Return safe, de-duplicated refs from a tool result or event payload."""

    refs: list[dict[str, str]] = []
    seen: set[int] = set()
    _collect(
        value,
        context_kind=None,
        tool_kind=_tool_kind(tool_name),
        workspace_context=_safe_id(workspace_id),
        refs=refs,
        seen=seen,
        depth=0,
    )
    return refs


def merge_entity_refs(
    *groups: Sequence[Mapping[str, Any]] | None,
) -> list[dict[str, str]]:
    """Merge already-normalized ref groups without widening any field."""

    refs: list[dict[str, str]] = []
    for group in groups:
        if not isinstance(group, Sequence) or isinstance(group, (str, bytes)):
            continue
        for item in group:
            if isinstance(item, Mapping):
                _add(_wire_ref(item, None), refs)
    return refs


def attach_entity_refs_to_text(value: Any, refs: Sequence[Mapping[str, Any]]) -> Any:
    """Put normalized refs at the front of a JSON-object tool result.

    Non-JSON text is returned byte-for-byte unchanged. JSON arrays are also
    unchanged because they have no object slot for the contract field. This is
    what makes the refs survive the existing bounded-preview storage path.
    """

    if not refs:
        return value
    parsed: Any = value
    if isinstance(value, str):
        parsed = _decode_json(value)
    if not isinstance(parsed, Mapping):
        return value
    if TOOL_RESULT_ENTITY_REFS_KEY in parsed:
        # Preserve producer-owned arrays verbatim, including unknown kinds that
        # must still be visible as plain text. The live event still carries the
        # separately normalized top-level refs.
        return value
    enriched: dict[str, Any] = {
        TOOL_RESULT_ENTITY_REFS_KEY: list(refs),
        **{str(key): item for key, item in parsed.items()},
    }
    if isinstance(value, str):
        return json.dumps(enriched, ensure_ascii=False, separators=(",", ":"))
    return enriched


def _collect(
    value: Any,
    *,
    context_kind: str | None,
    tool_kind: str | None,
    workspace_context: str | None,
    refs: list[dict[str, str]],
    seen: set[int],
    depth: int,
) -> None:
    if value is None or depth > _MAX_DEPTH or len(refs) >= MAX_ENTITY_REFS:
        return
    if isinstance(value, str):
        parsed = _decode_json(value)
        if parsed is not None and parsed is not value:
            _collect(parsed, context_kind=context_kind, tool_kind=tool_kind,
                     workspace_context=workspace_context, refs=refs,
                     seen=seen, depth=depth + 1)
        return
    if isinstance(value, Sequence) and not isinstance(value, (bytes, bytearray)):
        for item in value:
            _collect(item, context_kind=context_kind, tool_kind=tool_kind,
                     workspace_context=workspace_context, refs=refs,
                     seen=seen, depth=depth + 1)
        return
    if not isinstance(value, Mapping):
        return
    identity = id(value)
    if identity in seen:
        return
    seen.add(identity)

    workspace_id = _first_safe_id(
        value, workspace_context, "workspaceId", "workspace_id"
    )
    _collect_explicit(value.get(TOOL_RESULT_ENTITY_REFS_KEY), workspace_id, refs)
    if context_kind is not None:
        _add_context_ref(context_kind, value, workspace_id, refs)
        return

    _add_direct_refs(value, workspace_id, refs)
    if tool_kind is not None:
        _add(
            _make_ref(
                tool_kind,
                value.get("id"),
                workspace_id,
                _first(value, "label", "title", "subject", "name"),
            ),
            refs,
        )
    _collect_nested(
        value,
        tool_kind=tool_kind,
        workspace_context=workspace_id,
        refs=refs,
        seen=seen,
        depth=depth,
    )
    _collect_wrappers(
        value,
        tool_kind=tool_kind,
        workspace_context=workspace_id,
        refs=refs,
        seen=seen,
        depth=depth,
    )


def _collect_explicit(
    value: Any,
    workspace_context: str | None,
    refs: list[dict[str, str]],
) -> None:
    if not isinstance(value, Sequence) or isinstance(value, (str, bytes)):
        return
    for item in value:
        if isinstance(item, Mapping):
            _add(_wire_ref(item, workspace_context), refs)


def _collect_nested(
    value: Mapping[str, Any],
    *,
    tool_kind: str | None,
    workspace_context: str | None,
    refs: list[dict[str, str]],
    seen: set[int],
    depth: int,
) -> None:
    nested = (
        ("task", "task"),
        ("tasks", "task"),
        ("decision", "decision"),
        ("decisions", "decision"),
        ("calendarEvent", "calendar"),
        ("event", "calendar"),
        ("events", "calendar"),
        ("session", "session"),
        ("sessions", "session"),
        ("run", "run"),
        ("runs", "run"),
    )
    for key, kind in nested:
        child = value.get(key)
        if child is not None:
            _collect(
                child,
                context_kind=kind,
                tool_kind=tool_kind,
                workspace_context=workspace_context,
                refs=refs,
                seen=seen,
                depth=depth + 1,
            )


def _collect_wrappers(
    value: Mapping[str, Any],
    *,
    tool_kind: str | None,
    workspace_context: str | None,
    refs: list[dict[str, str]],
    seen: set[int],
    depth: int,
) -> None:
    for wrapper in ("result", "structuredContent", "structured_content", "data", "content"):
        child = value.get(wrapper)
        if child is not None:
            _collect(
                child,
                context_kind=None,
                tool_kind=tool_kind,
                workspace_context=workspace_context,
                refs=refs,
                seen=seen,
                depth=depth + 1,
            )


def _add_context_ref(
    kind: str,
    value: Mapping[str, Any],
    workspace_id: str | None,
    refs: list[dict[str, str]],
) -> None:
    aliases = {
        "task": ("taskId", "id"),
        "decision": ("decisionId", "id"),
        "calendar": ("calendarEventId", "eventId", "id"),
        "session": ("sessionId", "id"),
        "run": ("runId", "id"),
    }
    _add(
        _make_ref(
            kind,
            _first(value, *aliases[kind]),
            workspace_id,
            _first(value, "label", "title", "subject", "name"),
        ),
        refs,
    )


def _add_direct_refs(
    value: Mapping[str, Any],
    workspace_id: str | None,
    refs: list[dict[str, str]],
) -> None:
    aliases = (
        ("taskId", "task", "subject"),
        ("decisionId", "decision", "title"),
        ("calendarEventId", "calendar", "title"),
        ("eventId", "calendar", "title"),
        ("sessionId", "session", "title"),
        ("teamRootSessionId", "session", "title"),
        ("runId", "run", "title"),
    )
    for id_key, kind, label_key in aliases:
        _add(
            _make_ref(kind, value.get(id_key), workspace_id, value.get(label_key)),
            refs,
        )


def _make_ref(
    kind: str,
    raw_id: Any,
    workspace_id: Any,
    raw_label: Any,
) -> dict[str, str] | None:
    normalized_kind = kind.strip().lower() if isinstance(kind, str) else ""
    if normalized_kind not in _KINDS:
        return None
    entity_id = _safe_id(raw_id)
    if entity_id is None:
        return None
    ref = {"kind": normalized_kind, "id": entity_id}
    safe_workspace = _safe_id(workspace_id)
    if safe_workspace is not None:
        ref["workspaceId"] = safe_workspace
    label = _safe_label(raw_label)
    if label is not None:
        ref["label"] = label
    return ref


def _wire_ref(
    value: Mapping[str, Any],
    workspace_context: str | None,
) -> dict[str, str] | None:
    kind = value.get("kind", value.get("type"))
    return _make_ref(
        kind if isinstance(kind, str) else "",
        value.get("id"),
        _first_safe_id(value, workspace_context, "workspaceId", "workspace_id"),
        value.get("label"),
    )


def _add(ref: dict[str, str] | None, refs: list[dict[str, str]]) -> None:
    if ref is None or len(refs) >= MAX_ENTITY_REFS:
        return
    if ref not in refs:
        refs.append(ref)


def _safe_id(value: Any) -> str | None:
    if value is None:
        return None
    text = str(value).strip()
    return text if _SAFE_ID.fullmatch(text) else None


def _safe_label(value: Any) -> str | None:
    if not isinstance(value, str):
        return None
    text = value.strip()
    if not text:
        return None
    text = text[:_MAX_LABEL_CHARS]
    if any(character.isspace() and character in "\r\n\t" for character in text):
        return None
    if any(character in "/\\" or ord(character) < 32 for character in text):
        return None
    if _URI_LABEL.search(text) or _SECRET_LABEL.search(text):
        return None
    return text


def _first(value: Mapping[str, Any], *keys: str) -> Any:
    for key in keys:
        if key in value and value[key] is not None:
            return value[key]
    return None


def _first_safe_id(
    value: Mapping[str, Any],
    fallback: str | None,
    *keys: str,
) -> str | None:
    for key in keys:
        safe = _safe_id(value.get(key))
        if safe is not None:
            return safe
    return _safe_id(fallback)


def _decode_json(value: str) -> Any:
    stripped = value.lstrip()
    if not stripped or stripped[0] not in "{[":
        return None
    try:
        return json.loads(value)
    except (TypeError, ValueError, RecursionError):
        return None


def _tool_kind(tool_name: str | None) -> str | None:
    name = (tool_name or "").strip().lower()
    if "team_task" in name or name.startswith("task_"):
        return "task"
    if "decision" in name:
        return "decision"
    if "calendar" in name or "event" in name:
        return "calendar"
    if "session" in name:
        return "session"
    if "run" in name:
        return "run"
    return None
