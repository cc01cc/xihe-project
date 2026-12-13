"""Shared fake tools and the per-test diagnostics ledger reset for runner tests."""

import pytest

from xihe_agent.context.diagnostics import get_diagnostics_log
from xihe_agent.interfaces.tool import ToolSpec


class FakeTool:
    """Minimal BaseAgentTool implementation for unit tests."""

    def __init__(self, name: str = "fake_tool"):
        self._spec = ToolSpec(
            name=name,
            description="A fake tool",
            input_schema={
                "type": "object",
                "properties": {"query": {"type": "string"}},
                "required": ["query"],
            },
        )

    @property
    def spec(self) -> ToolSpec:
        return self._spec

    async def execute(self, input: dict, context: dict) -> dict:
        return {"content": f"result for {input.get('query', '')}"}


@pytest.fixture(autouse=True)
def _reset_diagnostics_ledger():
    """Keep the process-level session record isolated per test."""
    get_diagnostics_log().reset()
    yield
    get_diagnostics_log().reset()
