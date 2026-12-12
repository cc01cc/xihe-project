"""HTTP transport for the control-plane checkpoint store, sync and async.

Only transport lives here: the owning saver class inherits this mixin, so
every helper stays reachable as an attribute of one saver instance and tests
may monkeypatch ``_request_sync`` without rewiring callers.
"""

from __future__ import annotations

import json
from typing import Any

import httpx
from loguru import logger

from xihe_agent.agent_runner.checkpoint_types import (
    CheckpointNotFoundError,
    CheckpointSaverAttrs,
    CheckpointStoreError,
)


class CheckpointTransport(CheckpointSaverAttrs):
    """Issue checkpoint store requests over an in-cluster HTTP client.

    Method names and signatures are part of the saver's private surface: the
    owning class inherits this mixin, so call sites and tests resolve here.
    """

    def _request_sync(
        self, method: str, path: str, *, json: Any = None, params: Any = None, allow_not_found: bool = False
    ) -> Any:
        try:
            # The store is in-cluster; environment proxies must never be consulted.
            with httpx.Client(timeout=20.0, follow_redirects=False, trust_env=False) as client:
                response = client.request(
                    method, self._base_url + path, headers=self._headers, json=json, params=params
                )
        except httpx.HTTPError:
            raise CheckpointStoreError("CP checkpoint service is unavailable") from None
        if allow_not_found and response.status_code == 404:
            return None
        if response.status_code < 200 or response.status_code >= 300:
            logger.warning(
                "checkpoint store request failed: method={} path={} status={} body={}",
                method,
                path,
                response.status_code,
                response.text[:300],
            )
            if response.status_code == 404:
                raise self._not_found_error(response, method, path)
            raise CheckpointStoreError(
                f"CP checkpoint request failed (status={response.status_code}, method={method}, path={path})"
            )
        if response.status_code == 204:
            return None
        try:
            return response.json()
        except ValueError:
            raise CheckpointStoreError("CP checkpoint response is invalid") from None

    async def _arequest(
        self, method: str, path: str, *, json: Any = None, params: Any = None, allow_not_found: bool = False
    ) -> Any:
        try:
            # The store is in-cluster; environment proxies must never be consulted.
            async with httpx.AsyncClient(timeout=20.0, follow_redirects=False, trust_env=False) as client:
                response = await client.request(
                    method, self._base_url + path, headers=self._headers, json=json, params=params
                )
        except httpx.HTTPError:
            raise CheckpointStoreError("CP checkpoint service is unavailable") from None
        if allow_not_found and response.status_code == 404:
            return None
        if response.status_code < 200 or response.status_code >= 300:
            logger.warning(
                "checkpoint store request failed: method={} path={} status={} body={}",
                method,
                path,
                response.status_code,
                response.text[:300],
            )
            if response.status_code == 404:
                raise self._not_found_error(response, method, path)
            raise CheckpointStoreError(
                f"CP checkpoint request failed (status={response.status_code}, method={method}, path={path})"
            )
        if response.status_code == 204:
            return None
        try:
            return response.json()
        except ValueError:
            raise CheckpointStoreError("CP checkpoint response is invalid") from None

    @staticmethod
    def _not_found_error(response: httpx.Response, method: str, path: str) -> CheckpointNotFoundError:
        code: str | None = None
        retry_after_ms: int | None = None
        try:
            body = json.loads(response.text)
            if isinstance(body, dict):
                raw_code = body.get("code")
                code = raw_code if isinstance(raw_code, str) else None
                raw_retry = body.get("retryAfterMs")
                if isinstance(raw_retry, int) and raw_retry > 0:
                    retry_after_ms = raw_retry
        except (ValueError, TypeError):
            pass
        header = response.headers.get("Retry-After")
        if retry_after_ms is None and header is not None:
            try:
                seconds = int(header)
            except ValueError:
                seconds = 0
            if seconds > 0:
                retry_after_ms = seconds * 1000
        return CheckpointNotFoundError(
            f"CP checkpoint request not found (method={method}, path={path})",
            code=code,
            retry_after_ms=retry_after_ms,
        )
