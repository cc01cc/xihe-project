"""Support module split out of `app_state.py` (task-1335).

Moved verbatim; the original module re-exports these names so existing
imports keep resolving.
"""

from __future__ import annotations

from typing import Any

from loguru import logger

from xihe_agent.config_snapshot import RunConfigSnapshot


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


def _validate_run_overrides(raw: Any, field: str) -> str | None:
    """PLAN-0307 T2.7: payload override shape is {domain: {key: string}}."""
    if raw is None:
        return None
    if not isinstance(raw, dict):
        return f"{field} must be an object"
    for domain, entries in raw.items():
        if not isinstance(entries, dict):
            return f"{field}.{domain} must be an object"
        for key, value in entries.items():
            if not isinstance(value, str):
                return f"{field}.{domain}.{key} must be a string"
    return None


def _normalize_run_overrides(raw: Any) -> dict[str, dict[str, str]]:
    if not isinstance(raw, dict):
        return {}
    return {
        str(domain): {str(key): str(value) for key, value in entries.items()}
        for domain, entries in raw.items()
        if isinstance(entries, dict)
    }


def _normalize_tool_timeouts(raw: Any) -> dict[str, int]:
    """PLAN-0308 T1.9（决策 #27/#28）：per-call 原始值（CP 已校验并回传）。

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


def _merge_run_domain(
    snapshot: RunConfigSnapshot,
    domain: str,
    user_overrides: dict[str, dict[str, str]],
    workspace_overrides: dict[str, dict[str, str]],
) -> dict[str, str]:
    """Run-local merge: run snapshot -> user -> workspace (PLAN-0307 T2.7).

    PLAN-0590: the base is the run's own `(workspaceId, userId)` snapshot, never
    the process-wide effective cache; this function must not read `config_client`.
    """
    return snapshot.merge(domain, user_overrides, workspace_overrides)
