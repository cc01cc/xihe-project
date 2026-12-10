"""Local fail-closed checks on the run Lease envelope."""

from __future__ import annotations

import pytest
from run_lease_support import make_run_lease

from xihe_agent.run_lease import (
    RunLeaseError,
    lease_headers,
    parse_run_lease,
    read_dispatch_lease,
    require_context_lease,
)


def _code(callable_, *args, **kwargs) -> str:
    with pytest.raises(RunLeaseError) as error:
        callable_(*args, **kwargs)
    return error.value.code


def test_missing_lease_fails_closed() -> None:
    assert _code(parse_run_lease, "") == "RUN_LEASE_MISSING"
    assert _code(read_dispatch_lease, {}) == "RUN_LEASE_MISSING"


@pytest.mark.parametrize(
    "token",
    [
        "not-a-lease",
        "xhlease.v1..signature",
        "xhlease.v2.e30.signature",
        "xhlease.v1.%%%%%%.signature",
    ],
)
def test_malformed_lease_fails_closed(token: str) -> None:
    assert _code(parse_run_lease, token) == "RUN_LEASE_INVALID"


def test_wrong_audience_fails_closed() -> None:
    token = make_run_lease(audience="someone-else")
    assert _code(parse_run_lease, token) == "RUN_LEASE_INVALID"


def test_expired_lease_fails_closed() -> None:
    token = make_run_lease(expires_in=-1)
    assert _code(parse_run_lease, token) == "RUN_LEASE_EXPIRED"


def test_cross_run_session_and_workspace_are_denied() -> None:
    token = make_run_lease(
        run_id="run-1", session_id="session-1", workspace_id="workspace-1"
    )
    assert (
        _code(
            read_dispatch_lease,
            {"x-xh-run-lease": token},
            run_id="run-2",
        )
        == "RUN_LEASE_SCOPE_DENIED"
    )
    assert (
        _code(
            read_dispatch_lease,
            {"x-xh-run-lease": token},
            session_id="session-2",
        )
        == "RUN_LEASE_SCOPE_DENIED"
    )
    assert (
        _code(
            read_dispatch_lease,
            {"x-xh-run-lease": token},
            workspace_id="workspace-2",
        )
        == "RUN_LEASE_SCOPE_DENIED"
    )


def test_dispatch_alias_is_read_and_forwarded_under_the_canonical_header() -> None:
    token = make_run_lease(
        run_id="run-1", session_id="session-1", workspace_id="workspace-1"
    )

    lease = read_dispatch_lease(
        {"X-Run-Token": token},
        run_id="run-1",
        session_id="session-1",
        workspace_id="workspace-1",
    )

    assert lease.token == token
    assert lease_headers(lease) == {"x-xh-run-lease": token}
    assert "X-Run-Token" not in lease_headers(lease)


def test_context_without_a_lease_is_rejected_only_when_a_run_is_named() -> None:
    class _Context:
        metadata = {"runId": "run-1"}

    assert _code(require_context_lease, _Context()) == "RUN_LEASE_MISSING"
