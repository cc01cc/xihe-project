"""Native-record carriers, body-budget estimates, provider usage and sampling overrides."""

import json

import pytest
from _api_request_runtime_fixtures import TYPES, VALUES, body, grant, recorder, response
from cp_sender import CpChatModel as ApiChatModel
from langchain_core.messages import HumanMessage, ToolMessage

from xihe_agent.llm.api_request import ApiRequestError, chat_type, strict_json


@pytest.mark.parametrize("type_id", TYPES)
@pytest.mark.parametrize("carrier_limit", [80000, 1])
async def test_real_runner_tool_loop_single_execution_and_native_suffix(type_id, carrier_limit):
    from unittest.mock import AsyncMock

    from xihe_agent.adapters.api_chat_model import native_tools
    from xihe_agent.agent_runner import LangGraphRunner
    from xihe_agent.interfaces.agent_runner import RunnerConfig
    from xihe_agent.interfaces.context import AgentContext
    from xihe_agent.interfaces.message import TextMessage
    from xihe_agent.interfaces.tool import ToolSpec

    class ReadTool:
        spec = ToolSpec("read_file", "read fixture", {"type": "object", "properties": {}})
        calls = 0

        async def execute(self, input, context):
            self.calls += 1
            return {"content": "tool-result"}

    tool = ReadTool()
    async with recorder(lambda index: response(type_id, index == 1)) as (base, captures):
        model = ApiChatModel(
            api_type=chat_type(type_id, 1),
            grant=grant(type_id, base),
            body_source=json.dumps(body(type_id, False)),
            values={**VALUES, "tools": native_tools([tool], chat_type(type_id, 1))},
            request_id="request-fixture",
            timeout=3,
        )
        context = AgentContext.empty("session-fixture")
        context.metadata.update(runId="run-fixture")
        store = type("Store", (), {"append": AsyncMock()})()
        runner = LangGraphRunner(model_factory=lambda name: model, event_store=store)
        events = [
            event
            async for event in runner.stream(
                [TextMessage("human", VALUES["user_input"])],
                RunnerConfig(
                    model="fixture",
                    system_prompt="",
                    tools=[tool],
                    context=context,
                    template_context=True,
                    admitted_prompt=VALUES["user_input"],
                    prune_window_chars=carrier_limit,
                ),
            )
        ]
        if carrier_limit == 1:
            assert [event.data["code"] for event in events if event.type == "error"] == ["CONTEXT_BUILD_FAILED"]
            assert not [call for call in store.append.await_args_list if call.args[0].type == "assistant.responded"]
            return
        assert not [event for event in events if event.type == "error"]
        assert tool.calls == 1
        assert len(captures) == 2
        key = "input" if type_id == TYPES[2] else "messages"
        assert captures[1][2][key][0] == captures[0][2][key][0]
        assert len([event for event in events if event.type == "tool_call"]) == 1
        tool_results = [event for event in events if event.type == "tool_result"]
        assert len(tool_results) == 1
        # presentation 面拿到有界投影正文（不是信封、不是占位符）。
        assert tool_results[0].data["result"] == "tool-result"
        assert "untrusted-tool-output" not in tool_results[0].data["result"]
        from xihe_agent.interfaces.tool import UNSAFE_DURABLE_TOOL_RESULT_PLACEHOLDER

        # The active graph turn still gives the real volatile result to the provider.
        assert "tool-result" in json.dumps(captures[1][2][key])
        responded = [
            call.args[0] for call in store.append.await_args_list if call.args[0].type == "assistant.responded"
        ]
        assert len(responded) == 1
        carrier = responded[0].payload["message"]
        assert carrier["apiTypeId"] == type_id
        assert carrier["apiTypeVersion"] == 1
        carrier_json = json.dumps(carrier["nativeRecords"])
        assert "tool-result" not in carrier_json
        assert UNSAFE_DURABLE_TOOL_RESULT_PLACEHOLDER in carrier_json
        from xihe_agent.adapters.api_chat_model import native_history
        from xihe_agent.interfaces.context import message_from_dict

        history = native_history([TextMessage("human", "first"), message_from_dict(carrier)], chat_type(type_id, 1))
        assert history[1:] == carrier["nativeRecords"]
        next_model = ApiChatModel(
            api_type=chat_type(type_id, 1),
            grant=grant(type_id, base),
            body_source=json.dumps(body(type_id, False)),
            values={**VALUES, "conversation_history": history},
            request_id="next-run",
            timeout=3,
        )
        await next_model.ainvoke([HumanMessage(content="next")])
        assert captures[-1][2][key][:-1] == history
        assert (
            native_history(
                AgentContext.from_snapshot({"aggregate_id": "session", "messages": [carrier]}).messages,
                chat_type(type_id, 1),
            )
            == carrier["nativeRecords"]
        )
        assert captures[1][2][key][1:-1] == (
            response(type_id, True)["output"]
            if type_id == TYPES[2]
            else [{"role": "assistant", "content": response(type_id, True)["content"]}]
            if type_id == TYPES[1]
            else [response(type_id, True)["choices"][0]["message"]]
        )


