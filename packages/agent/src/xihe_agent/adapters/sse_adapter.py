import json
from collections.abc import AsyncIterator
from typing import Any

from langchain_core.messages import BaseMessage, ToolMessage

from xihe_agent import event_keys as event_key
from xihe_agent.interfaces.agent_runner import AgentEvent
from xihe_agent.interfaces.event_adapter import EventAdapter
from xihe_agent.interfaces.tool import (
    ACQUIRE_CREDENTIAL_TOOL_NAME,
    CREDENTIAL_DELIVERED_PLACEHOLDER,
    TOOL_RESULT_REFUSAL_CODE_KEY,
    TOOL_RESULT_STATUS_KEY,
    normalize_tool_refusal_code,
    normalize_tool_result_status,
    project_tool_result_for_presentation,
    unwrap_checkpoint_safe_tool_output,
)
from xihe_agent.interfaces.tool_entity_refs import (
    TOOL_RESULT_ENTITY_REFS_KEY,
    merge_entity_refs,
    normalize_entity_refs,
)

FINAL_CHAIN_NAME = "LangGraph"
# Control-flow primitives that publish a canonical event of their own and therefore must not
# also surface a tool_call/tool_result frame: request_approval → approval_request,
# ask_user → session_question_asked (the question/answer bodies never enter the session stream).
SUPPRESSED_HUMAN_WAIT_TOOLS = frozenset({"request_approval", "ask_user"})


def render_sse(event: str, data: dict[str, Any]) -> str:
    return f"event: {event}\ndata: {json.dumps(data, ensure_ascii=False)}\n\n"


