"""list/iter paging over CP checkpoints — mixin split out of `checkpoint_saver.py` (task-1335).

Methods below are moved **verbatim**: names and signatures are unchanged, so
`saver.<method>` still resolves on the owning instance and tests that call
`saver._tuple(...)`, `saver._value_for_storage(...)` or monkeypatch
`saver._request_sync` behave exactly as before.
"""
from __future__ import annotations

from collections.abc import AsyncIterator, Iterator
from typing import Any
from urllib.parse import quote

from langchain_core.runnables import RunnableConfig
from langgraph.checkpoint.base import CheckpointTuple

from xihe_agent.agent_runner.checkpoint_types import (
    CheckpointSaverAttrs,
    CheckpointStoreError,
    _BuiltinList,
)


class CheckpointListPaging(CheckpointSaverAttrs):
    """Extracted from the saver class (task-1335) — moved verbatim.

    Method names and signatures are unchanged; the owning class inherits
    this mixin, so call sites and tests resolve exactly as before.
    """

    def list(
        self,
        config: RunnableConfig | None,
        *,
        filter: dict[str, Any] | None = None,
        before: RunnableConfig | None = None,
        limit: int | None = None,
    ) -> Iterator[CheckpointTuple]:
        _, checkpoint_ns, _ = self._config_parts(config or {})
        if not self._filter_is_storable(filter):
            return iter(())
        before_id = None
        if before is not None:
            before_thread_id, before_ns, before_id = self._config_parts(before)
            if before_thread_id != self.thread_id or before_ns != checkpoint_ns:
                raise CheckpointStoreError("CP checkpoint list scope mismatch")
        return self._iter_sync(checkpoint_ns=checkpoint_ns, before_checkpoint_id=before_id, limit=limit, filter=filter)

    def _list_sync(
        self,
        *,
        checkpoint_ns: str,
        before_checkpoint_id: str | None = None,
        limit: int | None = None,
        filter: dict[str, Any] | None = None,
    ) -> _BuiltinList[dict[str, Any]]:
        page_limit = self._page_limit(limit)
        params: dict[str, Any] = {**self._owner, "checkpointNs": checkpoint_ns, "limit": page_limit}
        if before_checkpoint_id is not None:
            params["beforeCheckpointId"] = before_checkpoint_id
        self._add_filter_params(params, filter)
        page = self._request_sync("GET", f"/{quote(self.thread_id, safe='')}/checkpoints", params=params)
        return self._validate_list_page(page, page_limit)

    async def _list_async(
        self,
        *,
        checkpoint_ns: str,
        before_checkpoint_id: str | None = None,
        limit: int | None = None,
        filter: dict[str, Any] | None = None,
    ) -> _BuiltinList[dict[str, Any]]:
        page_limit = self._page_limit(limit)
        params: dict[str, Any] = {**self._owner, "checkpointNs": checkpoint_ns, "limit": page_limit}
        if before_checkpoint_id is not None:
            params["beforeCheckpointId"] = before_checkpoint_id
        self._add_filter_params(params, filter)
        page = await self._arequest("GET", f"/{quote(self.thread_id, safe='')}/checkpoints", params=params)
        return self._validate_list_page(page, page_limit)

    @classmethod
    def _page_limit(cls, limit: int | None) -> int:
        if limit is None:
            return cls._LIST_PAGE_SIZE
        if isinstance(limit, bool) or not isinstance(limit, int) or limit < 0:
            raise CheckpointStoreError("CP checkpoint list limit is invalid")
        return min(cls._LIST_PAGE_SIZE, limit)

    @staticmethod
    def _validate_list_page(page: Any, page_limit: int) -> _BuiltinList[dict[str, Any]]:
        if not isinstance(page, list) or len(page) > page_limit:
            raise CheckpointStoreError("CP checkpoint response is invalid")
        if any(not isinstance(row, dict) for row in page):
            raise CheckpointStoreError("CP checkpoint response is invalid")
        return page

    def _iter_sync(
        self, *, checkpoint_ns: str, before_checkpoint_id: str | None, limit: int | None, filter: dict[str, Any] | None
    ) -> Iterator[CheckpointTuple]:
        if limit is not None and limit <= 0:
            return
        cursor = before_checkpoint_id
        yielded = 0
        while limit is None or yielded < limit:
            page_limit = min(self._LIST_PAGE_SIZE, limit - yielded) if limit is not None else self._LIST_PAGE_SIZE
            page = self._list_sync(
                checkpoint_ns=checkpoint_ns,
                before_checkpoint_id=cursor,
                limit=page_limit,
                filter=filter,
            )
            for row in page:
                checkpoint_tuple = self._tuple(row)
                if filter and any(checkpoint_tuple.metadata.get(key) != value for key, value in filter.items()):
                    continue
                yield checkpoint_tuple
                yielded += 1
                if limit is not None and yielded >= limit:
                    return
            if len(page) < page_limit:
                return
            cursor = self._safe_bounded_id(page[-1].get("checkpointId"), "checkpoint id")

    async def _iter_async(
        self, *, checkpoint_ns: str, before_checkpoint_id: str | None, limit: int | None, filter: dict[str, Any] | None
    ) -> AsyncIterator[CheckpointTuple]:
        if limit is not None and limit <= 0:
            return
        cursor = before_checkpoint_id
        yielded = 0
        while limit is None or yielded < limit:
            page_limit = min(self._LIST_PAGE_SIZE, limit - yielded) if limit is not None else self._LIST_PAGE_SIZE
            page = await self._list_async(
                checkpoint_ns=checkpoint_ns,
                before_checkpoint_id=cursor,
                limit=page_limit,
                filter=filter,
            )
            for row in page:
                checkpoint_tuple = self._tuple(row)
                if filter and any(checkpoint_tuple.metadata.get(key) != value for key, value in filter.items()):
                    continue
                yield checkpoint_tuple
                yielded += 1
                if limit is not None and yielded >= limit:
                    return
            if len(page) < page_limit:
                return
            cursor = self._safe_bounded_id(page[-1].get("checkpointId"), "checkpoint id")

    def _filtered_tuples(
        self, rows: _BuiltinList[dict[str, Any]], filter: dict[str, Any] | None
    ) -> _BuiltinList[CheckpointTuple]:
        result = []
        for row in rows:
            checkpoint_tuple = self._tuple(row)
            if filter and any(checkpoint_tuple.metadata.get(key) != value for key, value in filter.items()):
                continue
            result.append(checkpoint_tuple)
        return result

    @staticmethod
    def _filter_is_storable(filter: dict[str, Any] | None) -> bool:
        if not filter:
            return True
        if any(key not in {"source", "step"} for key in filter):
            return False
        source = filter.get("source")
        if source is not None and source not in {"input", "loop", "update", "fork"}:
            return False
        step = filter.get("step")
        return step is None or (isinstance(step, int) and not isinstance(step, bool) and -1 <= step <= 1_000_000_000)

    @staticmethod
    def _add_filter_params(params: dict[str, Any], filter: dict[str, Any] | None) -> None:
        if not filter:
            return
        source = filter.get("source")
        if isinstance(source, str):
            params["filterSource"] = source
        step = filter.get("step")
        if isinstance(step, int) and not isinstance(step, bool):
            params["filterStep"] = step
