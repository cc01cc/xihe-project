"""Config transport helpers: provider URL/headers, failure classification (task-1268).

Split out of `config_client.py`. Pure functions over an exception, a lease, or a
`SyncReport`; no network calls. Behavior moved verbatim; `config_client`
re-exports every name so existing importers keep working.
"""

from __future__ import annotations

import httpx

from xihe_agent.config_client_types import SyncReport


def _classify_transport_error(exc: BaseException) -> str:
    """Name a transport failure for the operator log (no secrets, no untrusted body).

    Why classify the exception instead of the elapsed time: Windows takes ~2.03 s to answer
    ECONNREFUSED on a localhost port (measured 2026-11-02), so with a sub-second startup budget
    the wait is cancelled *before* the OS reports anything — "it returned quickly" cannot mean
    "nothing is listening".
    """
    if isinstance(exc, TimeoutError):
        return "budget-exhausted"
    if isinstance(exc, (httpx.ConnectTimeout, httpx.ReadTimeout, httpx.WriteTimeout, httpx.PoolTimeout)):
        return "connect-timeout"
    text = str(exc).lower()
    if "refused" in text or "10061" in text:
        return "refused"
    if isinstance(exc, httpx.ConnectError):
        return "connect-failed"
    return "transport-error"


def _sync_failure_verdict(report: SyncReport, error_kinds: set[str]) -> str:
    """Turn per-domain statuses + the transport errors observed into one operator-facing verdict.

    `error_kinds` is a set because the domains are fetched concurrently (PLAN-0632 D32-27
    Step 1.5), so one attempt can observe several kinds. Precedence goes from the most specific
    OS-level cause to the most generic, so the verdict keeps naming the real reason.
    """
    statuses = {entry["status"] for entry in report.get("domains", {}).values()}
    if "unauthorized" in statuses:
        return "cp-rejected-service-token"
    if "invalid_response" in statuses:
        return "cp-returned-invalid-payload"
    if statuses == {"unreachable"}:
        for kind, verdict in (
            ("refused", "cp-not-listening"),
            ("connect-timeout", "cp-slow-or-hung"),
            # A sub-second budget cannot see the OS error, so "not started" and "hung" share this
            # verdict; the attempt log line right before it carries the per-domain budget spent.
            ("budget-exhausted", "cp-no-accept-within-budget"),
            ("connect-failed", "cp-unreachable"),
        ):
            if kind in error_kinds:
                return verdict
        return "cp-unreachable"
    if not statuses:
        return "no-domains-fetched"
    return "partial-failure"
