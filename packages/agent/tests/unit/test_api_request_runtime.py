"""Product renderer/sender tests; real ephemeral loopback recorder, no credentials."""

import asyncio
import json

import pytest
from _api_request_runtime_fixtures import TYPES, VALUES, body, grant, recorder, response, snapshot_request, sse
from cp_sender import CpChatModel as ApiChatModel
from cp_sender import CpSender as ApiSender
from langchain_core.messages import HumanMessage, ToolMessage
from run_lease_support import make_run_lease

from xihe_agent.llm.api_request import ApiRequestError, chat_type, render_request, validate_snapshot
from xihe_agent.llm.api_sender import ApiSender as ProductionApiSender
from xihe_agent.llm.api_sender import CpDispatch

# Client timeout used against the `hold` fixture: it must stay short enough to prove
# "timeout does not retry", but long enough that the request reaches the fixture
# before the client gives up (see the comment in test_timeout_and_cancel_never_retry).
HOLD_CLIENT_TIMEOUT_S = 1.0


@pytest.mark.parametrize("type_id", TYPES)
def test_renderer_escaping_once_and_order(type_id):
    source = json.dumps(body(type_id))
    result = render_request(source, chat_type(type_id, 1), VALUES)
    key = chat_type(type_id, 1).input_field
    assert result[key] == [{"role": "user", "content": VALUES["user_input"]}]
    assert list(result) == list(body(type_id))
    assert json.loads(json.dumps(result))[key] == result[key]


def test_openai_responses_is_the_only_id_for_the_responses_shape():
    """The Responses id is the only id; no alias is resolvable."""
    primary = chat_type("openai-responses", 1)
    assert primary.shape == "responses"
    assert primary.input_field == "input"
    with pytest.raises(ApiRequestError):
        chat_type("legacy-responses-id", 1)
    rendered = render_request(json.dumps(body("openai-responses")), primary, VALUES)
    assert rendered["input"] == [{"role": "user", "content": VALUES["user_input"]}]
    assert "messages" not in rendered


def test_history_native_records_escape_and_repeat():
    history = [
        {"type": "reasoning", "id": "r1", "summary": [], "encrypted_content": "native"},
        {"type": "function_call", "call_id": "c1", "name": "read_file", "arguments": "{}"},
    ]
    source = json.dumps(
        {
            "model": "${xh.model}",
            "input": ["${xh.conversation_history}", "${xh.conversation_history}"],
            "instructions": "$${xh.user_input}|$$${xh.model}|${other.name}|${xhost.name}",
        }
    )
    result = render_request(source, chat_type("openai-responses", 1), {**VALUES, "conversation_history": history})
    assert result["input"] == history + history
    assert result["instructions"] == "${xh.user_input}|$${xh.model}|${other.name}|${xhost.name}"
    assert history[0]["id"] == "r1"


@pytest.mark.parametrize(
    "source,code",
    [
        ('{"a":1,"a":2}', "DUPLICATE_JSON_KEY"),
        ('{"a":{"x":1,"\\u0078":2}}', "DUPLICATE_JSON_KEY"),
        ('{"${xh.user_input}":1}', "VARIABLE_IN_OBJECT_KEY"),
        ('{"a":"${xh.user_input"}', "MALFORMED_XH_TOKEN"),
        ('{"a":"${xh.${xh.model}}"}', "MALFORMED_XH_TOKEN"),
        ('{"a":"${xh.unknown}"}', "UNKNOWN_VARIABLE"),
        ('{"a":"${xh.tools}"}', "WRONG_VARIABLE_LOCATION"),
        ('{"a":["${xh.conversation_history}"]}', "WRONG_VARIABLE_LOCATION"),
        ('{"messages":[["${xh.conversation_history}"]]}', "WRONG_VARIABLE_LOCATION"),
        ('{"messages":["prefix ${xh.conversation_history}"]}', "WRONG_VARIABLE_LOCATION"),
        ('{"model":"literal"}', "RUNTIME_FIELD_CONFLICT"),
        ('{"tools":[]}', "RUNTIME_FIELD_CONFLICT"),
        ('{"headers":{}}', "RUNTIME_FIELD_CONFLICT"),
        ('{"apiKey":"fixture"}', "RUNTIME_FIELD_CONFLICT"),
        ('{"a":"${xh.model}"}', "WRONG_VARIABLE_LOCATION"),
        ('{"a":NaN}', "INVALID_JSON"),
    ],
)
def test_renderer_rejects_without_sending(source, code):
    with pytest.raises(ApiRequestError, match=code):
        render_request(source, chat_type(TYPES[0], 1), VALUES)