@pytest.mark.parametrize("type_id", TYPES)
def test_durable_native_bounds_type_mismatch_and_oversize(type_id):
    from xihe_agent.adapters.api_chat_model import durable_native_carrier, native_history
    from xihe_agent.interfaces.context import compact_json, message_from_dict
    from xihe_agent.llm.api_sender import parse_response

    model = ApiChatModel(
        api_type=chat_type(type_id, 1),
        grant=grant(type_id, "http://fixture.invalid/v1"),
        body_source=json.dumps(body(type_id, False)),
        values=VALUES,
        request_id="fixture",
        timeout=3,
    )
    model._native_turns = parse_response(response(type_id, True), model.api_type).records
    record = model._native_turns[-1]
    huge = {"text": "x" * 9000}
    if type_id == TYPES[0]:
        record["tool_calls"][0]["function"]["arguments"] = compact_json(huge)
    elif type_id == TYPES[1]:
        record["content"][-1]["input"] = huge
    else:
        record["arguments"] = compact_json(huge)
    carrier = durable_native_carrier(model, 80000)
    if type_id == TYPES[0]:
        bounded = strict_json(carrier["nativeRecords"][-1]["tool_calls"][0]["function"]["arguments"])
    elif type_id == TYPES[1]:
        bounded = carrier["nativeRecords"][-1]["content"][-1]["input"]
        assert carrier["nativeRecords"][0]["content"][0] == model.native_records[0]["content"][0]
    else:
        bounded = strict_json(carrier["nativeRecords"][-1]["arguments"])
    assert bounded["__xihe_truncated__"] is True
    assert len(compact_json(bounded)) <= 4096
    message = message_from_dict({"role": "ai", "content": "final", **carrier})
    with pytest.raises(ApiRequestError, match="API_TYPE_TEMPLATE_MISMATCH"):
        native_history([message], chat_type(TYPES[(TYPES.index(type_id) + 1) % 3], 1))
    with pytest.raises(ApiRequestError, match="CONTEXT_BUILD_FAILED"):
        durable_native_carrier(model, 1)


