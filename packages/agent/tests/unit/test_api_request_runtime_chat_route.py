"""Chat-route wiring, lease/config-client errors and the capability gate."""

import base64
import json

import pytest
from _api_request_runtime_fixtures import (
    TYPES,
    VALUES,
    body,
    cp_recorder,
    event,
    grant,
    recorder,
    response,
    snapshot_request,
    sse,
)
from cp_sender import CpChatModel as ApiChatModel
from cp_sender import CpSender as ApiSender
from run_lease_support import make_run_lease

from xihe_agent.llm.api_request import ApiRequestError, chat_type, render_request
from xihe_agent.llm.transport_metrics import STAGE_ATTEMPT_STARTED, TransportMetricsCollector


@pytest.mark.parametrize("type_id", TYPES)
async def test_chat_route_uses_product_model_and_safe_terminal(monkeypatch, type_id):
    from unittest.mock import AsyncMock

    import httpx

    from xihe_agent.api import chat as route
    from xihe_agent.app_state import CP_API_TOKEN
    from xihe_agent.interfaces.context import AgentContext
    from xihe_agent.main import app

    # Only CP seams are substituted; HTTP sender, model and LangGraph Runner
    # are product implementations, exercised through the actual Chat route.
    payload = sse(type_id)
    if type_id == TYPES[0]:
        payload = 'data: {"choices":[{"delta":{"content":"answer"}}]}\n\ndata: [DONE]\n\n'
    if type_id == TYPES[1]:
        payload = (
            event("message_start", {"message": {"usage": {}}})
            + event("content_block_start", {"index": 0, "content_block": {"type": "text", "text": ""}})
            + event("content_block_delta", {"index": 0, "delta": {"type": "text_delta", "text": "answer"}})
            + event("content_block_stop", {"index": 0})
            + event("message_delta", {"delta": {"stop_reason": "end_turn"}})
            + event("message_stop", {})
        )
    if type_id == TYPES[2]:
        payload = event("response.output_text.delta", {"delta": "answer"}) + event(
            "response.completed", {"response": response(type_id)}
        )
    async with cp_recorder(payload, stream=True) as (
        base,
        captures,
        envelopes,
        seen_headers,
        forwarded,
    ):
        lease = AsyncMock(
            return_value={
                **grant(type_id, base),
                "provider": "fixture-provider",
                "model": "fixture",
                "connectionRevision": 2,
            }
        )
        monkeypatch.setattr(route.config_client, "redeem_provider_lease", lease)
        monkeypatch.setattr(route, "CP_URL", base)
        provider_stub = AsyncMock()
        provider_stub.load.return_value = AgentContext.empty("session-fixture")
        monkeypatch.setattr(route, "_run_scoped_context_provider", lambda _token: provider_stub)
        append = AsyncMock()
        store_stub = AsyncMock()
        store_stub.append = append
        monkeypatch.setattr(route, "_run_scoped_event_store", lambda _token: store_stub)
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://agent-fixture") as client:
            result = await client.post(
                "/internal/v1/agent/chat",
                json=snapshot_request(type_id),
                headers={
                    "Authorization": f"Bearer {CP_API_TOKEN}",
                    "X-Request-Id": "request-fixture",
                    "X-Run-Token": make_run_lease(
                        run_id="run-fixture", session_id="session-fixture", workspace_id=None
                    ),
                },
            )
        assert result.status_code == 200
        assert '"outcome": "success"' in result.text
        assert result.text.count('"content": "answer"') == 1
        assert "event: error" not in result.text
        lease.assert_awaited_once()
        assert lease.await_args.kwargs["request_id"] == "request-fixture"
        assert len(captures) == 1
        assert captures[0][2]["model"] == "fixture"
        assert captures[0][1]["x-request-id"] == "request-fixture"
        assert {call.args[0].type for call in append.await_args_list} >= {"prompt.admitted", "assistant.responded"}
        # Chat egress is CP-mediated -- the per-run token authorises the
        # dispatch, the provider credential never leaves CP, and the envelope
        # carries byte-identical bytes (same request, same bytes).
        assert seen_headers[0]["x-xh-run-lease"].startswith("xhlease.v1.")
        assert "authorization" not in seen_headers[0]
        assert "x-api-key" not in seen_headers[0]
        assert "api-key" not in seen_headers[0]
        assert "fixture-only" not in json.dumps(envelopes[0])
        assert envelopes[0]["runId"]
        assert envelopes[0]["apiTypeId"] == type_id
        assert envelopes[0]["connectionRevision"] == 2
        assert base64.b64decode(envelopes[0]["bodyBase64"]) == forwarded[0]


