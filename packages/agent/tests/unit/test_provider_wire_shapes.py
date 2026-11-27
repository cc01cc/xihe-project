"""PLAN-0381 M3（T3.3）：provider-compatible message shape。

契约 evidence/m3-contract.md §4 两层断言：
1. 咽喉点层——`to_langchain_messages` → `native_message`（`ApiChatModel` 的
   provider 投影，task-1202/1203 之后 XH 自己产出 wire 记录，不再经 SDK）；
2. 请求体层——`ApiChatModel._dispatch_body` 产出的 `messages` 数组，断言
   OpenAI 透传与 Anthropic `tool_use`/`tool_result` block 形状。

task-1301：原文件第二层直调 `litellm.acompletion` + 本地 TCP fixture 重放。
litellm 已随 task-1203 撤除，且它的 OpenAI→Anthropic 改写本来就是「把我们的
dict 再翻译一遍」——退化成两个库互测。现在断言落在 XH 自己的转换上，比原
来更强（少一层第三方转换也不再是黑盒）。
"""

import json
from typing import Any

import pytest
from langchain_core.messages import HumanMessage, SystemMessage

import xihe_agent.agent_runner.langgraph_runner as langgraph_runner_module
from xihe_agent.adapters.api_chat_model import native_message
from xihe_agent.interfaces.message import TextMessage, ToolCallRef
from xihe_agent.llm.api_request import chat_type, render_request


def _history_messages() -> list[Any]:
    """一段含配对的历史（ai(tool_calls)/tool/human），经 M1 映射产出。"""
    return langgraph_runner_module.to_langchain_messages(
        [
            TextMessage(
                role="ai",
                content="",
                tool_calls=(
                    ToolCallRef(call_id="c1", tool_name="read_file", arguments={"path": "a.txt"}),
                ),
            ),
            TextMessage(
                role="tool",
                content="file content",
                tool_call_id="c1",
                tool_name="read_file",
                status="completed",
            ),
            TextMessage(role="human", content="next round"),
        ]
    )


def _body_template(api_type_id: str) -> dict[str, Any]:
    api_type = chat_type(api_type_id, 1)
    template: dict[str, Any] = {
        "model": "${xh.model}",
        api_type.input_field: ["${xh.conversation_history}"],
        "stream": False,
    }
    if api_type.shape == "anthropic-messages":
        template["max_tokens"] = 256
    return template


def _provider_render(api_type_id: str, messages: list[Any], *, current: str = "next round") -> dict[str, Any]:
    """Render the request the chat route would post, without any socket.

    `ApiChatModel._dispatch_body` does exactly this: render the template, then
    append the `native_message` projection of the passed history into the
    apiType's input field. Reproducing it here keeps the assertion on XH's own
    bytes (task-1202 made CP the transport, so there is no provider socket to
    capture any more).
    """
    api_type = chat_type(api_type_id, 1)
    template = {
        "model": "${xh.model}",
        api_type.input_field: ["${xh.conversation_history}", {"role": "user", "content": "${xh.user_input}"}],
        "stream": False,
    }
    if api_type.shape == "anthropic-messages":
        template["max_tokens"] = 256
    history = [record for message in messages for record in native_message(message, api_type)]
    return render_request(
        json.dumps(template),
        api_type,
        {"model": "fixture", "conversation_history": history, "user_input": current},
    )


# --- 层 1：咽喉点（进程内，无 HTTP）-----------------------------------------


def test_openai_dict_shape_at_llm_choke_point() -> None:
    """`native_message` 是 XH 自己的 OpenAI wire 投影（原 `_create_message_dicts`）。"""
    api_type = chat_type("openai-chat-completions", 1)
    assistant, tool_msg, human = _history_messages()

    wire = [record for message in (assistant, tool_msg, human) for record in native_message(message, api_type)]

    assistant_wire, tool_wire, human_wire = wire
    assert assistant_wire["role"] == "assistant"
    call = assistant_wire["tool_calls"][0]
    assert call["id"] == "c1"
    assert call["type"] == "function"
    assert call["function"]["name"] == "read_file"
    # OpenAI 线：arguments 是 JSON 字符串（provider delta 表）
    assert json.loads(call["function"]["arguments"]) == {"path": "a.txt"}
    assert tool_wire == {"content": "file content", "role": "tool", "tool_call_id": "c1"}
    assert human_wire["role"] == "user"


def test_anthropic_dict_shape_at_llm_choke_point() -> None:
    """Anthropic 线：assistant 出 `tool_use` block，tool 结果出 `tool_result` block。"""
    api_type = chat_type("anthropic-messages", 1)
    assistant, tool_msg, human = _history_messages()

    wire = [record for message in (assistant, tool_msg, human) for record in native_message(message, api_type)]

    assistant_wire, tool_wire, human_wire = wire
    tool_use = next(block for block in assistant_wire["content"] if block.get("type") == "tool_use")
    assert tool_use["id"] == "c1"
    assert tool_use["name"] == "read_file"
    assert tool_use["input"] == {"path": "a.txt"}  # provider delta：object 而非字符串
    tool_result = next(block for block in tool_wire["content"] if block.get("type") == "tool_result")
    assert tool_result["tool_use_id"] == "c1"
    assert "file content" in json.dumps(tool_result["content"])
    assert human_wire["role"] == "user"


