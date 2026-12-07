"""Support module split out of `context.py` (task-1335).

Moved verbatim; the original module re-exports these names so existing
imports keep resolving.
"""

from __future__ import annotations

from dataclasses import dataclass, field, replace
from typing import Any, Literal

from xihe_agent.interfaces.message import Message, TextMessage, ToolCallRef

ARG_LIMIT = 4096


JSON_PREVIEW_LIMIT = 4096


_ARG_PREFIX_CHARS = 4000


_JSON_PREVIEW_SUFFIX = "...[truncated]"


def compact_json(value: Any) -> str:
    """Deterministic compact serialization (mirrors CP writeValueAsString)."""
    import json

    return json.dumps(value, ensure_ascii=False, separators=(",", ":"), default=str)


def _fit_marker_payload(payload: dict[str, Any], text_key: str, limit: int = ARG_LIMIT) -> dict[str, Any]:
    """标记对象自身序列化后必须仍 ≤ limit。

    前缀作为 JSON 字符串值会被**二次转义**放大（反斜杠 ×2、控制字符可达
    ×6），按观测比例迭代收缩前缀直至合规（review P1-1，两语言同规则）。
    """
    for _ in range(8):
        dumped = compact_json(payload)
        if len(dumped) <= limit:
            return payload
        prefix = str(payload.get(text_key, ""))
        if not prefix:
            return payload
        keep = max(16, int(len(prefix) * limit / len(dumped)))
        if keep >= len(prefix):
            keep = len(prefix) - 1
        if keep < 1:
            return payload
        payload = {**payload, text_key: prefix[:keep]}
    return payload


def bound_tool_arguments(arguments: Any) -> dict[str, Any]:
    """D4 (accepted 2026-09-30): complete raw arguments, bounded by the
    frozen 4096-char limit. Truncation replaces the object with an explicit
    marker — never silent, never in-place value rewriting.
    """
    if arguments is None:
        return {}
    if isinstance(arguments, dict):
        serialized = compact_json(arguments)
        if len(serialized) <= ARG_LIMIT:
            return arguments
        return _fit_marker_payload(
            {
                "__xihe_truncated__": True,
                "__chars__": len(serialized),
                "__prefix__": serialized[:_ARG_PREFIX_CHARS],
            },
            "__prefix__",
        )
    raw = arguments if isinstance(arguments, str) else compact_json(arguments)
    payload = {"_raw": raw}
    if len(compact_json(payload)) > ARG_LIMIT:
        payload = _fit_marker_payload(
            {"_raw": raw[:_ARG_PREFIX_CHARS], "__xihe_truncated__": True},
            "_raw",
        )
    return payload


@dataclass(frozen=True)
class ParsedToolResult:
    """Normalized `tool.result` content (contract §3 result-shape table)."""

    content: str
    truncated: bool = False
    artifact_ref: str = ""
    artifact_status: str = ""
    size_bytes: int | None = None
    error_code: str = ""
    legacy_normalized: bool = False


def _result_whitelist(result: dict[str, Any]) -> dict[str, Any]:
    size_bytes = result.get("sizeBytes")
    return {
        "truncated": bool(result.get("truncated", False)),
        "artifact_ref": str(result.get("artifactRef") or result.get("artifact_ref") or ""),
        "artifact_status": result.get("status")
        if result.get("status") in {"available", "expired", "unavailable"}
        else "",
        "size_bytes": size_bytes if isinstance(size_bytes, int) and not isinstance(size_bytes, bool) else None,
        "error_code": str(result.get("errorCode") or result.get("error_code") or ""),
    }


def _bounded_json_preview(value: Any) -> tuple[str, bool]:
    import json

    serialized = json.dumps(value, ensure_ascii=False, separators=(",", ":"), default=str)
    if len(serialized) <= JSON_PREVIEW_LIMIT:
        return serialized, False
    return serialized[: JSON_PREVIEW_LIMIT - len(_JSON_PREVIEW_SUFFIX)] + _JSON_PREVIEW_SUFFIX, True