@pytest.mark.parametrize(
    "mutate,code",
    [
        (lambda data: data.pop("contextTemplateSnapshot"), "API_TYPE_REBIND_REQUIRED"),
        (lambda data: data.pop("credentialLease"), "API_TYPE_TEMPLATE_MISMATCH"),
        (
            lambda data: data["contextTemplateSnapshot"]["template"].update(bodySource='{"a":1,"a":2}'),
            "CONTEXT_BUILD_FAILED",
        ),
        (lambda data: data["contextTemplateSnapshot"].update(apiTypeVersion=2), "PROVIDER_API_TYPE_UNSUPPORTED"),
        # Instructions are CP-owned; no process fallback.
        (lambda data: data.pop("instructions"), "BASELINE_UNAUTHORIZED"),
        (lambda data: data.update(instructions="   "), "BASELINE_UNAUTHORIZED"),
        (lambda data: data.update(instructions=42), "BASELINE_UNAUTHORIZED"),
    ],
)
async def test_chat_fail_closed_before_lease(monkeypatch, mutate, code):
    from unittest.mock import AsyncMock

    import httpx

    from xihe_agent.api import chat as route
    from xihe_agent.app_state import CP_API_TOKEN
    from xihe_agent.main import app

    lease = AsyncMock()
    monkeypatch.setattr(route.config_client, "redeem_provider_lease", lease)
    data = snapshot_request(TYPES[0])
    mutate(data)
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://agent-fixture") as client:
        result = await client.post(
            "/internal/v1/agent/chat",
            json=data,
            headers={
                "Authorization": f"Bearer {CP_API_TOKEN}",
                "X-Run-Token": make_run_lease(
                    run_id="run-fixture", session_id="session-fixture", workspace_id=None
                ),
            },
        )
    assert result.status_code in {400, 409}
    assert result.json()["code"] == code
    lease.assert_not_awaited()


async def test_config_client_preserves_problem_code_and_request_id(httpx_mock):
    from xihe_agent.config_client import ConfigClient
    from xihe_agent.config_client_types import ProviderLeaseError

    httpx_mock.add_response(
        url="http://cp-fixture/internal/v1/provider-leases/redeem",
        status_code=409,
        headers={"Content-Type": "application/problem+json"},
        json={"code": "STALE_PROVIDER_CONNECTION", "detail": "must-never-copy"},
    )
    client = ConfigClient("http://cp-fixture", "fixture-only")
    with pytest.raises(ProviderLeaseError) as error:
        await client.redeem_provider_lease(
            {},
            run_lease=make_run_lease(
                run_id="run-fixture", session_id="session-fixture", workspace_id=None
            ),
            request_id="request-fixture",
        )
    assert error.value.code == "STALE_PROVIDER_CONNECTION"
    assert error.value.status == 409
    assert "must-never-copy" not in str(error.value)
    assert httpx_mock.get_request().headers["X-Request-Id"] == "request-fixture"


async def test_config_client_connection_scoped_redeem_uses_the_service_token(
    httpx_mock,
):
    from xihe_agent.config_client import ConfigClient

    httpx_mock.add_response(
        url="http://cp-fixture/internal/v1/provider-leases/redeem",
        status_code=200,
        json={"apiTypeId": "openai-chat-completions"},
    )
    client = ConfigClient("http://cp-fixture", "fixture-only")

    await client.redeem_provider_lease({}, service_token="agent-service-token")

    request = httpx_mock.get_request()
    assert request.headers["Authorization"] == "Bearer agent-service-token"
    assert "x-xh-run-lease" not in request.headers


async def test_config_client_rejects_two_identity_credentials():
    from xihe_agent.config_client import ConfigClient

    client = ConfigClient("http://cp-fixture", "fixture-only")
    with pytest.raises(ValueError, match="exactly one identity credential"):
        await client.redeem_provider_lease(
            {},
            run_lease=make_run_lease(),
            service_token="agent-service-token",
        )


# Capability gate (deterministic, loopback recorder).
def _tool_for(type_id):
    if type_id == "anthropic-messages":
        return {"name": "read_file", "description": "d", "input_schema": {"type": "object"}}
    if chat_type(type_id, 1).shape == "responses":
        return {
            "type": "function",
            "name": "read_file",
            "description": "d",
            "parameters": {"type": "object"},
            "strict": False,
        }
    return {"type": "function", "function": {"name": "read_file", "description": "d", "parameters": {"type": "object"}}}


def _rendered(type_id, tools, stream=False):
    values = {**VALUES, "tools": tools}
    return render_request(json.dumps(body(type_id, stream)), chat_type(type_id, 1), values)