# --- 层 2：XH 产出的请求体（无 HTTP，断言即将发出的字节）--------------------


def test_openai_route_body_preserves_pairing() -> None:
    body = _provider_render("openai-chat-completions", _history_messages())

    assert body["model"] == "fixture"
    assert "tools" not in body, "历史回放不得携带可执行工具声明"
    wire_assistant, wire_tool, wire_human, wire_current = body["messages"]
    assert wire_assistant["tool_calls"][0]["id"] == "c1"
    assert wire_assistant["tool_calls"][0]["function"]["name"] == "read_file"
    assert json.loads(wire_assistant["tool_calls"][0]["function"]["arguments"]) == {"path": "a.txt"}
    assert wire_tool["role"] == "tool"
    assert wire_tool["tool_call_id"] == "c1"
    assert wire_tool["content"] == "file content"
    assert wire_human["role"] == "user"
    assert wire_current == {"role": "user", "content": "next round"}


def test_anthropic_route_body_emits_tool_use_blocks() -> None:
    body = _provider_render("anthropic-messages", _history_messages())

    # 历史回放不得把历史工具（read_file）声明为本请求可执行工具。
    # 原断言依赖 litellm 注入的 dummy_tool 占位；XH 不做注入，改为断言
    # 「body 里没有 tools 时也就没有工具名」——比依赖第三方占位更强。
    declared = {t.get("name", "") for t in body.get("tools") or []}
    assert "read_file" not in declared

    assistant = next(m for m in body["messages"] if m["role"] == "assistant" and m["content"])
    tool_use = next(block for block in assistant["content"] if block.get("type") == "tool_use")
    assert tool_use["id"] == "c1"
    assert tool_use["name"] == "read_file"
    assert tool_use["input"] == {"path": "a.txt"}  # provider delta：object 而非字符串
    tool_result_msg = next(
        m
        for m in body["messages"]
        if m["role"] == "user"
        and isinstance(m["content"], list)
        and any(b.get("type") == "tool_result" for b in m["content"])
    )
    tool_result = next(block for block in tool_result_msg["content"] if block.get("type") == "tool_result")
    assert tool_result["tool_use_id"] == "c1"
    assert "file content" in json.dumps(tool_result["content"])
    # 契约 §4 delta 表：completion 的 status→is_error 已由 XH 自己产出，
    # 不再依赖 provider 库的 delta 行为。
    assert tool_result["is_error"] is False


@pytest.mark.parametrize("api_type_id", ["openai-chat-completions", "anthropic-messages"])
def test_template_prompt_order_uses_provider_role_mapping(api_type_id: str) -> None:
    """模板前缀 + 选定的历史顺序经 XH 的 role 投影后仍按原序落盘。

    task-1301：原用例让 litellm 决定 Anthropic 的 system 提升与
    `mid_conversation_system` 改写。那两条策略随库消失，XH 的合同是
    「SystemMessage 在 Anthropic 线落成 user text block，不做提升」——
    按 XH 自己的规则断言，并把旧行为点名登记在这里。
    """
    ordered = [
        SystemMessage(content="template-prefix"),
        HumanMessage(content="history-marker"),
        SystemMessage(content="selected-platform-instructions"),
        HumanMessage(content="current-prompt"),
    ]
    # A distinct live-turn marker keeps the last record distinguishable from the
    # history record that happens to carry the same text.
    body = _provider_render(api_type_id, ordered, current="live-turn")

    if api_type_id == "openai-chat-completions":
        assert [(message["role"], message["content"]) for message in body["messages"]] == [
            ("system", "template-prefix"),
            ("user", "history-marker"),
            ("system", "selected-platform-instructions"),
            ("user", "current-prompt"),
            ("user", "live-turn"),
        ]
    else:
        # Anthropic has no system role on the wire: `native_message` renders a
        # SystemMessage as a user text block (see adapters/api_chat_model.py
        # `native_message`). The old test asserted litellm's top-level `system`
        # hoist; that behaviour left with the library, and claiming it here
        # would assert a translation XH no longer performs.
        assert [message["role"] for message in body["messages"]] == ["user"] * 5
        # Every record keeps its place; only the wire encoding differs (a
        # SystemMessage becomes a `text` block, a HumanMessage stays a string).
        rendered = [
            "".join(b.get("text", "") for b in message["content"])
            if isinstance(message["content"], list)
            else message["content"]
            for message in body["messages"]
        ]
        assert rendered == [
            "template-prefix",
            "history-marker",
            "selected-platform-instructions",
            "current-prompt",
            "live-turn",
        ]
