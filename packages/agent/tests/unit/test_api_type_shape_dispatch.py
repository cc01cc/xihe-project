"""task-1198: apiType branching keys off wire shape, never the registry id.

Counterproof for the shape refactor: an api type with an arbitrary,
unregistered id but the same shape must behave exactly like its registry
sibling. Every branch below is reached through ``shape``; the id is only a name.
"""

from __future__ import annotations

import re
from pathlib import Path
from typing import Any

import pytest
from langchain_core.messages import AIMessage, HumanMessage, SystemMessage, ToolMessage

from xihe_agent.adapters.api_chat_model import native_message, native_tools
from xihe_agent.interfaces.tool import ToolSpec
from xihe_agent.llm.api_request import (
    CHAT_TYPES,
    SHAPE_ANTHROPIC_MESSAGES,
    SHAPE_CHAT_COMPLETIONS,
    SHAPE_RESPONSES,
    ChatApiType,
    shape_for_type,
    validate_body,
)
from xihe_agent.llm.api_sender import ApiSender, parse_response

RENAMED_ID = "vendor-renamed-by-task-1198"

_SHAPE_BRANCH_SOURCES = (
    "llm/api_request.py",
    "llm/api_sender.py",
    "adapters/api_chat_model.py",
    "interfaces/history_safety.py",
)


def _renamed(shape: str, input_field: str = "messages") -> ChatApiType:
    return ChatApiType(RENAMED_ID, "/probe", input_field, shape)


class _Tool:
    def __init__(self, name: str) -> None:
        self.spec = ToolSpec(name=name, description="probe", input_schema={"type": "object"})


def test_registry_shapes_are_named_not_inferred() -> None:
    assert shape_for_type("openai-chat-completions") == SHAPE_CHAT_COMPLETIONS
    assert shape_for_type("anthropic-messages") == SHAPE_ANTHROPIC_MESSAGES
    assert shape_for_type("openai-responses") == SHAPE_RESPONSES
    assert shape_for_type("not-a-registered-id") is None
    assert shape_for_type(None) is None


def test_renamed_responses_id_leaves_no_alias_behind() -> None:
    """task-1199 + D-1953: the old id is replaced outright; nothing resolves it any more.

    The registry set is asserted exactly, so an alias cannot be reintroduced without failing here
    (the old literal is deliberately not spelled in this file).
    """
    primary = CHAT_TYPES["openai-responses"]
    assert primary.shape == SHAPE_RESPONSES
    assert primary.path == "/responses"
    assert primary.input_field == "input"
    assert set(CHAT_TYPES) == {
        "openai-chat-completions",
        "anthropic-messages",
        "openai-responses",
    }
    assert shape_for_type("legacy-responses-id") is None


def test_responses_shape_does_not_need_the_mimo_id() -> None:
    api_type = _renamed(SHAPE_RESPONSES, "input")
    body: dict[str, Any] = {
        "model": "probe",
        "input": [
            {"type": "function_call", "call_id": "call-1", "name": "read_file", "arguments": "{}"},
            {"type": "function_call_output", "call_id": "call-1", "output": "ok"},
        ],
    }
    validate_body(body, api_type)
    parsed = parse_response(
        {
            "status": "completed",
            "output": [
                {
                    "type": "message",
                    "role": "assistant",
                    "content": [{"type": "output_text", "text": "hello"}],
                }
            ],
        },
        api_type,
    )
    assert parsed.text == "hello"
    assert native_message(ToolMessage(content="ok", tool_call_id="call-1"), api_type) == [
        {"type": "function_call_output", "call_id": "call-1", "output": "ok"}
    ]
    assert native_tools([_Tool("read_file")], api_type)[0]["type"] == "function"
    assert native_tools([_Tool("read_file")], api_type)[0]["strict"] is False


