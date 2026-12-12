"""Run-scoped override resolution: tool timeouts, usage logging, rejected keys.

`app_state.py` re-exports these names, so existing import paths keep
resolving.
"""

from __future__ import annotations

from typing import Any

from loguru import logger


def _log_token_usage(result: Any) -> None:
    """Log token usage from LLM response for monitoring."""
    try:
        if hasattr(result, "usage_metadata") and result.usage_metadata:
            meta = result.usage_metadata
            logger.info(
                "Token usage: input={} output={} total={}",
                meta.get("input_tokens", "?"),
                meta.get("output_tokens", "?"),
                meta.get("total_tokens", "?"),
            )
    except Exception:
        logger.debug("Token usage metadata not available")


def _retired_run_override_fields(payload: Any) -> tuple[str, ...]:
    """The per-layer override channel is rejected, so its presence is a contract error.

    Parsing it here would recreate the two-source resolution this module forbids.
    """
    if not isinstance(payload, dict):
        return ()
    return tuple(field for field in ("userOverrides", "workspaceOverrides") if field in payload)


def _normalize_tool_timeouts(raw: Any) -> dict[str, int]:
    """per-call 原始值（CP 已校验并回传）。

    本模块不改写、不计算；非正整数（CP 不会产生）的条目忽略并告警。
    """
    values: dict[str, int] = {}
    if isinstance(raw, dict):
        for tool_name, seconds in raw.items():
            if (
                isinstance(seconds, (int, float))
                and not isinstance(seconds, bool)
                and float(seconds) > 0
                and float(seconds).is_integer()
            ):
                values[str(tool_name)] = int(seconds)
            else:
                logger.warning("Ignoring invalid toolTimeouts entry {}={!r}", tool_name, seconds)
    return values
