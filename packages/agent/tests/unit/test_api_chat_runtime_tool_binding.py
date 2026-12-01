"""task-1736 P0-3: no local image-generation face may be assembled."""

from __future__ import annotations

import ast
from pathlib import Path

import xihe_agent.api.chat as chat
import xihe_agent.app_state as app_state
from xihe_agent.agent_runner.langgraph_runner import LangGraphRunner


def test_chat_module_does_not_reference_local_generate_image_tool() -> None:
    tree = ast.parse(Path(chat.__file__).read_text(encoding="utf-8"))
    referenced_attributes = {
        node.attr
        for node in ast.walk(tree)
        if isinstance(node, ast.Attribute)
    }
    assert "generate_image_tool" not in referenced_attributes


def test_app_state_has_no_local_image_provider_injection() -> None:
    assert not hasattr(app_state, "image_provider_manager")
    assert not hasattr(app_state, "generate_image_tool")
    assert not hasattr(app_state, "legacy_generate_image_tool")


def test_default_runner_local_faces_exclude_generate_image() -> None:
    runner = LangGraphRunner(model_factory=lambda: None)
    local_names = getattr(runner._event_adapter, "_local_tool_names")
    assert "request_approval" in local_names
    assert "ask_user" in local_names
    assert "generate_image" not in local_names