def test_missing_and_wrong_type():
    for values, code in [({}, "MISSING_VARIABLE"), ({"model": []}, "WRONG_VARIABLE_TYPE")]:
        with pytest.raises(ApiRequestError, match=code):
            render_request(json.dumps(body(TYPES[0])), chat_type(TYPES[0], 1), values)


@pytest.mark.parametrize("type_id", TYPES)
@pytest.mark.parametrize("stream", [False, True])
async def test_real_recording_sender_native_response(type_id, stream):
    async with recorder(sse(type_id) if stream else response(type_id, True), stream=stream) as (base, captures):
        sender = ApiSender(chat_type(type_id, 1), grant(type_id, base), "request-1", 3)
        rendered = render_request(json.dumps(body(type_id, stream)), sender.api_type, VALUES)
        parts = [part async for part in sender.stream(rendered)]
        final = parts[-1][2]
        assert final.calls == [{"id": "c1", "name": "read_file", "args": {}, "type": "tool_call"}]
        assert final.text == "answer"
        assert len(captures) == 1
        assert captures[0][0] == f"POST /v1{sender.api_type.path} HTTP/1.1"
        assert captures[0][1]["x-request-id"] == "request-1"
        assert captures[0][2] == rendered
        assert captures[0][1]["x-xh-run-lease"].startswith("xhlease.v1.")
        assert "authorization" not in captures[0][1]
        assert "x-api-key" not in captures[0][1]
        assert "api-key" not in captures[0][1]
        if type_id == TYPES[1]:
            assert final.records[0]["content"][0]["signature"] == "signature"
        if type_id == TYPES[2]:
            assert final.records[0]["encrypted_content"] == "preserve"


@pytest.mark.asyncio
async def test_sender_without_cp_dispatch_fails_closed():
    sender = ProductionApiSender(
        chat_type(TYPES[0], 1),
        grant(TYPES[0], "https://provider.invalid/v1"),
        "request-no-dispatch",
        1,
    )

    with pytest.raises(ApiRequestError, match="CP_DISPATCH_REQUIRED"):
        _ = [
            part
            async for part in sender.stream(
                render_request(json.dumps(body(TYPES[0], False)), sender.api_type, VALUES)
            )
        ]


async def test_openai_stream_explicit_null_tool_calls_tolerated():
    """openai-compat providers send `"tool_calls": null` in call-free chunks."""
    payload = (
        'data: {"choices":[{"index":0,"delta":{"role":"assistant","content":"","tool_calls":null}}]}\n\n'
        'data: {"choices":[{"index":0,"delta":{"content":"answer","tool_calls":['
        '{"index":0,"id":"c1","function":{"name":"read_file","arguments":"{}"}}'
        ']},"finish_reason":"tool_calls"}]}\n\n'
        "data: [DONE]\n\n"
    )
    async with recorder(payload, stream=True) as (base, _captures):
        sender = ApiSender(chat_type(TYPES[0], 1), grant(TYPES[0], base), "request-1", 3)
        parts = [
            part
            async for part in sender.stream(
                render_request(json.dumps(body(TYPES[0], True)), sender.api_type, VALUES)
            )
        ]
        final = parts[-1][2]
        assert final.text == "answer"
        assert final.calls == [{"id": "c1", "name": "read_file", "args": {}, "type": "tool_call"}]


