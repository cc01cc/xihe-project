"""Run-budget / loop-guard resolution and token estimation (task-1335).

Moved verbatim out of app_state.py. Names and bodies are unchanged; app_state
re-exports them so existing imports and monkeypatch targets keep resolving.
"""

from __future__ import annotations

import json
from typing import TYPE_CHECKING, Any

from langchain_core.messages import AnyMessage
from loguru import logger

from xihe_agent.interfaces.message import Message
from xihe_agent.llm.provider_audit import PROVIDER_AUDIT_CONFIG_KEY

if TYPE_CHECKING:
    from xihe_agent.config_snapshot import RunConfigSnapshot


def _resolve_policy_for_model(*args: Any, **kwargs: Any) -> Any:
    """Late-bound to app_state (avoids an import cycle)."""
    from xihe_agent import app_state

    return app_state._resolve_policy_for_model(*args, **kwargs)


class _TokenCounterProxy:
    @staticmethod
    def estimate_messages(payload: Any) -> Any:
        from xihe_agent import app_state

        return app_state._token_counter.estimate_messages(payload)

    @staticmethod
    def estimate_text(payload: Any) -> Any:
        from xihe_agent import app_state

        return app_state._token_counter.estimate_text(payload)


_token_counter = _TokenCounterProxy()

# PLAN-0492 T2.1: run-budget keys and code defaults for the `agent-config`
# domain (mirrors CP CODE_DEFAULTS; the two must move together). The token pair
# was re-based by task-99 on the user's 2026-11-19 ruling: current models
# (DeepSeek/Qwen) expose a 1M context, so the 2026-10-13 calibration
# (38303 = p95×1.5 / 51070 = 2×p95) is no longer a guardrail — task-91 measured
# ~6.8k tokens per LLM call, i.e. 38303 was only ~5.6 calls. 500000 ≈ 73 calls;
# the ceiling moves to 1000000 in the same batch because min(value, ceiling)
# would otherwise clamp the new value back to 51070 and make the change a
# no-op. turns/elapsed keep their PLAN-0492 values: only the threshold changed
# here, never the counting rule.
_RUN_BUDGET_KEYS = {
    "runMaxTurns": "max_turns",
    "runMaxElapsedSeconds": "max_elapsed_seconds",
    "runMaxTokens": "max_tokens",
}
_RUN_BUDGET_CEILING_KEYS = {
    "runMaxTurnsCeiling": "max_turns",
    "runMaxElapsedSecondsCeiling": "max_elapsed_seconds",
    "runMaxTokensCeiling": "max_tokens",
}
_RUN_BUDGET_CODE_DEFAULTS = {
    "runMaxTurns": 25,
    "runMaxElapsedSeconds": 600,
    "runMaxTokens": 500000,
    "runMaxTurnsCeiling": 100,
    "runMaxElapsedSecondsCeiling": 3600,
    "runMaxTokensCeiling": 1000000,
}


def _parse_budget_int(raw: str | None, fallback: int) -> int:
    """Config string -> non-negative int; blank/invalid/negative falls back."""
    if raw is None or raw == "":
        return fallback
    try:
        value = int(raw.strip())
    except (TypeError, ValueError):
        logger.warning("Ignoring invalid run budget config value {!r}", raw)
        return fallback
    if value < 0:
        logger.warning("Ignoring negative run budget config value {}", value)
        return fallback
    return value


# PLAN-0679 B-1: the provider-layer request fingerprint has its own workspace-level
# switch, independent from the 0666 context-fingerprint key. Absent means enabled: the
# development stacks have no data-worth-preserving concern (D-215), and the read side
# already expresses "not captured" without needing a disabled/error mapping.
_PROVIDER_FINGERPRINT_KEY = "providerRequestFingerprintEnabled"


def _resolve_provider_fingerprint_enabled(
    snapshot: RunConfigSnapshot,
    user_overrides: dict[str, dict[str, str]] | None = None,
    workspace_overrides: dict[str, dict[str, str]] | None = None,
) -> bool:
    """Effective B-1 switch for this run: missing/blank/unrecognized -> enabled."""
    entries = snapshot.merge("agent-config", user_overrides, workspace_overrides)
    raw = entries.get(_PROVIDER_FINGERPRINT_KEY)
    if raw is None or not raw.strip():
        return True
    value = raw.strip().lower()
    if value in ("false", "0", "no"):
        return False
    if value not in ("true", "1", "yes"):
        logger.warning(
            "Ignoring invalid {} config value {!r} (keeping enabled)",
            _PROVIDER_FINGERPRINT_KEY,
            raw,
        )
    return True