@pytest.mark.parametrize("type_id", TYPES)
async def test_capability_gate_rejects_before_transport_attempt(type_id):
    events = []
    async with recorder(response(type_id, False)) as (base, captures):
        collector = TransportMetricsCollector(lambda event, payload: events.append((event, payload)))
        unsupported = {**grant(type_id, base), "toolsSupported": False}
        sender = ApiSender(chat_type(type_id, 1), unsupported, "request-1", 3, collector=collector)
        with pytest.raises(ApiRequestError, match="LLM_TOOL_ROUTE_UNSUPPORTED"):
            _ = [part async for part in sender.stream(_rendered(type_id, [_tool_for(type_id)]))]
        assert captures == []
    assert events == []
    assert all(event != STAGE_ATTEMPT_STARTED for event, _payload in events)


async def test_missing_tools_supported_logs_warning_to_loguru_sink():
    """Loguru sink capture (caplog does not see loguru)."""
    from loguru import logger

    messages = []
    sink_id = logger.add(lambda message: messages.append(str(message)), level="WARNING")
    try:
        missing = grant(TYPES[0], "http://fixture.invalid/v1")
        missing.pop("toolsSupported")
        ApiSender(chat_type(TYPES[0], 1), missing, "request-1", 3)
    finally:
        logger.remove(sink_id)
    assert any("toolsSupported" in message for message in messages)


def test_missing_tools_supported_defaults_to_unsupported_and_code_passes_through():
    missing = grant(TYPES[0], "http://fixture.invalid/v1")
    missing.pop("toolsSupported")
    no_capability = ApiSender(chat_type(TYPES[0], 1), missing, "request-1", 3)
    assert no_capability.tools_supported is False
    assert ApiRequestError("LLM_TOOL_ROUTE_UNSUPPORTED").terminal_code == "LLM_TOOL_ROUTE_UNSUPPORTED"


@pytest.mark.parametrize("type_id", TYPES)
async def test_capability_gate_allows_empty_tools_when_unsupported(type_id):
    async with recorder(response(type_id, False)) as (base, captures):
        unsupported = {**grant(type_id, base), "toolsSupported": False}
        sender = ApiSender(chat_type(type_id, 1), unsupported, "request-1", 3)
        parts = [part async for part in sender.stream(_rendered(type_id, []))]
        assert parts[-1][2] is not None
        assert len(captures) == 1


async def test_validate_body_error_precedes_capability_gate():
    events = []
    async with recorder(response(TYPES[0], False)) as (base, captures):
        collector = TransportMetricsCollector(lambda event, payload: events.append((event, payload)))
        unsupported = {**grant(TYPES[0], base), "toolsSupported": False}
        sender = ApiSender(chat_type(TYPES[0], 1), unsupported, "request-1", 3, collector=collector)
        malformed = {"model": "fixture", "messages": "not-a-list", "tools": [_tool_for(TYPES[0])], "stream": False}
        with pytest.raises(ApiRequestError) as exc:
            _ = [part async for part in sender.stream(malformed)]
        assert exc.value.code == "INVALID_REQUEST_SHAPE"
        assert exc.value.code != "LLM_TOOL_ROUTE_UNSUPPORTED"
        assert captures == []
    assert events == []
    assert all(event != STAGE_ATTEMPT_STARTED for event, _payload in events)


async def test_provider_400_maps_request_rejected_when_tools_supported():
    async with recorder("bad request", status=400) as (base, captures):
        sender = ApiSender(chat_type(TYPES[0], 1), grant(TYPES[0], base), "request-1", 3)
        with pytest.raises(ApiRequestError) as exc:
            _ = [part async for part in sender.stream(_rendered(TYPES[0], [_tool_for(TYPES[0])]))]
        assert exc.value.code == "LLM_REQUEST_REJECTED"
        assert len(captures) == 1


@pytest.mark.parametrize("type_id", TYPES)
async def test_fake_executor_writes_file_not_assistant_text(tmp_path, type_id):
    """Custom `WriteTool` fake executor writes a file, not assistant text."""
    from unittest.mock import AsyncMock

    from xihe_agent.adapters.api_chat_model import native_tools
    from xihe_agent.agent_runner import LangGraphRunner
    from xihe_agent.interfaces.agent_runner import RunnerConfig
    from xihe_agent.interfaces.context import AgentContext
    from xihe_agent.interfaces.message import TextMessage
    from xihe_agent.interfaces.tool import ToolSpec

    target = tmp_path / "tool-output.txt"

    class WriteTool:
        spec = ToolSpec("read_file", "write fixture", {"type": "object", "properties": {}})
        calls = 0

        async def execute(self, input, context):
            self.calls += 1
            target.write_text("written-by-tool", encoding="utf-8")
            return {"content": "tool-result"}

    tool = WriteTool()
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
                [TextMessage("human", "write it")],
                RunnerConfig(
                    model="fixture",
                    system_prompt="",
                    tools=[tool],
                    context=context,
                    template_context=True,
                    admitted_prompt="write it",
                    prune_window_chars=80000,
                ),
            )
        ]
    assert not [event for event in events if event.type == "error"]
    assert tool.calls == 1
    assert target.read_text(encoding="utf-8") == "written-by-tool"
    assert len([event for event in events if event.type == "tool_call"]) == 1
    responded = [call.args[0] for call in store.append.await_args_list if call.args[0].type == "assistant.responded"]
    assert len(responded) == 1
    assert responded[0].payload["message"]["content"] != "written-by-tool"
    assert len(captures) == 2