async def test_openai_stream_null_role_and_content_keepalive_tolerated():
    """openai-compat keep-alive chunks carry `"role": null, "content": null`."""
    payload = (
        'data: {"choices":[{"index":0,"delta":{"content":null,"role":null}}]}\n\n'
        'data: {"choices":[{"index":0,"delta":{"role":"assistant","content":"answer"},'
        '"finish_reason":"stop"}]}\n\n'
        "data: [DONE]\n\n"
    )
    async with recorder(payload, stream=True) as (base, _captures):
        sender = ApiSender(chat_type(TYPES[0], 1), grant(TYPES[0], base), "request-1", 3)
        parts = [
            part
            async for part in sender.stream(
                render_request(json.dumps(body(TYPES[0], True)), sender.api_type, VALUES)
            )
        ]
        final = parts[-1][2]
        assert final.text == "answer"
        assert final.calls == []


async def test_openai_stream_reasoning_content_is_emitted_as_reasoning():
    """OpenAI-compatible reasoning models (DeepSeek-R1, QwQ,
    MiMo, GLM-think, ...) deliver the thinking chain in `reasoning_content`; that
    field is the only reasoning carrier outside the Anthropic route, so without it
    the thinking block would be lost.
    """
    payload = (
        'data: {"choices":[{"index":0,"delta":{"role":"assistant","reasoning_content":"think"}}]}\n\n'
        'data: {"choices":[{"index":0,"delta":{"reasoning_content":null}}]}\n\n'
        'data: {"choices":[{"index":0,"delta":{"content":"answer"},'
        '"finish_reason":"stop"}]}\n\n'
        "data: [DONE]\n\n"
    )
    async with recorder(payload, stream=True) as (base, _captures):
        sender = ApiSender(chat_type(TYPES[0], 1), grant(TYPES[0], base), "request-1", 3)
        parts = [
            part
            async for part in sender.stream(
                render_request(json.dumps(body(TYPES[0], True)), sender.api_type, VALUES)
            )
        ]
        assert [text for text, _reasoning, _final in parts if text] == ["answer"]
        assert [reasoning for _text, reasoning, _final in parts if reasoning] == ["think"]


async def test_openai_stream_non_string_reasoning_content_is_rejected():
    """`reasoning_content` is optional but, when present, a
    non-string shape is a provider contract break — never silently dropped."""
    payload = (
        'data: {"choices":[{"index":0,"delta":{"role":"assistant","reasoning_content":7}}]}\n\n'
    )
    async with recorder(payload, stream=True) as (base, _captures):
        sender = ApiSender(chat_type(TYPES[0], 1), grant(TYPES[0], base), "request-1", 3)
        # ApiSender maps LLM_PROVIDER_INVALID_RESPONSE onto the public
        # AGENT_STREAM_FAILED code; assert the mapped code, not the wire-internal one.
        with pytest.raises(ApiRequestError, match="AGENT_STREAM_FAILED"):
            [
                part
                async for part in sender.stream(
                    render_request(json.dumps(body(TYPES[0], True)), sender.api_type, VALUES)
                )
            ]


async def test_openai_stream_null_function_fragment_fields_tolerated():
    """Continuation tool-call fragments may repeat `"name": null` and split arguments."""
    payload = (
        'data: {"choices":[{"index":0,"delta":{"role":"assistant","content":null,"tool_calls":['
        '{"index":0,"id":"c1","type":"function","function":{"name":"write_file","arguments":""}}'
        ']}}]}\n\n'
        'data: {"choices":[{"index":0,"delta":{"tool_calls":['
        '{"index":0,"function":{"name":null,"arguments":"{\\"content\\": "}}'
        ']}}]}\n\n'
        'data: {"choices":[{"index":0,"delta":{"tool_calls":['
        '{"index":0,"function":{"name":null,"arguments":"\\"hi\\"}"}}'
        ']},"finish_reason":"tool_calls"}]}\n\n'
        "data: [DONE]\n\n"
    )
    async with recorder(payload, stream=True) as (base, _captures):
        sender = ApiSender(chat_type(TYPES[0], 1), grant(TYPES[0], base), "request-1", 3)
        parts = [
            part
            async for part in sender.stream(
                render_request(json.dumps(body(TYPES[0], True)), sender.api_type, VALUES)
            )
        ]
        final = parts[-1][2]
        assert final.calls == [
            {"id": "c1", "name": "write_file", "args": {"content": "hi"}, "type": "tool_call"}
        ]