@pytest.mark.parametrize("type_id", TYPES)
def test_durable_native_carrier_masks_acquire_credential_output(type_id):
    """The durable replay carrier must never carry the
    delivered credential value -- acquire_credential outputs keep their dedicated
    placeholder and all other tool outputs are withheld across API-type families."""
    from xihe_agent.adapters.api_chat_model import durable_native_carrier
    from xihe_agent.interfaces.tool import CREDENTIAL_DELIVERED_PLACEHOLDER, UNSAFE_DURABLE_TOOL_RESULT_PLACEHOLDER

    secret = "e2e-acquire-secret-1791901753580-ab12cd34"
    acquire_call = {
        "type": "function",
        "id": "a1",
        "function": {"name": "acquire_credential", "arguments": '{"credentialId":"x"}'},
    }
    read_call = {"type": "function", "id": "b1", "function": {"name": "read_file", "arguments": "{}"}}
    if type_id == TYPES[0]:
        records = [
            {"role": "assistant", "content": None, "tool_calls": [acquire_call, read_call]},
            {"role": "tool", "tool_call_id": "a1", "content": secret},
            {"role": "tool", "tool_call_id": "b1", "content": "plain-tool-output"},
        ]
    elif type_id == TYPES[1]:
        records = [
            {
                "role": "assistant",
                "content": [
                    {"type": "tool_use", "id": "a1", "name": "acquire_credential", "input": {}},
                    {"type": "tool_use", "id": "b1", "name": "read_file", "input": {}},
                ],
            },
            {
                "role": "user",
                "content": [
                    {"type": "tool_result", "tool_use_id": "a1", "content": secret},
                    {"type": "tool_result", "tool_use_id": "b1", "content": "plain-tool-output"},
                ],
            },
        ]
    else:
        records = [
            {"type": "function_call", "call_id": "a1", "name": "acquire_credential", "arguments": "{}"},
            {"type": "function_call", "call_id": "b1", "name": "read_file", "arguments": "{}"},
            {"type": "function_call_output", "call_id": "a1", "output": secret},
            {"type": "function_call_output", "call_id": "b1", "output": "plain-tool-output"},
        ]

    model = ApiChatModel(
        api_type=chat_type(type_id, 1),
        grant=grant(type_id, "http://fixture.invalid/v1"),
        body_source=json.dumps(body(type_id, False)),
        values=VALUES,
        request_id="fixture",
        timeout=3,
    )
    model._native_turns = records
    carrier = durable_native_carrier(model, 80000)
    serialized = json.dumps(carrier["nativeRecords"])
    assert secret not in serialized
    assert CREDENTIAL_DELIVERED_PLACEHOLDER in serialized
    assert "plain-tool-output" not in serialized
    assert UNSAFE_DURABLE_TOOL_RESULT_PLACEHOLDER in serialized


def test_native_replay_fork_prune_compaction_atomic():
    import hashlib
    from datetime import UTC, datetime

    from xihe_agent.agent_runner.langgraph_runner import prune_history_tool_results
    from xihe_agent.interfaces.context import AgentContext
    from xihe_agent.interfaces.event import Event
    from xihe_agent.interfaces.message import TextMessage

    records = [
        {"role": "assistant", "content": "final"},
        {"role": "tool", "tool_call_id": "native", "content": "secret-tool"},
    ]
    carrier = {"role": "ai", "content": "final", "apiTypeId": TYPES[0], "apiTypeVersion": 1, "nativeRecords": records}
    context = AgentContext.empty("session")

    def event(kind, payload, run="run-one"):
        return Event("session", context.latest_sequence + 1, kind, payload, datetime.now(UTC), correlation_id=run)

    context.apply_event(event("prompt.admitted", {"message": {"role": "human", "content": "first"}}))
    context.apply_event(event("tool.called", {"call_id": "callback", "tool_name": "read"}))
    context.apply_event(event("tool.result", {"call_id": "callback", "result": "secret-tool"}))
    context.apply_event(event("assistant.responded", {"message": carrier}))
    assert [message.role for message in context.messages] == ["human", "ai"]
    snapshot = context.to_snapshot()
    context.apply_event(
        event("context.prune", {"tombstones": [{"content_hash": hashlib.sha256(b"secret-tool").hexdigest()}]})
    )
    assert [message.role for message in context.messages] == ["human"]
    forked = AgentContext.empty("child")
    forked.apply_event(
        event("session.forked", {"summary_seed": {"messages": snapshot["messages"], "contextEpoch": "child"}})
    )
    assert forked.to_snapshot()["messages"] == snapshot["messages"]
    forked.apply_event(event("context.prune", {"tombstones": [{"content_hash": hashlib.sha256(b"final").hexdigest()}]}))
    assert [message.role for message in forked.messages] == ["human"]
    restored = AgentContext.from_snapshot(snapshot)
    restored.messages.extend(TextMessage("human", str(index)) for index in range(12))
    pruned = prune_history_tool_results(restored.messages, prune_window_chars=1)
    assert not any(getattr(message, "native_records", None) is not None for message in pruned.messages)
    assert pruned.tombstones[0].content_hash == hashlib.sha256(b"final").hexdigest()
    restored.apply_event(event("compaction.applied", {"summary": "compact", "summaryHash": "hash"}))
    assert not any(getattr(message, "native_records", None) is not None for message in restored.messages)