class LangGraphEventAdapter(EventAdapter):
    """Translates LangGraph `astream_events` payloads into `AgentEvent`."""

    def __init__(self, local_tool_names: set[str] | None = None) -> None:
        self._streamed_runs: set[str] = set()
        # PLAN-0326 决策 #9：通道事实判别——工具事件带 origin，CP 中继按通道归属
        # 记账（Agent 侧事实 vs 网关派发事实）。非本地工具名一律视为 mcp 路由。
        self._local_tool_names = {n for n in (local_tool_names or set()) if n}

    def _origin(self, tool_name: str) -> str:
        return "local" if tool_name in self._local_tool_names else "mcp"

    def translate(self, raw_event: dict[str, Any]) -> AgentEvent | list[AgentEvent] | None:
        event_type = raw_event.get("event", "")
        name = raw_event.get("name", "")
        data = raw_event.get("data", {})
        run_id = raw_event.get("run_id", "")

        if event_type == "on_chat_model_stream":
            chunk = data.get("chunk")
            if chunk is None:
                return None
            if hasattr(chunk, "content") and chunk.content:
                event_data: dict[str, Any] = {
                    "content": chunk.content,
                    "type": "token",
                    "run_id": run_id,
                }
                if hasattr(chunk, "response_metadata") and chunk.response_metadata:
                    reasoning = chunk.response_metadata.get("reasoning_content")
                    if reasoning:
                        event_data["hint"] = "reasoning"
                if run_id:
                    self._streamed_runs.add(run_id)
                return AgentEvent(type=event_key.TOKEN.key, data=event_data)

        if event_type == "on_chat_model_end":
            streamed = bool(run_id and run_id in self._streamed_runs)
            if run_id:
                self._streamed_runs.discard(run_id)
            output = data.get("output")
            events: list[AgentEvent] = []
            if isinstance(output, BaseMessage) and getattr(output, "usage_metadata", None):
                # PLAN-294 decisions #13/#14: provider-reported counts are the
                # calibration ground truth ("real" source). Emitted on every
                # model end so multi-turn tool loops aggregate; the runner's
                # RunUsage sums the deltas.
                meta = getattr(output, "usage_metadata", None) or {}
                usage_data: dict[str, object] = {
                    "inputTokens": meta.get("input_tokens", 0),
                    "outputTokens": meta.get("output_tokens", 0),
                    "totalTokens": meta.get("total_tokens", 0),
                    "source": "real",
                }
                # task-101 (B): the cached-prefix counter rides along PER CALL so
                # run-level accounting stays recomputable. LangChain surfaces it
                # under input_token_details.cache_read; when the provider does not
                # report it the key stays absent (absent -> fail-open full charge),
                # never replaced by 0, which would silently mean "cache is free".
                details = meta.get("input_token_details")
                if isinstance(details, dict):
                    cache_read = details.get("cache_read")
                    if isinstance(cache_read, int):
                        usage_data["cacheReadInputTokens"] = cache_read
                events.append(AgentEvent(type=event_key.LLM_USAGE.key, data=usage_data))
            if streamed:
                return events or None
            if isinstance(output, BaseMessage):
                content = output.content or ""
                if content:
                    events.append(
                        AgentEvent(
                            type=event_key.TOKEN.key,
                            data={"content": content, "type": "token", "run_id": run_id},
                        )
                    )
            return events or None

        if event_type == "on_chain_end" and name == FINAL_CHAIN_NAME:
            return AgentEvent(
                type=event_key.DONE.key,
                data={"type": event_key.DONE.key, "run_id": run_id},
            )

        if event_type == "on_tool_start":
            if name in SUPPRESSED_HUMAN_WAIT_TOOLS:
                # The matching tool publishes a canonical human-wait event before it blocks;
                # do not emit a second legacy tool_call frame here.
                return None
            tool_input = data.get("input", "")
            # PLAN-0407 T2.10: LangChain's callback run_id is shared with
            # LCToolAdapter.run_manager and is the CP MCP tool-call correlation key.
            tool_call_id = run_id or data.get("tool_call_id")
            return AgentEvent(
                type=event_key.TOOL_CALL.key,
                data={
                    "tool": name,
                    "arguments": tool_input if isinstance(tool_input, dict) else {},
                    "type": event_key.TOOL_CALL.key,
                    "run_id": run_id,
                    "toolCallId": tool_call_id,
                    "origin": self._origin(name),
                },
            )

        if event_type == "on_tool_end":
            if name in SUPPRESSED_HUMAN_WAIT_TOOLS:
                # PLAN-0326：审批原语的 tool_result 由审批项承载（spec §0.6/§1.2
                # 排除清单），抑制孤儿事件，避免 CP 中继 unmatched 噪声。PLAN-0660 M5-C
                # 的 ask_user 同口径：问题/回答正文不得进入会话事件流。
                return None
            tool_output = data.get("output")
            # PLAN-0649 M1 (spec §1): the tool adapter publishes the authoritative
            # status/refusal code on the ToolMessage metadata. Re-validate it here
            # (fail-closed) and publish it verbatim, so a withheld result no longer
            # implies "completed".
            tool_metadata: dict[str, Any] = {}
            entity_refs: list[dict[str, str]] = []
            if isinstance(tool_output, ToolMessage):
                # Provider ToolMessage IDs only pair LangGraph messages; CP
                # MCP headers use the callback lifecycle run ID.
                tool_call_id = run_id or tool_output.tool_call_id
                raw_metadata = getattr(tool_output, "additional_kwargs", None)
                if isinstance(raw_metadata, dict):
                    status = normalize_tool_result_status(raw_metadata.get(TOOL_RESULT_STATUS_KEY))
                    refusal_code = normalize_tool_refusal_code(
                        raw_metadata.get(TOOL_RESULT_REFUSAL_CODE_KEY)
                    )
                    if status is not None:
                        tool_metadata["status"] = status
                    if refusal_code is not None:
                        tool_metadata["refusalCode"] = refusal_code
                    entity_refs = normalize_entity_refs(
                        raw_metadata.get(TOOL_RESULT_ENTITY_REFS_KEY),
                        tool_name=name,
                    )
                    body = tool_output.content
                else:
                    body = tool_output.content
            else:
                tool_call_id = run_id
                body = tool_output

            # task-988: the model-wire payload is wrapped in the untrusted-data
            # envelope (and may carry a model-only tail). Neither belongs on the
            # presentation surface, so present the envelope body when there is one.
            unwrapped = unwrap_checkpoint_safe_tool_output(body)
            if unwrapped is not None:
                body = unwrapped
            entity_refs = merge_entity_refs(
                entity_refs,
                []
                if name == ACQUIRE_CREDENTIAL_TOOL_NAME
                else normalize_entity_refs(body, tool_name=name),
            )

            # task-988: the public presentation surface carries a bounded, redacted
            # preview. The raw value never rides the SSE frame, and credentials keep
            # their fixed placeholder (their value lives only in the Run's memory).
            presentation: dict[str, Any] = {}
            if name == ACQUIRE_CREDENTIAL_TOOL_NAME:
                formatted = CREDENTIAL_DELIVERED_PLACEHOLDER
            else:
                projected = project_tool_result_for_presentation(body)
                formatted = projected["preview"]
                if projected["truncated"]:
                    presentation["resultTruncated"] = True
                    presentation["resultBytes"] = projected["sizeBytes"]
            tool_event_data: dict[str, Any] = {
                "tool": name,
                "result": formatted,
                "type": "tool_result",
                "run_id": run_id,
                "toolCallId": tool_call_id,
                "origin": self._origin(name),
                **tool_metadata,
                **presentation,
            }
            if entity_refs:
                tool_event_data[TOOL_RESULT_ENTITY_REFS_KEY] = entity_refs
            return AgentEvent(type=event_key.TOOL_RESULT.key, data=tool_event_data)

        if event_type == "on_llm_error":
            error = data.get("error", str(data))
            return AgentEvent(
                type=event_key.ERROR.key,
                data={"error": str(error), "type": event_key.ERROR.key, "run_id": run_id},
            )

        return None


async def translate_events(
    raw_stream: AsyncIterator[dict[str, Any]],
) -> AsyncIterator[str]:
    adapter = LangGraphEventAdapter()
    async for raw_event in raw_stream:
        translated = adapter.translate(raw_event)
        if translated is None:
            continue
        events = [translated] if isinstance(translated, AgentEvent) else translated
        for event in events:
            yield render_sse(event.type, event.data)