async def test_openai_stream_usage_only_chunk_without_choices_tolerated():
    """A final usage chunk may omit `choices` entirely."""
    payload = (
        'data: {"choices":[{"index":0,"delta":{"role":"assistant","content":"answer"},'
        '"finish_reason":"stop"}]}\n\n'
        'data: {"usage":{"prompt_tokens":3,"completion_tokens":2}}\n\n'
        "data: [DONE]\n\n"
    )
    async with recorder(payload, stream=True) as (base, _captures):
        sender = ApiSender(chat_type(TYPES[0], 1), grant(TYPES[0], base), "request-1", 3)
        parts = [
            part
            async for part in sender.stream(
                render_request(json.dumps(body(TYPES[0], True)), sender.api_type, VALUES)
            )
        ]
        final = parts[-1][2]
        assert final.text == "answer"
        assert final.usage == {"input_tokens": 3, "output_tokens": 2, "total_tokens": 5}


async def test_openai_response_explicit_null_tool_calls_tolerated():
    """Non-stream messages may carry `"tool_calls": null` instead of omitting it."""
    payload = response(TYPES[0], tool=False)
    payload["choices"][0]["message"]["tool_calls"] = None
    async with recorder(payload, stream=False) as (base, _captures):
        sender = ApiSender(chat_type(TYPES[0], 1), grant(TYPES[0], base), "request-1", 3)
        parts = [
            part
            async for part in sender.stream(
                render_request(json.dumps(body(TYPES[0], False)), sender.api_type, VALUES)
            )
        ]
        final = parts[-1][2]
        assert final.text == "answer"
        assert final.calls == []


@pytest.mark.parametrize(
    "payload,status,stream,disconnect,code",
    [
        ({"error": "must-never-log-body"}, 401, False, False, "LLM_CREDENTIALS_INVALID"),
        ({"error": "must-never-log-body"}, 500, False, False, "LLM_PROVIDER_UNREACHABLE"),
        ("{broken", 200, False, False, "AGENT_STREAM_FAILED"),
        ("data: invalid\n\n", 200, True, False, "AGENT_STREAM_FAILED"),
        ('data: {"choices":[{"delta":{"content":"partial"}}]}\n\n', 200, True, False, "AGENT_STREAM_FAILED"),
        ("", 200, True, True, "LLM_PROVIDER_UNREACHABLE"),
    ],
)
@pytest.mark.parametrize("type_id", TYPES)
async def test_single_attempt_failures(payload, status, stream, disconnect, code, type_id):
    async with recorder(payload, status=status, stream=stream, disconnect=disconnect) as (base, captures):
        sender = ApiSender(chat_type(type_id, 1), grant(type_id, base), "request-1", 3)
        with pytest.raises(ApiRequestError, match=code) as error:
            _ = [
                part
                async for part in sender.stream(
                    render_request(json.dumps(body(type_id, stream)), sender.api_type, VALUES)
                )
            ]
        assert len(captures) == 1
        assert "must-never-log-body" not in str(error.value)


# Provider-native tool_call arguments truncation. Fixtures are
# verbatim half-JSON argument strings from recorded response bodies
# (frame data lines, delta.tool_calls[].index join).
_TRUNCATED_ARGUMENTS_FIXTURES = [
    '{"path": "README.md", "rootId": ',
    '{"path": "README.md", "limit": ',
]


@pytest.mark.parametrize("fragment", _TRUNCATED_ARGUMENTS_FIXTURES)
async def test_tool_arguments_truncation_dedicated_code(fragment):
    # Half-JSON tool arguments must surface as a dedicated terminal code, never AGENT_STREAM_FAILED.
    frame = {"choices": [{"index": 0, "delta": {"tool_calls": [
        {"index": 0, "id": "c1", "type": "function",
         "function": {"name": "read_file", "arguments": fragment}}]},
        "finish_reason": "tool_calls"}]}
    payload = "data: " + json.dumps(frame) + "\n\ndata: [DONE]\n\n"
    async with recorder(payload, stream=True) as (base, _captures):
        sender = ApiSender(chat_type(TYPES[0], 1), grant(TYPES[0], base), "request-1", 3)
        with pytest.raises(ApiRequestError) as error:
            _ = [
                part
                async for part in sender.stream(
                    render_request(json.dumps(body(TYPES[0], True)), sender.api_type, VALUES)
                )
            ]
    assert error.value.code == "LLM_TOOL_ARGUMENTS_TRUNCATED"
    assert error.value.terminal_code == "LLM_TOOL_ARGUMENTS_TRUNCATED"
    assert error.value.status == 502
    assert error.value.detail == fragment
    assert isinstance(error.value.__cause__, ApiRequestError)
    assert error.value.__cause__.code == "INVALID_JSON"