# task-103: verbatim provider audit tier. full = bodies stored, metadata = hashes only,
# off = fingerprint only. Fail-open: unknown values keep the default (full) with a warning.
_PROVIDER_AUDIT_KEY = PROVIDER_AUDIT_CONFIG_KEY


def _resolve_provider_audit_tier(
    snapshot: RunConfigSnapshot,
    user_overrides: dict[str, dict[str, str]] | None = None,
    workspace_overrides: dict[str, dict[str, str]] | None = None,
) -> str:
    """Effective task-103 audit tier for this run (missing/unrecognized -> full)."""
    from xihe_agent.llm.provider_audit import (
        AUDIT_TIERS,
        DEFAULT_AUDIT_TIER,
        normalize_tier,
    )

    entries = snapshot.merge("agent-config", user_overrides, workspace_overrides)
    raw = entries.get(PROVIDER_AUDIT_CONFIG_KEY)
    if raw is None or not raw.strip():
        return DEFAULT_AUDIT_TIER
    tier = normalize_tier(raw)
    if tier == DEFAULT_AUDIT_TIER:
        raw_tier = raw.strip().lower()
        known = raw_tier in AUDIT_TIERS
        if not known:
            logger.warning(
                "Ignoring invalid {} config value {!r} (keeping {})",
                PROVIDER_AUDIT_CONFIG_KEY,
                raw,
                DEFAULT_AUDIT_TIER,
            )
    return tier

def _resolve_run_budget(
    snapshot: RunConfigSnapshot,
    user_overrides: dict[str, dict[str, str]] | None = None,
    workspace_overrides: dict[str, dict[str, str]] | None = None,
):
    """PLAN-0492 T2.1 / PLAN-0590: effective RunBudget for this run = clamped value keys.

    Values resolve through the run merge chain (run snapshot -> user ->
    workspace) and are clamped by the instance-only ceilings:
    ``ceiling > 0 ? min(value, ceiling) : value`` (decision #19). Each clamp is
    logged as ``run_budget_clamp`` with the key origin (aligned with the
    existing ``job_timeout_clamp`` logging).
    """
    from xihe_agent.interfaces.agent_runner import RunBudget

    entries = snapshot.merge("agent-config", user_overrides, workspace_overrides)
    resolved = {
        key: _parse_budget_int(entries.get(key), default)
        for key, default in _RUN_BUDGET_CODE_DEFAULTS.items()
    }
    for value_key, field_name in _RUN_BUDGET_KEYS.items():
        ceiling_key = next(
            ceiling for ceiling, field in _RUN_BUDGET_CEILING_KEYS.items() if field == field_name
        )
        value = resolved[value_key]
        ceiling = resolved[ceiling_key]
        if ceiling > 0 and value > ceiling:
            logger.info(
                "[LIFECYCLE] service=agent event=run_budget_clamp key={} value={} ceiling={} effective={}",
                value_key,
                value,
                ceiling,
                ceiling,
            )
            resolved[value_key] = ceiling
    # task-101 (B): accounting mode is a STRING key, so it is resolved beside the
    # int keys instead of through _parse_budget_int. Unknown/absent -> growth
    # (the default; field-missing providers stay fail-open and the worst case
    # equals the pre-B rule). cumulative is the rollback switch.
    accounting = (entries.get("budgetAccounting") or "growth").strip().lower()
    if accounting not in ("growth", "cumulative"):
        logger.warning(
            "[LIFECYCLE] service=agent event=run_budget_accounting_invalid value={} fallback=growth",
            accounting,
        )
        accounting = "growth"
    logger.info(
        "[LIFECYCLE] service=agent event=run_budget_resolved maxTurns={} "
        "maxElapsedSeconds={} maxTokens={} ceilingTokens={} accounting={}",
        resolved["runMaxTurns"],
        resolved["runMaxElapsedSeconds"],
        resolved["runMaxTokens"],
        resolved["runMaxTokensCeiling"],
        accounting,
    )
    return RunBudget(
        max_turns=resolved["runMaxTurns"],
        max_elapsed_seconds=resolved["runMaxElapsedSeconds"],
        max_tokens=resolved["runMaxTokens"],
        budget_accounting=accounting,
    )


