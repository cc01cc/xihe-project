"""Provider credential-lease redemption extracted from `config_client.py` (task-1268).

Kept as a module function operating on the client so the persistence-free contract
(never store the key) stays in one place. Behavior moved verbatim;
`ConfigClient.redeem_provider_lease` keeps its signature and delegates here.
"""

from __future__ import annotations

from typing import Any

import httpx
from loguru import logger

from xihe_agent.config_client_types import ProviderLeaseError


async def redeem_provider_lease(self, payload: dict[str, Any], *, request_id: str | None = None) -> dict[str, Any]:
    """Redeem a short-lived CP credential lease without persisting the key."""
    # Internal CP only: never read env proxies (PLAN-0539).
    async with httpx.AsyncClient(trust_env=False) as client:
        response = await client.post(
            f"{self.cp_url}/internal/v1/provider-leases/redeem",
            headers={
                "Authorization": f"Bearer {self.api_token}",
                **({"X-Request-Id": request_id} if request_id else {}),
            },
            json=payload,
            timeout=5,
        )
    if response.status_code >= 400:
        code = "PROVIDER_CONNECTION_UNAVAILABLE"
        try:
            problem = response.json()
            candidate = problem.get("code") if isinstance(problem, dict) else None
            if candidate in {
                "STALE_PROVIDER_CONNECTION",
                "PROVIDER_CREDENTIAL_LEASE_INVALID",
                "API_TYPE_OPERATION_MISMATCH",
                "PROVIDER_CONNECTION_UNAVAILABLE",
            }:
                code = candidate
        except ValueError:
            logger.warning(
                "ConfigClient: provider lease returned malformed problem status={}", response.status_code
            )
        logger.warning(
            "ConfigClient: provider lease redeem failed status={} code={}",
            response.status_code,
            code,
        )
        raise ProviderLeaseError(code, response.status_code)
    try:
        data = response.json()
    except ValueError as exc:
        raise ProviderLeaseError("PROVIDER_CONNECTION_UNAVAILABLE", 503) from exc
    if not isinstance(data, dict):
        raise ProviderLeaseError("PROVIDER_CONNECTION_UNAVAILABLE", 503)
    return data