async def test_tool_arguments_truncation_detail_bounded_and_redacted():
    # The diagnostic fragment is capped at 256 chars and strips credential shapes.
    jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dBjftJeZ4CVPmB92K27uhbUJU1p1r_wW1gFWFOEjXk"
    secretive = (
        '{"path": "README.md", "auth": "Bearer sk-not-real-abcdefghijklmnop", "token": "'
        + jwt
        + '", "pad": "'
        + ("A" * 400)
        + '"}'
    )
    error = ApiRequestError("LLM_TOOL_ARGUMENTS_TRUNCATED", 502, secretive)
    assert error.detail is not None
    assert len(error.detail) == 256
    assert "Bearer" not in error.detail
    assert "sk-not-real" not in error.detail
    assert "eyJ" not in error.detail
    assert error.code == "LLM_TOOL_ARGUMENTS_TRUNCATED"


def test_generic_provider_invalid_still_maps_to_stream_failed():
    # Guard: only tool-argument JSON failures use the new code.
    assert ApiRequestError("LLM_PROVIDER_INVALID_RESPONSE", 502).code == "AGENT_STREAM_FAILED"
    assert ApiRequestError("LLM_PROVIDER_STREAM_TRUNCATED", 502).code == "AGENT_STREAM_FAILED"
    assert ApiRequestError("LLM_PROVIDER_ERROR", 502).code == "AGENT_STREAM_FAILED"
    assert ApiRequestError("LLM_TOOL_ARGUMENTS_TRUNCATED", 502).code == "LLM_TOOL_ARGUMENTS_TRUNCATED"


@pytest.mark.parametrize("type_id", TYPES)
async def test_timeout_and_cancel_never_retry(type_id):
    for cancel in (False, True):
        received = asyncio.Event()
        async with recorder("", hold=received) as (base, captures):
            # The fixture only sets `hold` after it has fully parsed the request, so a
            # client timeout chosen below that parse window races the local server: the
            # client aborts first, `received` never fires and the test fails with
            # TimeoutError while the code under test behaved correctly. Measured on
            # Windows with a loaded box: 0.2s failed 3/3, this value passes 10/10.
            sender = ApiSender(
                chat_type(type_id, 1), grant(type_id, base), "request-1", HOLD_CLIENT_TIMEOUT_S if not cancel else 3
            )

            async def consume():
                return [
                    part
                    async for part in sender.stream(render_request(json.dumps(body(type_id)), sender.api_type, VALUES))
                ]

            task = asyncio.create_task(consume())
            await asyncio.wait_for(received.wait(), 3)
            if cancel:
                task.cancel()
                with pytest.raises(asyncio.CancelledError):
                    await task
            else:
                with pytest.raises(ApiRequestError, match="LLM_PROVIDER_UNREACHABLE"):
                    await task
            assert len(captures) == 1


