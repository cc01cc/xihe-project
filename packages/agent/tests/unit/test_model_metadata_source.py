"""task-1290: the Agent must not carry a second model window/price source.

After task-1203 retired the bundled SDK cost table, the only window/price truth
is CP's, split across two domains:

* window → ``context-policy`` (``ContextService.resolveWindowTokens``, same key
  the Agent reads through ``RunConfigSnapshot``);
* price  → ``pricing`` (``UsageCostMapper``, instance-only, per MTok).

This gate is source-level on purpose: the unit tests around ``_model_record``
can monkeypatch any mapping they like, so a helper reading a key CP never
accepts still passes them. Two blind spots that a plain ``rg`` also misses:

1. ``llm-provider.models`` — deleted by ``V13__config_legacy_key_cleanup.sql``
   and rejected by ``config-schemas/llm-provider.json`` (``additionalProperties:
   false``). Reading it returns ``{}`` forever; it is a second *empty* source,
   not a real one. The old ``model_info`` did exactly this, so its
   ``contextWindowTokens``/``pricing`` branches were unreachable code that a
   truthiness check cannot tell apart from "model unknown".
2. Re-introducing the SDK-authority names (``get_model_info``/``model_cost``)
   or a price literal, i.e. the table task-1203 removed coming back.

The window must still be *read* — a gate that only forbids names would pass an
implementation that simply drops ``contextWindowTokens``. ``test_context_window_
comes_from_context_policy`` pins that.
"""

from __future__ import annotations

import re
from pathlib import Path

import pytest

SRC = Path(__file__).resolve().parents[2] / "src" / "xihe_agent"

# The only ``maxInputTokens`` number allowed in Agent source: the conservative
# falling back window (D27-21: underestimating fires compaction early rather than
# overflowing). No other large integer is a "window" — checked below.
CONSERVATIVE_WINDOW = 128_000

# Names that mean "a per-token price / SDK cost table lives here". The Agent only
# forwards the usage key for CP to price; it never computes a cost.
PRICE_AUTHORITY_NAMES = ("get_model_info", "model_cost", "input_cost_per_token",
                         "output_cost_per_token", "prompt_cost", "completion_cost")
BANNED_SOURCE_PATTERNS = (
    # Retired SDK authority (task-1203): the table is gone, its names must stay gone.
    r"\bget_model_info\b",
    r"\bmodel_cost\b",
    r"\binput_cost_per_token\b",
    r"\boutput_cost_per_token\b",
    # Second empty window source: CP rejects this key (V13 + schema additionalProperties:false).
    r"""\bmodels_raw\b|\bllm-provider\b.*["']models["']|["']models["']\b.*\bllm-provider\b""",
    # Hardcoded per-MTok rates (either as a dict literal or an ×1_000_000 conversion).
    r"PRICE[A-Z_]*\s*=\s*\{",
    r"(?:in|out)_cost\s*=\s*(?:dict|\{)",
)


def _python_sources() -> list[Path]:
    return sorted(p for p in SRC.rglob("*.py") if "__pycache__" not in p.parts)


def test_agent_source_has_no_second_window_or_price_source() -> None:
    offenders: list[str] = []
    for path in _python_sources():
        text = path.read_text(encoding="utf-8")
        for pattern in BANNED_SOURCE_PATTERNS:
            for match in re.finditer(pattern, text):
                line = text.count("\n", 0, match.start()) + 1
                offenders.append(f"{path.relative_to(SRC)}:{line}: {match.group(0)!r}")
    assert not offenders, (
        "Agent source must not carry a second model window/price source "
        "(window = CP context-policy, price = CP pricing). Offenders:\n"
        + "\n".join(offenders)
    )


@pytest.mark.parametrize("name", PRICE_AUTHORITY_NAMES)
def test_no_price_authority_symbol_anywhere(name: str) -> None:
    """Regression on the literal symbol, independent of the pattern list above."""
    offenders = [
        str(p.relative_to(SRC))
        for p in _python_sources()
        if name in p.read_text(encoding="utf-8")
    ]
    assert not offenders, f"{name!r} belongs to the retired SDK cost table: {offenders}"


def test_no_extra_window_constant() -> None:
    """A module-level *window*/token-size constant must be the D27-21 fallback.

    Scoped to names that mean a context window so run budgets, char caps and byte
    limits (legitimately large) are not caught. Lesson from task-1091: a
    ``--write-baseline``-style escape lets a real defect hide behind a relaxed
    threshold; here a new window number fails until someone names it below.
    """
    import ast

    allowed = {CONSERVATIVE_WINDOW}
    offenders: list[str] = []
    for path in _python_sources():
        tree = ast.parse(path.read_text(encoding="utf-8"))
        for node in tree.body:
            if not isinstance(node, ast.Assign):
                continue
            for target in node.targets:
                # Only names that denote a *token* window; prune-window chars and
                # message-count windows are a different quantity.
                if not isinstance(target, ast.Name) or not (
                    "TOKEN" in target.id and ("WINDOW" in target.id or "MAX_INPUT" in target.id)
                ):
                    continue
                try:
                    value = ast.literal_eval(node.value)
                except (ValueError, TypeError):
                    continue
                if isinstance(value, int) and not isinstance(value, bool) and value not in allowed:
                    offenders.append(f"{path.relative_to(SRC)}:{node.lineno}: {target.id}={value}")
    assert not offenders, (
        "a new window-sized constant needs a source note and an entry in "
        "test_model_metadata_source.py (allowed = conservative fallback only):\n"
        + "\n".join(offenders)
    )


def test_context_window_comes_from_context_policy(monkeypatch: pytest.MonkeyPatch) -> None:
    """The window must come from CP ``context-policy``, both layers, and not be dropped."""
    import json
    from unittest.mock import MagicMock

    config_client = MagicMock()
    config_client.effective_entries.return_value = {
        "context-policy": {
            "defaults": json.dumps({"maxInputTokens": 128000}),
            "models": json.dumps({"gpt-4o": {"maxInputTokens": 64000}}),
        },
        # A decoy: the retired key. If a reader ever consults it again, the
        # per-model assertion below goes green for the wrong reason.
        "llm-provider": {"models": json.dumps({"gpt-4o": {"maxInputTokens": 999999}})},
    }
    monkeypatch.setattr("xihe_agent.llm.models._models_router.config_client", config_client)
    from xihe_agent.llm.models import _model_record

    per_model = _model_record("openai", "gpt-4o")
    assert per_model["contextWindowTokens"] == 64000, "models.<model>.maxInputTokens must win"
    assert per_model["capabilities"] == {"chat": True, "image": False}

    # Unknown model → fall back to context-policy.defaults, never to the decoy.
    known_window_only = _model_record("openai", "some-other-model")
    assert known_window_only["contextWindowTokens"] == 128000
    assert "maxOutputTokens" not in known_window_only
    assert "pricing" not in known_window_only


def test_unknown_model_stays_metadata_free(monkeypatch: pytest.MonkeyPatch) -> None:
    from unittest.mock import MagicMock

    config_client = MagicMock()
    config_client.effective_entries.return_value = {"context-policy": {}}
    monkeypatch.setattr("xihe_agent.llm.models._models_router.config_client", config_client)
    from xihe_agent.llm.models import _model_record

    record = _model_record("test", "totally-unknown-model")
    assert record["capabilities"] == {"chat": True, "image": False}
    for key in ("contextWindowTokens", "maxOutputTokens", "pricing", "inputModalities"):
        assert key not in record