@pytest.mark.parametrize(
    "carrier", [{"apiTypeId": TYPES[0]}, {"apiTypeId": TYPES[0], "apiTypeVersion": True, "nativeRecords": []}]
)
def test_native_carrier_partial_fields_rejected(carrier):
    from xihe_agent.interfaces.context import message_from_dict

    with pytest.raises(ValueError, match="native history"):
        message_from_dict({"role": "ai", "content": "final", **carrier})


# --- native-body budget estimate + provider usage truth ---


def _tool(type_id):
    tool = {"type": "function", "function": {"name": "read_file", "parameters": {"type": "object"}}}
    if type_id == TYPES[1]:
        tool = {"name": "read_file", "input_schema": {"type": "object"}}
    if type_id == TYPES[2]:
        tool = {"type": "function", "name": "read_file", "parameters": {"type": "object"}, "strict": False}
    return tool


def test_native_body_estimate_covers_more_than_the_prompt():
    from xihe_agent.app_state import _estimate_native_body_tokens

    prompt_only = {"model": "m", "messages": [{"role": "user", "content": "hello"}]}
    full = {
        **prompt_only,
        "tools": [
            {
                "type": "function",
                "function": {"name": "read_file", "description": "x" * 400, "parameters": {"type": "object"}},
            }
        ],
    }
    assert _estimate_native_body_tokens(prompt_only) > 0
    assert _estimate_native_body_tokens(full) > _estimate_native_body_tokens(prompt_only)


@pytest.mark.parametrize("type_id", TYPES)
async def test_estimate_is_taken_per_dispatched_step_and_aggregated(type_id):
    from xihe_agent.app_state import _estimate_native_body_tokens

    async with recorder(response(type_id, True)) as (base, captures):
        model = ApiChatModel(
            api_type=chat_type(type_id, 1),
            grant=grant(type_id, base),
            body_source=json.dumps(body(type_id, False)),
            values={**VALUES, "tools": [_tool(type_id)]},
            request_id="request-1",
            timeout=3,
            token_estimator=_estimate_native_body_tokens,
        )
        first = await model.ainvoke([HumanMessage(content=VALUES["user_input"])])
        await model.ainvoke(
            [HumanMessage(content=VALUES["user_input"]), first, ToolMessage(content="tool-result", tool_call_id="c1")]
        )

    assert model.estimated_step_count == 2
    # Each step's estimate is the body that actually went on the wire.
    step_estimates = [_estimate_native_body_tokens(captured[2]) for captured in captures]
    assert model.estimated_input_tokens == sum(step_estimates)
    assert model.estimated_input_tokens > 0


@pytest.mark.parametrize("type_id", TYPES)
async def test_provider_usage_truth_keeps_absent_counters_unknown(type_id):
    async with recorder(response(type_id, True)) as (base, _captures):
        model = ApiChatModel(
            api_type=chat_type(type_id, 1),
            grant=grant(type_id, base),
            body_source=json.dumps(body(type_id, False)),
            values={**VALUES, "tools": [_tool(type_id)]},
            request_id="request-1",
            timeout=3,
        )
        await model.ainvoke([HumanMessage(content=VALUES["user_input"])])

    assert model.provider_reported == {"input_tokens", "output_tokens"}
    # No provider reported a cache counter, so it is unknown - not a zero.
    assert model.provider_unknown == {"cache_read_input_tokens"}
    assert model.provider_usage_totals == {"input_tokens": 3, "output_tokens": 2}


async def test_absent_provider_usage_is_all_unknown_not_zero():
    payload = dict(response(TYPES[0], False))
    payload.pop("usage")
    async with recorder(payload) as (base, _captures):
        model = ApiChatModel(
            api_type=chat_type(TYPES[0], 1),
            grant=grant(TYPES[0], base),
            body_source=json.dumps(body(TYPES[0], False)),
            values=VALUES,
            request_id="request-1",
            timeout=3,
        )
        await model.ainvoke([HumanMessage(content="hello")])

    assert model.provider_reported == set()
    assert model.provider_usage_totals == {}
    assert model.provider_unknown == {"input_tokens", "output_tokens", "cache_read_input_tokens"}