@pytest.mark.parametrize("type_id", TYPES)
async def test_adapter_base_once_suffix_preserves_native(type_id):
    async with recorder(response(type_id, True)) as (base, captures):
        tool = {"type": "function", "function": {"name": "read_file", "parameters": {"type": "object"}}}
        if type_id == TYPES[1]:
            tool = {"name": "read_file", "input_schema": {"type": "object"}}
        if type_id == TYPES[2]:
            tool = {"type": "function", "name": "read_file", "parameters": {"type": "object"}, "strict": False}
        model = ApiChatModel(
            api_type=chat_type(type_id, 1),
            grant=grant(type_id, base),
            body_source=json.dumps(body(type_id, False)),
            values={**VALUES, "tools": [tool]},
            request_id="request-1",
            timeout=3,
        )
        first = await model.ainvoke([HumanMessage(content=VALUES["user_input"])])
        await model.ainvoke(
            [HumanMessage(content=VALUES["user_input"]), first, ToolMessage(content="tool-result", tool_call_id="c1")]
        )
        key = "input" if type_id == TYPES[2] else "messages"
        assert captures[1][2][key][0] == captures[0][2][key][0]
        assert captures[1][2][key][1:-1] == first.additional_kwargs["nativeRecords"]
        assert len(captures[1][2][key]) == len(first.additional_kwargs["nativeRecords"]) + 2
        assert {k: v for k, v in captures[0][2].items() if k != key} == {
            k: v for k, v in captures[1][2].items() if k != key
        }


async def test_provider_cannot_invent_tool():
    async with recorder(response(TYPES[0], True)) as (base, captures):
        model = ApiChatModel(
            api_type=chat_type(TYPES[0], 1),
            grant=grant(TYPES[0], base),
            body_source=json.dumps(body(TYPES[0], False)),
            values=VALUES,
            request_id="request-1",
            timeout=3,
        )
        with pytest.raises(ApiRequestError, match="TOOL_NOT_AUTHORIZED"):
            await model.ainvoke([HumanMessage(content="hello")])
        assert len(captures) == 1


def test_connection_scoped_dispatch_uses_the_service_token_whitelist():
    """Judge/template-probe have no run; only they may take the service-token path."""
    sender = ProductionApiSender(
        chat_type(TYPES[0], 1),
        grant(TYPES[0], "http://fixture.invalid/v1"),
        "request-connection-scoped",
        3,
        dispatch=CpDispatch(
            cp_url="http://cp-fixture",
            service_token="agent-service-token",
        ),
    )

    assert sender.headers["Authorization"] == "Bearer agent-service-token"
    assert "x-xh-run-lease" not in sender.headers


def test_run_scoped_dispatch_rejects_the_service_token():
    with pytest.raises(ApiRequestError) as error:
        ProductionApiSender(
            chat_type(TYPES[0], 1),
            grant(TYPES[0], "http://fixture.invalid/v1"),
            "request-run",
            3,
            dispatch=CpDispatch(
                cp_url="http://cp-fixture",
                service_token="agent-service-token",
                run_id="run-fixture",
            ),
        )

    assert error.value.code == "SERVICE_TOKEN_NOT_ALLOWED_FOR_RUN"


def test_dispatch_rejects_two_identity_credentials():
    with pytest.raises(ApiRequestError) as error:
        ProductionApiSender(
            chat_type(TYPES[0], 1),
            grant(TYPES[0], "http://fixture.invalid/v1"),
            "request-conflict",
            3,
            dispatch=CpDispatch(
                cp_url="http://cp-fixture",
                service_token="agent-service-token",
                run_lease=make_run_lease(),
            ),
        )

    assert error.value.code == "CP_DISPATCH_CREDENTIAL_CONFLICT"


def test_repeated_readonly_tools_and_credential_optional_grant():
    fixture = body(TYPES[0])
    fixture["tools"] = ["${xh.tools}", "${xh.tools}"]
    tools = [{"type": "function", "function": {"name": "read_file", "parameters": {"type": "object"}}}]
    result = render_request(json.dumps(fixture), chat_type(TYPES[0], 1), {**VALUES, "tools": tools})
    assert result["tools"] == tools + tools
    sender = ApiSender(
        chat_type(TYPES[0], 1), {**grant(TYPES[0], "http://fixture.invalid/v1"), "apiKey": None}, "request-fixture", 3
    )
    assert sender.headers["x-xh-run-lease"].startswith("xhlease.v1.")
    assert "Authorization" not in sender.headers
    assert "fixture-only" not in sender.headers.values()


def test_snapshot_rejects_authority_fields():
    data = snapshot_request(TYPES[0])
    data["agentPrincipalId"] = "must-not-be-accepted"
    with pytest.raises(ApiRequestError, match="INVALID_REQUEST"):
        validate_snapshot(data)
