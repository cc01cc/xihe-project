"""Shared approval tool fixture and publication helpers for approval_tool tests."""

import asyncio

import pytest

from xihe_agent.adapters.approval_tool import ApprovalAgentTool
from xihe_agent.interfaces.context import AgentContext


@pytest.fixture
def tool():
    return ApprovalAgentTool(timeout_seconds=1)


def _make_context(session_id: str, metadata: dict | None = None) -> AgentContext:
    context = AgentContext.empty(session_id)
    if metadata:
        context.metadata.update(metadata)
    return context


def _publishing_sink(published: list[dict]):
    async def publish(payload):
        published.append(payload)

    return publish


def _wait_for_published(published: list[dict], expected: int = 1):
    async def wait():
        for _ in range(100):
            if len(published) >= expected:
                return
            await asyncio.sleep(0)
        raise AssertionError(f"expected {expected} published events, got {len(published)}")

    return wait()