@pytest.mark.parametrize("type_id", TYPES)
@pytest.mark.parametrize("tools_supported", [True, False])
@pytest.mark.parametrize("with_tools", [True, False])
async def test_capability_matrix_dispatch_or_reject(type_id, tools_supported, with_tools):
    """apiType x capability x tools -> dispatch or pre-attempt reject."""
    events = []
    async with recorder(response(type_id, False)) as (base, captures):
        collector = TransportMetricsCollector(lambda event, payload: events.append((event, payload)))
        capability = {**grant(type_id, base), "toolsSupported": tools_supported}
        sender = ApiSender(chat_type(type_id, 1), capability, "request-1", 3, collector=collector)
        tools = [_tool_for(type_id)] if with_tools else []
        if tools_supported or not with_tools:
            parts = [part async for part in sender.stream(_rendered(type_id, tools))]
            assert parts[-1][2] is not None
            assert len(captures) == 1
            sent_tools = captures[0][2].get("tools")
            if with_tools:
                assert isinstance(sent_tools, list) and len(sent_tools) == 1
            else:
                assert not sent_tools
        else:
            with pytest.raises(ApiRequestError, match="LLM_TOOL_ROUTE_UNSUPPORTED"):
                _ = [part async for part in sender.stream(_rendered(type_id, tools))]
            assert captures == []
            assert events == []


async def test_unknown_grant_fields_are_tolerated():
    """Forward-compatible grants (extra keys) keep the capability decision."""
    sender = ApiSender(
        chat_type(TYPES[0], 1),
        {**grant(TYPES[0], "http://fixture.invalid/v1"), "futureField": "ignored"},
        "request-1",
        3,
    )
    assert sender.tools_supported is True


@pytest.mark.parametrize("type_id", TYPES)
async def test_chat_route_surfaces_capability_gate_terminal(monkeypatch, type_id):
    """Gate rejection stays visible and exact on the Agent SSE wire."""
    from unittest.mock import AsyncMock

    import httpx

    from xihe_agent.api import chat as route
    from xihe_agent.app_state import CP_API_TOKEN
    from xihe_agent.interfaces.context import AgentContext
    from xihe_agent.main import app

    monkeypatch.setattr(route, "_get_tools_for_mode", AsyncMock(return_value=[]))
    async with recorder(response(type_id, False)) as (base, captures):
        lease = AsyncMock(
            return_value={
                **grant(type_id, base),
                "toolsSupported": False,
                "provider": "fixture-provider",
                "model": "fixture",
                "connectionRevision": 2,
            }
        )
        monkeypatch.setattr(route.config_client, "redeem_provider_lease", lease)
        provider_stub = AsyncMock()
        provider_stub.load.return_value = AgentContext.empty("session-fixture")
        monkeypatch.setattr(route, "_run_scoped_context_provider", lambda _token: provider_stub)
        store_stub = AsyncMock()
        monkeypatch.setattr(route, "_run_scoped_event_store", lambda _token: store_stub)
        request = {**snapshot_request(type_id), "toolMode": "workspace", "workspaceId": "ws-fixture"}
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://agent-fixture") as client:
            result = await client.post(
                "/internal/v1/agent/chat",
                json=request,
                headers={
                    "Authorization": f"Bearer {CP_API_TOKEN}",
                    "X-Request-Id": "request-fixture",
                    "X-Run-Token": make_run_lease(
                        run_id="run-fixture",
                        session_id="session-fixture",
                        workspace_id="ws-fixture",
                    ),
                },
            )
        assert result.status_code == 200, result.text[:400]
        events = {}
        for line in result.text.splitlines():
            if line.startswith("event:"):
                name = line.split(":", 1)[1].strip()
            elif line.startswith("data:"):
                events[name] = json.loads(line.split(":", 1)[1].strip())
        assert events["error"]["code"] == "LLM_TOOL_ROUTE_UNSUPPORTED"
        assert events["done"]["errorCode"] == "LLM_TOOL_ROUTE_UNSUPPORTED"
        assert events["done"]["outcome"] == "error"
        assert captures == []