def parse_tool_result(result: Any) -> ParsedToolResult:
    """B1 fix: object/array results must never collapse to an empty string.

    Shape-based reading (contract §3): string, object-with-content,
    object-with-preview (M2 reader-first), else bounded JSON + marker.
    """
    if result is None:
        return ParsedToolResult(content="")
    if isinstance(result, str):
        return ParsedToolResult(content=result)
    if isinstance(result, dict):
        content = result.get("content")
        if isinstance(content, str):
            return ParsedToolResult(content=content, **_result_whitelist(result))
        preview = result.get("preview")
        if isinstance(preview, str):
            # reader-first for the M2 bounded-preview payload shape.
            return ParsedToolResult(content=preview, **_result_whitelist(result))
        serialized, cut = _bounded_json_preview(result)
        return ParsedToolResult(content=serialized, truncated=cut, legacy_normalized=True)
    serialized, cut = _bounded_json_preview(result)
    return ParsedToolResult(content=serialized, truncated=cut, legacy_normalized=True)


def _pairing_field(payload: dict[str, Any], v2_key: str, legacy_key: str, default: str = "") -> str:
    """Contract §3 dual-read: v2 camelCase payload keys fall back to legacy."""
    value = payload.get(v2_key)
    if value is None or value == "":
        value = payload.get(legacy_key)
    return str(value) if value is not None else default


def _snapshot_message(message: Message) -> dict[str, Any]:
    """Contract §5 snapshot shape: plain messages stay two-key; tool-history
    fields are emitted only when set (backward-compatible with old readers)."""
    data: dict[str, Any] = {"role": message.role, "content": message.content}
    if isinstance(message, TextMessage):
        if message.origin_sequence:
            data["sequence"] = message.origin_sequence
        if message.pruned:
            data["pruned"] = True
        if message.native_records is not None:
            import copy

            data.update(
                apiTypeId=message.api_type_id,
                apiTypeVersion=message.api_type_version,
                nativeRecords=copy.deepcopy(list(message.native_records)),
            )
        if message.tool_calls:
            data["tool_calls"] = [
                {"call_id": ref.call_id, "tool_name": ref.tool_name, "arguments": ref.arguments}
                for ref in message.tool_calls
            ]
        if message.tool_call_id:
            data["tool_call_id"] = message.tool_call_id
        if message.tool_name:
            data["tool_name"] = message.tool_name
        if message.status:
            data["status"] = message.status
        if message.truncated:
            data["truncated"] = True
        if message.artifact_ref:
            data["artifact_ref"] = message.artifact_ref
        if message.artifact_status:
            data["artifact_status"] = message.artifact_status
        if message.size_bytes is not None:
            data["size_bytes"] = message.size_bytes
        if message.error_code:
            data["error_code"] = message.error_code
        if message.degraded:
            data["degraded"] = True
        if message.legacy_normalized:
            data["legacy_normalized"] = True
    return data


def message_from_dict(raw: dict[str, Any]) -> TextMessage:
    import copy

    carrier = any(key in raw for key in ("apiTypeId", "apiTypeVersion", "nativeRecords"))
    if carrier and (
        raw.get("role") != "ai"
        or not isinstance(raw.get("apiTypeId"), str)
        or not raw.get("apiTypeId")
        or type(raw.get("apiTypeVersion")) is not int
        or raw["apiTypeVersion"] < 1
        or not isinstance(raw.get("nativeRecords"), list)
        or not all(isinstance(record, dict) for record in raw["nativeRecords"])
    ):
        raise ValueError("Invalid native history carrier")
    role = raw.get("role", "human")
    if role not in ("system", "human", "ai", "tool"):
        role = "human"
    tool_calls: tuple[ToolCallRef, ...] = ()
    for entry in raw.get("tool_calls") or []:
        if isinstance(entry, dict) and entry.get("call_id"):
            raw_arguments = entry.get("arguments")
            tool_calls = (
                *tool_calls,
                ToolCallRef(
                    call_id=str(entry.get("call_id", "")),
                    tool_name=str(entry.get("tool_name", "")),
                    arguments=raw_arguments if isinstance(raw_arguments, dict) else {},
                ),
            )
    size_bytes = raw.get("size_bytes")
    message = TextMessage(
        role=role,
        content=raw.get("content", ""),
        tool_call_id=str(raw.get("tool_call_id", "") or ""),
        tool_name=str(raw.get("tool_name", "") or ""),
        status=str(raw.get("status", "") or ""),
        truncated=bool(raw.get("truncated", False)),
        artifact_ref=str(raw.get("artifact_ref", "") or ""),
        artifact_status=str(raw.get("artifact_status", "") or ""),
        size_bytes=size_bytes if isinstance(size_bytes, int) and not isinstance(size_bytes, bool) else None,
        error_code=str(raw.get("error_code", "") or ""),
        origin_sequence=int(raw.get("sequence", 0) or 0),
        pruned=bool(raw.get("pruned", False)),
        degraded=bool(raw.get("degraded", False)),
        legacy_normalized=bool(raw.get("legacy_normalized", False)),
        tool_calls=tool_calls,
        api_type_id=raw.get("apiTypeId", ""),
        api_type_version=raw.get("apiTypeVersion"),
        native_records=tuple(copy.deepcopy(raw["nativeRecords"])) if carrier else None,
    )
    # Contract §5/V3: legacy snapshots and fork seeds carry tool messages
    # without a pairing id — record the degraded state at read time.
    if message.role == "tool" and not message.tool_call_id:
        return replace(message, degraded=True)
    return message


