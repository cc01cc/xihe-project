"""Parent-owned tool gateway for the code-mode spike.

The guest never gets a tool implementation. It gets a JSON function that emits
a frame; this class validates the frozen binding table, applies a hard per-run
call budget, and only then invokes the supplied executor. In production that
executor is the existing CP logical-MCP path. Here it is injectable so the
spike can prove the boundary without importing any MCP transport.
"""

from __future__ import annotations

from collections.abc import Awaitable, Callable
from typing import Any

from xihe_agent.code_mode_spike.protocol import ToolBinding
from xihe_agent.tool_catalog import CatalogEntry


class GatewayError(Exception):
    pass


class ToolGateway:
    def __init__(
        self,
        bindings: tuple[ToolBinding, ...],
        executor: Callable[[str, dict[str, Any]], Awaitable[str]],
        *,
        max_calls: int = 128,
        frozen_catalog: tuple[CatalogEntry, ...] | None = None,
    ) -> None:
        self._bindings = {binding.js_name: binding for binding in bindings}
        self._executor = executor
        self._max_calls = max_calls
        self._frozen_catalog = (
            {entry.name: entry for entry in frozen_catalog}
            if frozen_catalog is not None
            else None
        )
        self.calls = 0

    def assert_available(self, js_name: str) -> ToolBinding:
        binding = self._bindings.get(js_name)
        if binding is None:
            raise GatewayError(f"tool '{js_name}' is not in the frozen binding table")
        return binding

    async def dispatch(self, js_name: str, arguments: Any) -> str:
        binding = self.assert_available(js_name)
        self._assert_frozen(binding)
        if not isinstance(arguments, dict) or isinstance(arguments, bool):
            raise GatewayError(f"tools.{js_name} expects one object argument")
        if self.calls >= self._max_calls:
            raise GatewayError("nested tool-call budget exhausted")
        self.calls += 1
        return await self._executor(binding.name, arguments)

    def _assert_frozen(self, binding: ToolBinding) -> None:
        """A grant name is not a target until the Run snapshot still contains it."""
        if self._frozen_catalog is None:
            return
        target = self._frozen_catalog.get(binding.name)
        if target is None:
            raise GatewayError(f"tool '{binding.name}' is not in the Run's frozen catalog")
        if target.fingerprint != binding.fingerprint:
            raise GatewayError(
                f"tool '{binding.name}' no longer matches the Run's frozen schema fingerprint"
            )