# PLAN-0493 T2.2: loop/no-progress keys and code defaults for the
# `agent-config` domain (mirrors CP CODE_DEFAULTS; M0 calibrated 2026-10-13 —
# all defaults kept, see PLAN-0493 evidence/m0-observed-repeats.md §2).
_LOOP_VALUE_KEYS = {
    "loopRepeatWarn": "repeat_warn",
    "loopRepeatRefuse": "repeat_refuse",
    "loopRepeatEscalate": "repeat_escalate",
    "loopErrorRunWarn": "error_warn",
    "loopErrorRunEscalate": "error_escalate",
    "loopStaleResultWarn": "stale_warn",
    "loopStaleResultEscalate": "stale_escalate",
    "loopWindowSize": "window",
}
_LOOP_CEILING_KEYS = {
    "loopRepeatEscalateCeiling": "repeat_escalate",
    "loopErrorRunEscalateCeiling": "error_escalate",
    "loopStaleResultEscalateCeiling": "stale_escalate",
    "loopWindowSizeCeiling": "window",
}
_LOOP_CODE_DEFAULTS = {
    "loopRepeatWarn": 2,
    "loopRepeatRefuse": 3,
    "loopRepeatEscalate": 5,
    "loopErrorRunWarn": 3,
    "loopErrorRunEscalate": 5,
    "loopStaleResultWarn": 2,
    "loopStaleResultEscalate": 5,
    "loopWindowSize": 20,
    "loopRepeatEscalateCeiling": 10,
    "loopErrorRunEscalateCeiling": 10,
    "loopStaleResultEscalateCeiling": 10,
    "loopWindowSizeCeiling": 50,
}


def _parse_loop_int(raw: str | None, fallback: int) -> int:
    """Config string -> int >= 1; blank/invalid/<1 falls back (0 has no defined
    meaning for loop thresholds — the schema already rejects it at write)."""
    if raw is None or raw == "":
        return fallback
    try:
        value = int(raw.strip())
    except (TypeError, ValueError):
        logger.warning("Ignoring invalid loop guard config value {!r}", raw)
        return fallback
    if value < 1:
        logger.warning("Ignoring non-positive loop guard config value {}", value)
        return fallback
    return value


def _resolve_loop_guard(
    snapshot: RunConfigSnapshot,
    user_overrides: dict[str, dict[str, str]] | None = None,
    workspace_overrides: dict[str, dict[str, str]] | None = None,
):
    """PLAN-0493 T2.2 / PLAN-0590: effective loop thresholds + exempt set for this run.

    Value keys resolve through the run merge chain (run snapshot -> user ->
    workspace) and are clamped by the instance-only ceilings
    (``ceiling > 0 ? min(value, ceiling)``, mirroring run budgets; each
    clamp logs ``loop_guard_clamp``). ``loopExemptTools`` (JSON text array)
    appends to the builtin exempt set — builtin items are structurally
    irremovable (decision #12); an absent/invalid value falls back to the
    builtin list with a log (schema rejects wildcards and >64 items at write).
    """
    from xihe_agent.context.loop_detection import BUILTIN_EXEMPT_TOOLS, LoopThresholds

    entries = snapshot.merge("agent-config", user_overrides, workspace_overrides)
    resolved = {
        key: (_parse_budget_int if key in _LOOP_CEILING_KEYS else _parse_loop_int)(
            entries.get(key), default
        )
        for key, default in _LOOP_CODE_DEFAULTS.items()
    }
    for value_key, field_name in _LOOP_VALUE_KEYS.items():
        ceiling_key = next(
            (
                ceiling
                for ceiling, field in _LOOP_CEILING_KEYS.items()
                if field == field_name
            ),
            None,
        )
        if ceiling_key is None:
            # tier-1 thresholds (warn/refuse) carry no ceiling by design —
            # raising them only delays a gentle hint (design §方案 3 原则).
            continue
        value = resolved[value_key]
        ceiling = resolved[ceiling_key]
        if ceiling > 0 and value > ceiling:
            logger.info(
                "[LIFECYCLE] service=agent event=loop_guard_clamp key={} value={} ceiling={} effective={}",
                value_key,
                value,
                ceiling,
                ceiling,
            )
            resolved[value_key] = ceiling
    thresholds = LoopThresholds(
        repeat_warn=resolved["loopRepeatWarn"],
        repeat_refuse=resolved["loopRepeatRefuse"],
        repeat_escalate=resolved["loopRepeatEscalate"],
        error_warn=resolved["loopErrorRunWarn"],
        error_escalate=resolved["loopErrorRunEscalate"],
        stale_warn=resolved["loopStaleResultWarn"],
        stale_escalate=resolved["loopStaleResultEscalate"],
        window=resolved["loopWindowSize"],
    )
    raw = entries.get("loopExemptTools")
    configured: set[str] = set()
    if raw:
        try:
            parsed = json.loads(raw)
            if isinstance(parsed, list) and all(isinstance(item, str) for item in parsed):
                configured = {item.strip().casefold() for item in parsed if item.strip()}
            else:
                logger.warning("Ignoring invalid loopExemptTools config value {!r}", raw)
        except (TypeError, ValueError):
            logger.warning("Ignoring unparseable loopExemptTools config value {!r}", raw)
    exempt = frozenset(set(BUILTIN_EXEMPT_TOOLS) | configured)
    return thresholds, exempt


