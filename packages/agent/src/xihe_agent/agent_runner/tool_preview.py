"""Bounded tool-output preview: the model/context wire size contract.

The limits below are frozen: preview 4096 chars, command stdout/stderr budgets
3072/512 chars. This module is the single implementation of them and
`tool_adapter` re-exports the public names.
"""

import json
from typing import Any

from loguru import logger

from xihe_agent.context.diagnostics import locate_command_payload

# The model and the context event carry only a bounded preview; the bound always
# applies and a writer gate may only change the shape. Frozen values: preview 4096
# chars; command structured fields get 3072/512 chars, which keeps skeleton keys
# such as exit_code/artifact_id alive while the whole stays under 4096.
RESULT_PREVIEW_LIMIT = 4096
COMMAND_STDOUT_PREVIEW_CHARS = 3072
COMMAND_STDERR_PREVIEW_CHARS = 512


def _dump_len(text: str) -> int:
    """Character count after compact JSON encoding (quotes included), for field budgets."""
    return len(json.dumps(text, ensure_ascii=False))


def _bound_command_field(value: str, budget: int) -> tuple[str, bool]:
    """Cut ``value`` plus an inline marker so its compact JSON encoding fits ``budget``.

    Escaping can inflate a single character to 6× (``\\uXXXX``), so the shown
    length is shrunk in proportion to the observed overshoot. The budget is far
    larger than the marker, so this always converges.
    """
    if _dump_len(value) <= budget:
        return value, False
    total = len(value)
    shown = max(1, min(len(value), budget))
    for _ in range(8):
        # A bounded preview must be loud: one greppable line, no artifact on this path.
        logger.warning(
            "event=tool_output_truncated originalBytes={} keptBytes={} shownChars={}",
            len(value.encode("utf-8")),
            len(candidate_preview.encode("utf-8")) if (candidate_preview := value[:shown]) else 0,
            shown,
        )
        candidate = value[:shown] + f"[truncated: first {shown} of {total} chars]"
        dumped = _dump_len(candidate)
        if dumped <= budget:
            return candidate, True
        shown = max(1, shown * budget // dumped)
    # With a budget of at least 512 the marker plus one character always fit, so the
    # fallback cannot exceed the limit.
    return value[:1] + f"[truncated: first 1 of {total} chars]", True


def _generic_truncation_marker(shown: int, total: int) -> str:
    return (
        f"\n[output truncated: first {shown} of {total} chars; "
        "no retained copy — re-query with a narrower range]"
    )


def _bound_generic_preview(content: str) -> tuple[str, dict[str, Any]]:
    if len(content) <= RESULT_PREVIEW_LIMIT:
        return content, {"truncated": False, "sizeBytes": len(content.encode("utf-8"))}
    total = len(content)
    shown = RESULT_PREVIEW_LIMIT
    marker = _generic_truncation_marker(shown, total)
    for _ in range(4):
        marker = _generic_truncation_marker(shown, total)
        new_shown = RESULT_PREVIEW_LIMIT - len(marker)
        if new_shown == shown:
            break
        shown = new_shown
    # After the loop the marker and ``shown`` are consistent by construction, because
    # ``shown`` is defined by the marker length, so the preview stays within the limit.
    shown = RESULT_PREVIEW_LIMIT - len(marker)
    preview = content[:shown] + marker
    return preview, {
        "truncated": True,
        "sizeBytes": len(content.encode("utf-8")),
        "status": "unavailable",
    }


def _bound_command_preview(content: str) -> tuple[str, dict[str, Any]]:
    """Project a structured command payload, preserving exit_code/success/artifact_id.

    Each field is truncated in place; the returned metadata keys follow the
    preview matrix in this module's contract.
    """
    try:
        tree = json.loads(content)
    except Exception:
        # The payload came from the same string, so this is defensive only: fall
        # back to the generic bound.
        return _bound_generic_preview(content)
    located = locate_command_payload(tree)
    if located is None:
        return _bound_generic_preview(content)

    def _as_text(value: Any) -> str:
        if isinstance(value, str):
            return value
        return "" if value is None else str(value)

    stdout_raw = _as_text(located.get("stdout"))
    stderr_raw = _as_text(located.get("stderr"))
    wire_stdout = located.get("stdout_truncated") is True
    wire_stderr = located.get("stderr_truncated") is True
    artifact_raw = located.get("artifact_id", located.get("artifactId"))
    artifact_id = artifact_raw if isinstance(artifact_raw, str) and artifact_raw else None

    stdout_new, stdout_cut = _bound_command_field(stdout_raw, COMMAND_STDOUT_PREVIEW_CHARS)
    stderr_new, stderr_cut = _bound_command_field(stderr_raw, COMMAND_STDERR_PREVIEW_CHARS)
    if stdout_cut:
        located["stdout"] = stdout_new
    if stderr_cut:
        located["stderr"] = stderr_new

    wire_truncated = wire_stdout or wire_stderr or artifact_id is not None
    truncated = wire_truncated or stdout_cut or stderr_cut
    if not truncated:
        if len(content) <= RESULT_PREVIEW_LIMIT:
            # Wire not truncated and no field cut means the preview is the whole
            # result, so the original bytes pass through.
            return content, {"truncated": False, "sizeBytes": len(content.encode("utf-8"))}
        # A command-shaped payload can be blown up by other large keys (read_file on a
        # JSON file that happens to contain exit_code); even without wire truncation it
        # must still pass the shared 4096 bound.
        return _bound_generic_preview(content)

    if stdout_cut or stderr_cut:
        preview = json.dumps(tree, ensure_ascii=False, separators=(",", ":"))
    else:
        preview = content
    # Pathological fallback (other large keys, escaping blow-up): the whole preview
    # goes through the generic truncation.
    if len(preview) > RESULT_PREVIEW_LIMIT:
        preview, generic_meta = _bound_generic_preview(preview)
        if artifact_id is not None:
            generic_meta["artifactRef"] = artifact_id
            generic_meta["status"] = "available"
        elif wire_truncated:
            generic_meta["errorCode"] = "artifact_unavailable"
        if wire_truncated:
            generic_meta.pop("sizeBytes", None)  # wire truncation means the full size is unknown
        else:
            generic_meta["sizeBytes"] = len(content.encode("utf-8"))
        return preview, generic_meta

    meta: dict[str, Any] = {"truncated": True}
    if artifact_id is not None:
        meta["artifactRef"] = artifact_id
        meta["status"] = "available"
    else:
        meta["status"] = "unavailable"
        if wire_truncated:
            # Wire truncated but no bundle landed (budget exhausted, IO failure, older runtime).
            meta["errorCode"] = "artifact_unavailable"
    if not wire_truncated:
        # No wire truncation means this is the complete output, so the byte count is
        # known; otherwise it is omitted.
        meta["sizeBytes"] = len(content.encode("utf-8"))
    return preview, meta


def bound_tool_preview(content: str, parsed: tuple[str, str, int] | None) -> tuple[str, dict[str, Any]]:
    """Single entry point: bounded preview plus metadata (truncation/ref/size/status/code)."""
    if parsed is not None:
        return _bound_command_preview(content)
    return _bound_generic_preview(content)
