"""Native wire helpers for `api_chat_model.py`: tools, messages, history, carrier.

`api_chat_model.py` re-exports these names, so existing import paths keep
resolving.
"""

from __future__ import annotations

import copy
import json
from collections.abc import Sequence
from typing import TYPE_CHECKING, Any

from langchain_core.messages import AIMessage, BaseMessage, HumanMessage, SystemMessage, ToolMessage

from xihe_agent.interfaces.message import Message
from xihe_agent.interfaces.tool import BaseAgentTool
from xihe_agent.llm.api_request import ApiRequestError, ChatApiType

if TYPE_CHECKING:  # the model class is re-exported by the host module; only its name is needed here
    from xihe_agent.adapters.api_chat_model import ApiChatModel


def native_tools(tools: Sequence[BaseAgentTool], api_type: ChatApiType) -> list[dict[str, Any]]:
    result: list[dict[str, Any]] = []
    for tool in tools:
        spec = tool.spec
        function = {"name": spec.name, "description": spec.description, "parameters": copy.deepcopy(spec.input_schema)}
        if api_type.shape == "anthropic-messages":
            result.append(
                {"name": spec.name, "description": spec.description, "input_schema": copy.deepcopy(spec.input_schema)}
            )
        elif api_type.shape == "responses":
            result.append({"type": "function", **function, "strict": False})
        else:
            result.append({"type": "function", "function": function})
    return result


def native_message(message: BaseMessage, api_type: ChatApiType) -> list[dict[str, Any]]:
    if isinstance(message, AIMessage):
        preserved = message.additional_kwargs.get("nativeRecords")
        if isinstance(preserved, list):
            if (
                message.additional_kwargs.get("apiTypeId") != api_type.id
                or message.additional_kwargs.get("apiTypeVersion") != api_type.version
            ):
                raise ApiRequestError("API_TYPE_TEMPLATE_MISMATCH", 409)
            return copy.deepcopy(preserved)
        calls = message.tool_calls
        if api_type.shape == "anthropic-messages":
            blocks: list[dict[str, Any]] = [{"type": "text", "text": message.content}] if message.content else []
            blocks.extend(
                {"type": "tool_use", "id": call["id"], "name": call["name"], "input": call["args"]} for call in calls
            )
            return [{"role": "assistant", "content": blocks}]
        if api_type.shape == "responses":
            result: list[dict[str, Any]] = (
                [
                    {
                        "type": "message",
                        "role": "assistant",
                        "content": [{"type": "output_text", "text": message.content}],
                    }
                ]
                if message.content
                else []
            )
            result.extend(
                {
                    "type": "function_call",
                    "call_id": call["id"],
                    "name": call["name"],
                    "arguments": json.dumps(call["args"], ensure_ascii=False),
                }
                for call in calls
            )
            return result
        entry: dict[str, Any] = {"role": "assistant", "content": message.content or None}
        if calls:
            entry["tool_calls"] = [
                {
                    "type": "function",
                    "id": call["id"],
                    "function": {"name": call["name"], "arguments": json.dumps(call["args"], ensure_ascii=False)},
                }
                for call in calls
            ]
        return [entry]
    if isinstance(message, ToolMessage):
        if api_type.shape == "anthropic-messages":
            return [
                {
                    "role": "user",
                    "content": [
                        {
                            "type": "tool_result",
                            "tool_use_id": message.tool_call_id,
                            "content": message.content,
                            "is_error": message.status == "error",
                        }
                    ],
                }
            ]
        if api_type.shape == "responses":
            return [{"type": "function_call_output", "call_id": message.tool_call_id, "output": message.content}]
        return [{"role": "tool", "tool_call_id": message.tool_call_id, "content": message.content}]
    role = "user" if isinstance(message, HumanMessage) else "system"
    if api_type.shape == "anthropic-messages" and isinstance(message, SystemMessage):
        # Anthropic has no system role; historical facts ride inside a user block.
        return [{"role": "user", "content": [{"type": "text", "text": str(message.content)}]}]
    return [{"role": role, "content": message.content}]


def native_history(messages: Sequence[Message], api_type: ChatApiType) -> list[dict[str, Any]]:
    # Reuse existing durable pairing/missing-result rules only for history;
    # the template-authored request body never passes through this converter.
    from xihe_agent.agent_runner.langgraph_runner import to_langchain_messages
    from xihe_agent.interfaces.history_safety import mask_historical_messages, mask_native_tool_outputs

    result: list[dict[str, Any]] = []
    pending: list[Message] = []
    safe_messages = mask_historical_messages(messages)

    def flush() -> None:
        result.extend(
            record for message in to_langchain_messages(pending) for record in native_message(message, api_type)
        )
        pending.clear()

    for message in safe_messages:
        records = getattr(message, "native_records", None)
        if records is None:
            pending.append(message)
            continue
        flush()
        if (
            getattr(message, "api_type_id", "") != api_type.id
            or getattr(message, "api_type_version", None) != api_type.version
        ):
            raise ApiRequestError("API_TYPE_TEMPLATE_MISMATCH", 409)
        result.extend(mask_native_tool_outputs(api_type.shape, records))
    flush()
    return result


def durable_native_carrier(model: ApiChatModel, limit: int) -> dict[str, Any]:
    """Bound tool-call arguments and replace tool-result bodies before append.

    Credential results retain their fixed credential placeholder. Other results
    use a generic placeholder because durable history lacks trusted schema
    provenance for cross-Run reuse.
    """
    from xihe_agent.interfaces.context import bound_tool_arguments, compact_json
    from xihe_agent.interfaces.history_safety import mask_native_tool_outputs
    from xihe_agent.llm.api_request import strict_json

    records = copy.deepcopy(model.native_records)
    for record in records:
        if model.api_type.shape == "chat-completions":
            for call in record.get("tool_calls", []):
                function = call["function"]
                function["arguments"] = compact_json(bound_tool_arguments(strict_json(function["arguments"])))
        elif model.api_type.shape == "anthropic-messages":
            for block in record.get("content", []):
                if not isinstance(block, dict):
                    continue
                if block.get("type") == "tool_use":
                    block["input"] = bound_tool_arguments(block.get("input"))
        else:
            if record.get("type") == "function_call":
                record["arguments"] = compact_json(bound_tool_arguments(strict_json(record["arguments"])))
    records = mask_native_tool_outputs(model.api_type.shape, records)
    carrier = {"apiTypeId": model.api_type.id, "apiTypeVersion": model.api_type.version, "nativeRecords": records}
    if len(compact_json(carrier)) > limit:
        raise ApiRequestError("CONTEXT_BUILD_FAILED")
    return carrier