ContextSourceType = Literal[
    "agents_md",
    "user_rules",
    "workspace_facts",
    "rag",
]


@dataclass(frozen=True)
class ContextSource:
    """A single source contributing to the system context."""

    key: str
    source_type: ContextSourceType
    content: str
    content_hash: str


def _derive_l1_status(payload: dict[str, Any], legacy_status: str) -> str:
    """PLAN-0382 spec §5: new key wins; legacy created/updated→ok, else direct."""
    explicit = payload.get("l1_status")
    if isinstance(explicit, str) and explicit:
        return explicit
    if legacy_status in ("created", "updated"):
        return "ok"
    if legacy_status in ("failed", "missing", "unavailable", "unknown"):
        return legacy_status
    return ""


_EPOCH_TEXT_KEYS = (
    "epoch_id",
    "baseline_hash",
    "source_hash",
    "summary_hash",
    "l1_rendered",
    "l1_status",
    "l1_root_id",
    "env_status",
    "env_branch",
    "env_head",
    "env_observed_at",
    "env_cwd",
    "env_platform",
    "env_shell",
)


_EPOCH_LIST_KEYS = ("system_messages", "sources", "l1_sources")


def _epoch_has_content(raw: Any) -> bool:
    """True when a serialized epoch carries an actual baseline (PLAN-0416 D2).

    CP's projection seeds an epoch object unconditionally, so a branch that
    never established one still arrives as `{"epoch_id": "", ...}`. Restoring
    that placeholder as a ContextEpoch would make the snapshot path disagree
    with event replay, which leaves `epoch` as None for the same state — so
    only an epoch with content is reconstructed; an empty one stays "no epoch".
    A non-object value is treated the same way.
    """
    if not isinstance(raw, dict):
        return False
    for key in _EPOCH_TEXT_KEYS:
        value = raw.get(key)
        if isinstance(value, str) and value.strip():
            return True
    for key in _EPOCH_LIST_KEYS:
        value = raw.get(key)
        if isinstance(value, list) and len(value) > 0:
            return True
    env_roots = raw.get("env_roots")
    return bool(raw.get("env_is_repository")) or (isinstance(env_roots, dict) and bool(env_roots))


@dataclass(frozen=True)
class ContextEpoch:
    """Versioned system-context baseline with L1/SUM slot separation (PLAN-0340)."""

    epoch_id: str
    baseline_hash: str
    system_messages: list[str]
    sources: list[ContextSource] = field(default_factory=list)
    source_hash: str = ""
    summary_hash: str = ""
    l1_rendered: str = ""
    # PLAN-0382 (spec §2/§5): "" = key absent → readers infer per the legacy
    # table (source_hash non-empty → ok, else unknown). Clearing statuses
    # (failed/unavailable/missing) are fail-closed markers.
    l1_status: str = ""
    #: task-2090: the declared root that supplied the frozen root AGENTS.md.
    l1_root_id: str = ""
    env_branch: str = ""
    env_head: str = ""
    env_is_repository: bool = False
    # PLAN-0382: Runtime-reported facts (spec §2.1 value-source table).
    # None = unknown (never host-filled — §4 model-visible boundary).
    env_status: str = ""
    env_observed_at: str = ""
    env_cwd: str | None = None
    env_platform: str | None = None
    env_shell: str | None = None
    #: task-2090: rootId -> root-scoped Runtime facts. The legacy env_* fields above are only the
    #: working-root projection; they must never be interpreted as facts shared by every root.
    env_roots: dict[str, dict[str, Any]] = field(default_factory=dict)
