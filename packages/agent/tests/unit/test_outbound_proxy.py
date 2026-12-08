import pytest

from xihe_agent.outbound_proxy import (
    DIRECT,
    MODE_ENV,
    SYSTEM,
    internal_hop_trust_env,
    outbound_proxy_mode,
)


def test_blank_mode_defaults_to_system() -> None:
    assert outbound_proxy_mode({}) == SYSTEM


def test_direct_is_explicit() -> None:
    assert outbound_proxy_mode({MODE_ENV: "direct"}) == DIRECT


def test_invalid_mode_is_rejected() -> None:
    with pytest.raises(ValueError, match="OUTBOUND_PROXY_MODE_INVALID"):
        outbound_proxy_mode({MODE_ENV: "auto"})


@pytest.mark.parametrize("mode", [SYSTEM, DIRECT])
def test_internal_cp_hop_never_inherits_proxy_environment(mode: str) -> None:
    assert internal_hop_trust_env({MODE_ENV: mode}) is False