async def test_usage_wire_separates_estimate_from_provider_counters():
    from xihe_agent.api.chat import _apply_provider_usage

    payload = dict(response(TYPES[1], False))
    payload["usage"] = {"input_tokens": 7, "output_tokens": 4, "cache_read_input_tokens": 5}
    async with recorder(payload) as (base, _captures):
        model = ApiChatModel(
            api_type=chat_type(TYPES[1], 1),
            grant=grant(TYPES[1], base),
            body_source=json.dumps(body(TYPES[1], False)),
            values=VALUES,
            request_id="request-1",
            timeout=3,
            token_estimator=lambda _body: 1234,
        )
        await model.ainvoke([HumanMessage(content="hello")])
    assert model.estimated_input_tokens == 1234

    usage = {
        "inputTokens": 0,
        "outputTokens": 0,
        "totalTokens": 0,
        "source": "real",
        "estimatedInputTokens": 1234,
    }
    _apply_provider_usage(usage, model)
    assert usage["estimatedInputTokens"] == 1234
    assert usage["inputTokens"] == 7
    assert usage["outputTokens"] == 4
    assert usage["totalTokens"] == 11
    assert usage["cacheReadInputTokens"] == 5
    assert usage["source"] == "real"
    assert "providerUnknownFields" not in usage

    # A counter the provider never returned must be dropped, not published as 0.
    payload = dict(response(TYPES[0], False))
    payload.pop("usage")
    unreported = {
        "inputTokens": 0,
        "outputTokens": 0,
        "totalTokens": 0,
        "source": "real",
        "estimatedInputTokens": 9,
    }
    async with recorder(payload) as (base, _captures):
        empty_model = ApiChatModel(
            api_type=chat_type(TYPES[0], 1),
            grant=grant(TYPES[0], base),
            body_source=json.dumps(body(TYPES[0], False)),
            values=VALUES,
            request_id="request-1",
            timeout=3,
            token_estimator=lambda _body: 9,
        )
        await empty_model.ainvoke([HumanMessage(content="hello")])
    _apply_provider_usage(unreported, empty_model)
    assert "inputTokens" not in unreported
    assert "outputTokens" not in unreported
    assert "totalTokens" not in unreported
    assert unreported["providerUnknownFields"] == ["cache_read_input_tokens", "input_tokens", "output_tokens"]
    assert unreported["source"] == "estimated"
    assert unreported["estimatedInputTokens"] == 9


@pytest.mark.parametrize("type_id", TYPES)
async def test_sampling_overrides_replace_and_extend_step_body(type_id):
    """Model-level sampling overrides land on every step body."""
    async with recorder(response(type_id, False)) as (base, captures):
        model = ApiChatModel(
            api_type=chat_type(type_id, 1),
            grant=grant(type_id, base),
            body_source=json.dumps(body(type_id, False)),
            values=VALUES,
            request_id="request-1",
            timeout=3,
            sampling_overrides={"temperature": 0.2, "max_tokens": 2048},
        )
        await model.ainvoke([HumanMessage(content="hello")])
        assert len(captures) == 1
        assert captures[0][2]["temperature"] == 0.2
        # anthropic-messages templates carry a literal max_tokens=64; the
        # model-level value must win.
        assert captures[0][2]["max_tokens"] == 2048


@pytest.mark.parametrize("type_id", TYPES)
async def test_sampling_overrides_absent_keeps_template_body(type_id):
    async with recorder(response(type_id, False)) as (base, captures):
        model = ApiChatModel(
            api_type=chat_type(type_id, 1),
            grant=grant(type_id, base),
            body_source=json.dumps(body(type_id, False)),
            values=VALUES,
            request_id="request-1",
            timeout=3,
        )
        await model.ainvoke([HumanMessage(content="hello")])
        assert len(captures) == 1
        assert "temperature" not in captures[0][2]
        if type_id == TYPES[1]:
            assert captures[0][2]["max_tokens"] == 64
        else:
            assert "max_tokens" not in captures[0][2]