def test_chat_completions_shape_does_not_need_the_openai_id() -> None:
    api_type = _renamed(SHAPE_CHAT_COMPLETIONS)
    parsed = parse_response(
        {
            "choices": [{"message": {"role": "assistant", "content": "hi"}, "finish_reason": "stop"}],
            "usage": {"prompt_tokens": 1, "completion_tokens": 2},
        },
        api_type,
    )
    assert parsed.text == "hi"
    assert native_message(ToolMessage(content="ok", tool_call_id="call-1"), api_type) == [
        {"role": "tool", "tool_call_id": "call-1", "content": "ok"}
    ]
    tools = native_tools([_Tool("read_file")], api_type)
    assert tools[0]["function"]["name"] == "read_file"
    assert "strict" not in tools[0]


def test_anthropic_shape_does_not_need_the_anthropic_id() -> None:
    api_type = _renamed(SHAPE_ANTHROPIC_MESSAGES)
    validate_body({"model": "probe", "messages": [{"role": "user", "content": "hi"}], "max_tokens": 8}, api_type)
    assert native_message(SystemMessage(content="facts"), api_type) == [
        {"role": "user", "content": [{"type": "text", "text": "facts"}]}
    ]
    assert native_message(ToolMessage(content="ok", tool_call_id="call-1"), api_type) == [
        {
            "role": "user",
            "content": [
                {
                    "type": "tool_result",
                    "tool_use_id": "call-1",
                    "content": "ok",
                    "is_error": False,
                }
            ],
        }
    ]
    tools = native_tools([_Tool("read_file")], api_type)
    assert tools[0]["input_schema"] == {"type": "object"}
    assert "function" not in tools[0]


def test_same_shape_and_id_still_matches_durable_identity() -> None:
    """Identity checks stay on the id; only protocol branching moved to shape."""

    registered = CHAT_TYPES["openai-responses"]
    assert registered.id == "openai-responses"
    assert registered.shape == SHAPE_RESPONSES
    message = AIMessage(
        content="",
        additional_kwargs={
            "apiTypeId": registered.id,
            "apiTypeVersion": registered.version,
            "nativeRecords": [{"type": "function_call", "call_id": "call-1", "name": "read_file", "arguments": "{}"}],
        },
    )
    assert native_message(message, registered) == message.additional_kwargs["nativeRecords"]


def test_human_message_roles_are_shared_by_chat_shapes() -> None:
    for shape in (SHAPE_CHAT_COMPLETIONS, SHAPE_ANTHROPIC_MESSAGES, SHAPE_RESPONSES):
        assert native_message(HumanMessage(content="hi"), _renamed(shape)) == [{"role": "user", "content": "hi"}]


def test_shape_branch_sites_do_not_compare_registry_ids() -> None:
    """Guard the refactor: no protocol branch may select on an apiType id literal."""

    root = Path(__file__).resolve().parents[2] / "src" / "xihe_agent"
    id_literal = re.compile(r'api_type\.id\s*==|\bapi_type_id\s*==\s*"')
    offenders = [
        f"{relative}:{lineno}: {line.strip()}"
        for relative in _SHAPE_BRANCH_SOURCES
        for lineno, line in enumerate((root / relative).read_text(encoding="utf-8").splitlines(), 1)
        if id_literal.search(line)
    ]
    assert offenders == []


def _grant(type_id: str) -> dict[str, Any]:
    return {
        "apiTypeId": type_id,
        "apiTypeVersion": 1,
        "operation": "chat",
        "apiKey": "fixture-key",
        "baseUrl": "http://fixture.invalid/v1",
        "toolsSupported": True,
        "visionSupported": True,
    }


@pytest.mark.parametrize(
    ("shape", "header"),
    [
        ("chat-completions", "Authorization"),
        ("anthropic-messages", "x-api-key"),
        ("responses", "api-key"),
    ],
)
def test_sender_auth_header_follows_shape_not_id(shape: str, header: str) -> None:
    sender = ApiSender(_renamed(shape), _grant(RENAMED_ID), "req", 1.0)
    assert sender.url == "http://fixture.invalid/v1/probe"
    assert header in sender.headers
