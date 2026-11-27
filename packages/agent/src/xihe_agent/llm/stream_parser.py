"""SSE stream parser: provider event lines -> NativeResponse (task-1268).

Split out of `llm/api_sender.py`. Pure state machine; no transport, no retry.
Behavior moved verbatim.
"""

from __future__ import annotations

import copy
from typing import Any

from xihe_agent.llm.api_request import ApiRequestError, ChatApiType, strict_json
from xihe_agent.llm.error_classification import (
    LLM_PROVIDER_ERROR,
    LLM_PROVIDER_INVALID_RESPONSE,
    LLM_PROVIDER_STREAM_TRUNCATED,
)
from xihe_agent.llm.native_response import (
    NativeResponse,
    _array,
    _object,
    _text,
    parse_response,
)


class StreamParser:
    def __init__(self, api_type: ChatApiType):
        self.api_type = api_type
        self.complete = False
        self.message: dict[str, Any] = {"role": "assistant", "content": ""}
        self.calls: dict[int, dict[str, Any]] = {}
        self.blocks: dict[int, dict[str, Any]] = {}
        self.open_blocks: set[int] = set()
        self.usage: dict[str, Any] = {}
        self.finish: str | None = None
        self.response: dict[str, Any] | None = None
        self.started = False

    def feed(self, event: str, raw: str) -> tuple[str, str]:
        if self.complete:
            raise ApiRequestError(LLM_PROVIDER_INVALID_RESPONSE, 502)
        if raw == "[DONE]" and self.api_type.shape == "chat-completions":
            self.finish = self.finish or "stop"
            self.complete = True
            return "", ""
        try:
            data = _object(strict_json(raw))
            return self._feed(event, data)
        except (KeyError, TypeError, ValueError, IndexError) as exc:
            raise ApiRequestError(LLM_PROVIDER_INVALID_RESPONSE, 502) from exc
        except ApiRequestError as exc:
            if exc.code in {"INVALID_JSON", "DUPLICATE_JSON_KEY"}:
                raise ApiRequestError(LLM_PROVIDER_INVALID_RESPONSE, 502) from exc
            raise

    def _feed(self, event: str, data: dict[str, Any]) -> tuple[str, str]:
        if (
            data.get("error")
            or event == "error"
            or data.get("type") in {"error", "response.failed", "response.incomplete"}
        ):
            raise ApiRequestError(LLM_PROVIDER_ERROR, 502)
        if self.api_type.shape == "chat-completions":
            # openai-compat providers emit explicit JSON nulls where the spec
            # omits optional fields (`choices`, `role`, `content`, `tool_calls`,
            # `function`, per-fragment `name`/`arguments`); a present null means
            # "absent", while every other wrong type stays rejected
            # (PLAN-0493 T0.2 approved minimal-patch class).
            if "usage" in data and data["usage"] is not None:
                self.usage = _object(data["usage"])
            choices = _array(data.get("choices"), nullable=True)
            if not choices:
                return "", ""
            if len(choices) != 1 or choices[0].get("index", 0) != 0:
                raise ApiRequestError(LLM_PROVIDER_INVALID_RESPONSE, 502)
            choice = _object(choices[0])
            delta = _object(choice.get("delta") or {})
            if (delta.get("role") or "assistant") != "assistant":
                raise ApiRequestError(LLM_PROVIDER_INVALID_RESPONSE, 502)
            text = delta.get("content") or ""
            _text(text)
            self.message["content"] += text
            # PLAN-0761 (BL-555): OpenAI-compatible reasoning models (DeepSeek-R1, QwQ,
            # MiMo, GLM-think, ...) carry the thinking chain in `reasoning_content`; it is
            # optional in the wire spec, so an absent/None value means "no reasoning this
            # chunk" and every other non-string shape stays rejected (same rule as
            # `_array(..., nullable=True)` above). Without this the whole non-Anthropic
            # route would have no reasoning carrier at all - the exact gap BL-555 records.
            reasoning_value = delta.get("reasoning_content")
            if reasoning_value is not None:
                reasoning = _text(reasoning_value)
            else:
                reasoning = ""
            for call in _array(delta.get("tool_calls"), nullable=True):
                index = call.get("index")
                if type(index) is not int:
                    raise ApiRequestError(LLM_PROVIDER_INVALID_RESPONSE, 502)
                target = self.calls.setdefault(
                    index, {"id": "", "type": "function", "function": {"name": "", "arguments": ""}}
                )
                if call.get("id"):
                    target["id"] = call["id"]
                function = _object(call.get("function") or {})
                for field in ("name", "arguments"):
                    target["function"][field] += _text(function.get(field) or "")
            if choice.get("finish_reason"):
                self.finish = _text(choice["finish_reason"])
            return text, reasoning
        if self.api_type.shape == "anthropic-messages":
            kind = data.get("type")
            if event and event != kind:
                raise ApiRequestError(LLM_PROVIDER_INVALID_RESPONSE, 502)
            if kind == "message_start":
                if self.started:
                    raise ApiRequestError(LLM_PROVIDER_INVALID_RESPONSE, 502)
                self.started = True
                self.usage = _object(data["message"].get("usage", {})).copy()
            elif kind == "content_block_start":
                index = data["index"]
                if not self.started or type(index) is not int or index in self.blocks:
                    raise ApiRequestError(LLM_PROVIDER_INVALID_RESPONSE, 502)
                self.blocks[index] = copy.deepcopy(_object(data["content_block"]))
                self.open_blocks.add(index)
            elif kind == "content_block_delta":
                index = data["index"]
                if index not in self.open_blocks:
                    raise ApiRequestError(LLM_PROVIDER_INVALID_RESPONSE, 502)
                block = self.blocks[index]
                delta = _object(data["delta"])
                delta_type = delta.get("type")
                if delta_type == "text_delta" and block.get("type") == "text":
                    text = _text(delta["text"])
                    block["text"] = block.get("text", "") + text
                    return text, ""
                if delta_type == "input_json_delta" and block.get("type") == "tool_use":
                    block["_partial_json"] = block.get("_partial_json", "") + _text(delta["partial_json"])
                elif delta_type == "thinking_delta" and block.get("type") == "thinking":
                    text = _text(delta["thinking"])
                    block["thinking"] = block.get("thinking", "") + text
                    return "", text
                elif delta_type == "signature_delta" and block.get("type") == "thinking":
                    block["signature"] = block.get("signature", "") + _text(delta["signature"])
                else:
                    raise ApiRequestError(LLM_PROVIDER_INVALID_RESPONSE, 502)
            elif kind == "content_block_stop":
                index = data["index"]
                if index not in self.open_blocks:
                    raise ApiRequestError(LLM_PROVIDER_INVALID_RESPONSE, 502)
                self.open_blocks.remove(index)
                block = self.blocks[index]
                if "_partial_json" in block:
                    block["input"] = strict_json(block.pop("_partial_json"))
            elif kind == "message_delta":
                self.finish = data.get("delta", {}).get("stop_reason")
                self.usage.update(_object(data.get("usage", {})))
            elif kind == "message_stop":
                if not self.started or self.open_blocks or not self.finish:
                    raise ApiRequestError(LLM_PROVIDER_INVALID_RESPONSE, 502)
                self.complete = True
            elif kind != "ping":
                raise ApiRequestError(LLM_PROVIDER_INVALID_RESPONSE, 502)
            return "", ""
        kind = data.get("type")
        if event and event != kind:
            raise ApiRequestError(LLM_PROVIDER_INVALID_RESPONSE, 502)
        if kind == "response.output_text.delta":
            return _text(data.get("delta")), ""
        if kind in {"response.reasoning_text.delta", "response.reasoning_summary_text.delta"}:
            return "", _text(data.get("delta"))
        if kind == "response.completed":
            self.response = _object(data.get("response"))
            self.complete = True
        elif not isinstance(kind, str) or not kind.startswith("response."):
            raise ApiRequestError(LLM_PROVIDER_INVALID_RESPONSE, 502)
        return "", ""

    def result(self) -> NativeResponse:
        if not self.complete:
            raise ApiRequestError(LLM_PROVIDER_STREAM_TRUNCATED, 502)
        if self.api_type.shape == "chat-completions":
            if self.calls:
                self.message["tool_calls"] = [self.calls[i] for i in sorted(self.calls)]
            return parse_response(
                {"choices": [{"message": self.message, "finish_reason": self.finish}], "usage": self.usage},
                self.api_type,
            )
        if self.api_type.shape == "anthropic-messages":
            return parse_response(
                {
                    "role": "assistant",
                    "content": [self.blocks[i] for i in sorted(self.blocks)],
                    "stop_reason": self.finish,
                    "usage": self.usage,
                },
                self.api_type,
            )
        return parse_response(self.response, self.api_type)


