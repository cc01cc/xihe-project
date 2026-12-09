"""Shared API route dependencies and response helpers.

Moved verbatim from `main.py` (PLAN-0473 T2.2): the Bearer token dependency
and the RFC 9457 problem+json response builder used by the summarize route.
"""

import hmac
from ipaddress import ip_address

from fastapi import HTTPException, Request
from fastapi.responses import JSONResponse
from loguru import logger

from xihe_agent.service_token import resolve_service_token


def verify_api_token(request: Request) -> None:
    auth_header = request.headers.get("Authorization", "")
    token = auth_header.removeprefix("Bearer ") if auth_header.startswith("Bearer ") else None
    if token is None or not hmac.compare_digest(token, resolve_service_token()):
        logger.warning("Agent API token mismatch")
        raise HTTPException(status_code=403, detail="Forbidden: invalid API token")


def verify_health_access(request: Request) -> None:
    """Authorize health for local probes, or a service token off-loopback.

    The default listener is loopback-only. CP's HealthMonitor and local readiness
    probes intentionally carry no credential, so a loopback peer remains accepted;
    any non-loopback production caller must present the service token explicitly.
    There is no environment-based bypass: a dev process bound beyond loopback is
    still a reachable process and must authenticate.
    """
    expected = resolve_service_token()
    auth_header = request.headers.get("Authorization", "")
    token = auth_header.removeprefix("Bearer ") if auth_header.startswith("Bearer ") else None
    if token is not None and hmac.compare_digest(token, expected):
        return
    host = request.client.host if request.client is not None else ""
    try:
        if ip_address(host).is_loopback:
            return
    except ValueError:
        pass
    logger.warning("Agent health authorization failed")
    raise HTTPException(status_code=403, detail="Forbidden: health probe not authorized")


def problem_details(
    request_id: str,
    status_code: int,
    code: str,
    detail: str,
    retryable: bool = False,
) -> JSONResponse:
    """RFC 9457 problem+json used by the summarize endpoint (spec §8)."""
    if status_code >= 400:
        logger.warning(
            "[PROBLEM] status={} code={} requestId={} detail={}",
            status_code,
            code,
            request_id,
            detail[:200],
        )
    return JSONResponse(
        status_code=status_code,
        media_type="application/problem+json",
        headers={"X-Request-Id": request_id},
        content={
            "type": f"https://xihe.dev/problems/{code.lower()}",
            "title": code,
            "status": status_code,
            "code": code,
            "detail": detail,
            "retryable": retryable,
            "requestId": request_id,
        },
    )
