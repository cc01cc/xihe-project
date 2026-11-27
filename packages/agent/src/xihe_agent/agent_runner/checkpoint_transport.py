"""sync/async CP HTTP transport — mixin split out of `checkpoint_saver.py` (task-1335).

Methods below are moved **verbatim**: names and signatures are unchanged, so
`saver.<method>` still resolves on the owning instance and tests that call
`saver._tuple(...)`, `saver._value_for_storage(...)` or monkeypatch
`saver._request_sync` behave exactly as before.
"""
from __future__ import annotations

from typing import Any

import httpx
from loguru import logger

from xihe_agent.agent_runner.checkpoint_types import (
    CheckpointNotFoundError,
    CheckpointSaverAttrs,
    CheckpointStoreError,
)


class CheckpointTransport(CheckpointSaverAttrs):
    """Extracted from the saver class (task-1335) — moved verbatim.

    Method names and signatures are unchanged; the owning class inherits
    this mixin, so call sites and tests resolve exactly as before.
    """

    def _request_sync(
        self, method: str, path: str, *, json: Any = None, params: Any = None, allow_not_found: bool = False
    ) -> Any:
        try:
            # Internal CP only: never read env proxies (PLAN-0539).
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
                raise CheckpointNotFoundError(
                    f"CP checkpoint request not found (method={method}, path={path})"
                )
            raise CheckpointStoreError(
                f"CP checkpoint request failed (status={response.status_code}, "
                f"method={method}, path={path})"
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
            # Internal CP only: never read env proxies (PLAN-0539).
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
                raise CheckpointNotFoundError(
                    f"CP checkpoint request not found (method={method}, path={path})"
                )
            raise CheckpointStoreError(
                f"CP checkpoint request failed (status={response.status_code}, "
                f"method={method}, path={path})"
            )
        if response.status_code == 204:
            return None
        try:
            return response.json()
        except ValueError:
            raise CheckpointStoreError("CP checkpoint response is invalid") from None
