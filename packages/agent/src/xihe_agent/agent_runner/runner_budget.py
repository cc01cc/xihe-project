"""Run-budget comparison: the charge number and the exhausted dimension.

`langgraph_runner` re-exports these names, so the runner module (and its tests) keep the
same import path.
"""

from __future__ import annotations

from xihe_agent.interfaces.agent_runner import RunBudget
from xihe_agent.interfaces.usage import RunUsage


def _budget_charge(usage: RunUsage) -> int:
    """The number the tokens dimension is compared against.

    growth -> ``RunUsage.budget_consumed``; cumulative -> ``RunUsage.total_tokens``.
    Both numbers are always recorded; only the comparison target moves, so
    switching the accounting mode cannot change what is reported.
    """
    if usage.budget_accounting == "cumulative":
        return usage.total_tokens
    return usage.budget_consumed


def _exceeded_budget_dimension(
    budget: RunBudget,
    *,
    llm_calls: int,
    total_tokens: int,
    elapsed_seconds: float,
) -> str:
    """First exhausted dimension name, or ``""`` when within budget.

    Failures and retries count like any other event; approval and human waits are
    already excluded from ``elapsed_seconds`` by the caller. A zero budget
    disables that dimension (observation only).
    """
    if budget.max_turns > 0 and llm_calls >= budget.max_turns:
        return "turns"
    if budget.max_elapsed_seconds > 0 and elapsed_seconds >= budget.max_elapsed_seconds:
        return "elapsed"
    if budget.max_tokens > 0 and total_tokens >= budget.max_tokens:
        return "tokens"
    return ""