def _model_window_tokens(
    model: str | None,
    snapshot: RunConfigSnapshot,
    user_overrides: dict[str, dict[str, str]] | None = None,
    workspace_overrides: dict[str, dict[str, str]] | None = None,
) -> int:
    """PLAN-0341 T1.6 / PLAN-0590: the CP-issued context policy owns the window.

    task-1203: the former second source was a bundled SDK cost table. It is gone;
    the configured value (CP ships ``maxInputTokens`` in the ``model-config``
    domain, defaulting to 128000) is the single source. Unknown stays 0 so the
    caller's conservative default applies — never a guessed window.
    """
    policy = _resolve_policy_for_model(model, snapshot, user_overrides, workspace_overrides)
    if policy.max_input_tokens:
        return policy.max_input_tokens
    return 0


def _estimate_input_tokens(messages: list[Any]) -> int:
    """PLAN-294 decision #12: local estimation of the assembled input.

    Role: pre-call compaction signal. Provider usage remains the truth source
    that calibrates these estimates via llm_usage events.
    """
    payload = []
    for m in messages:
        role = getattr(m, "role", "human")
        content = getattr(m, "content", "")
        payload.append({"role": role, "content": content})
    return _token_counter.estimate_messages(payload)


def _estimate_native_body_tokens(body: dict[str, Any]) -> int:
    """PLAN-0416 T2.3: estimate the final serialized native request body.

    The estimate covers exactly what the provider receives (tools, rendered
    history, RAG/instructions slots and the current input) and is taken before
    every provider step, so a Run's total is the sum over dispatched steps.
    Provider usage stays the calibration truth and is recorded separately.
    """
    try:
        payload = json.dumps(body, ensure_ascii=False, separators=(",", ":"), default=str)
    except (TypeError, ValueError) as exc:
        logger.warning(
            "native body could not be serialized for estimation; recording 0 ({})",
            type(exc).__name__,
            exc_info=True,
        )
        return 0
    return _token_counter.estimate_text(payload)


def _content_length(content: Any) -> int:
    if isinstance(content, str):
        return len(content)
    if isinstance(content, list):
        return sum(_content_length(item) for item in content)
    if isinstance(content, dict):
        return _content_length(content.get("text") or content.get("content") or "")
    return 0


def _deserialize_messages(raw: list[dict[str, Any]]) -> list[Message]:
    # PLAN-0381 T1.1: tool-history fields (pairing ids/flags) survive the
    # request-history round-trip; same reader rules as the snapshot loader.
    from xihe_agent.interfaces.context import message_from_dict

    return [message_from_dict(item) for item in raw]


def _to_langchain_messages(messages: list[Message]) -> list[AnyMessage]:
    # PLAN-0381 T1.4: one shared provider mapping (contract §7) — the runner
    # and this supervisor path must not diverge on pairing/degradation rules.
    from xihe_agent.agent_runner.langgraph_runner import to_langchain_messages

    return to_langchain_messages(messages)
