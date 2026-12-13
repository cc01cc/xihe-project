"""Tests for adapters/mcp_client.py - MCP client manager."""

import asyncio
import json
from types import SimpleNamespace
from unittest.mock import AsyncMock, MagicMock, patch

import pytest
from _mcp_client_fixtures import (
    _await_pending,
    _fake_manager,
    _gate_error,
    _publishing_context,
    _stub_tool,
    _tool_result,
)
from loguru import logger
from mcp.types import TextContent
from run_lease_support import make_run_lease

import xihe_agent.app_state as main
from xihe_agent.adapters import mcp_client as mcp_client_module
from xihe_agent.adapters.approval_tool import ApprovalAgentTool
from xihe_agent.adapters.mcp_client import (
    APPROVAL_GRANT_HEADER,
    MCPAgentTool,
    MCPClientManager,
)
from xihe_agent.interfaces.context import AgentContext


def test_checkpoint_resume_fixture_schema_is_exact_host_only(monkeypatch):
    tool = MCPAgentTool(_stub_tool("remote_mutate", args_schema={"type": "object"}), MagicMock())
    monkeypatch.delenv("XIHE_E2E_CHECKPOINT_RESUME", raising=False)
    monkeypatch.setenv("XIHE_ENV", "dev")
    monkeypatch.setenv("XIHE_E2E_PROFILE", "host")
    assert tool.spec.checkpoint_safe_schema is None

    monkeypatch.setenv("XIHE_E2E_CHECKPOINT_RESUME", "1")
    schema = tool.spec.checkpoint_safe_schema
    assert schema is not None
    assert schema.version == "e2e-checkpoint-resume.v1"
    assert schema.project_input({"operation": "increment"}) == {"operation": "increment"}
    with pytest.raises(ValueError):
        schema.project_input({"operation": "arbitrary"})
    assert schema.project_output({"result": "mutation completed"}) == {
        "result": "mutation completed"
    }
    with pytest.raises(ValueError):
        schema.project_output({"result": "unregistered output"})

    monkeypatch.setenv("XIHE_E2E_PROFILE", "dev")
    assert tool.spec.checkpoint_safe_schema is None


class _FakeDiscoveryClient:
    def __init__(self, *args, **kwargs):
        self.args = args
        self.kwargs = kwargs
        self.list_tools = AsyncMock(return_value=[])

    async def __aenter__(self):
        return self

    async def __aexit__(self, *exc):
        return False


class _SingleToolDiscoveryClient(_FakeDiscoveryClient):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self.list_tools = AsyncMock(return_value=[SimpleNamespace(name="test_tool")])


class _ApplyPatchDiscoveryClient(_FakeDiscoveryClient):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self.list_tools = AsyncMock(return_value=[SimpleNamespace(name="apply_patch")])


class _FailingDiscoveryClient:
    def __init__(self, *args, **kwargs):
        pass

    async def __aenter__(self):
        raise ConnectionError("refused")

    async def __aexit__(self, *exc):
        return False


def test_client_pins_stateless_protocol_generation():
    """pin 协议世代 2026-07-28（无会话世代，免 server/discover 探测），
    并显式设置 3600s 传输层挂死兜底（避免 SDK 默认 read=300s 抢先于逻辑授权值）。"""
    from fastmcp.client.transports import StreamableHttpTransport

    manager = MCPClientManager(cp_url="http://localhost:12631", workspace_id="ws-1")
    client = manager.new_client({})
    assert mcp_client_module.STATELESS_PROTOCOL_VERSION == "2026-07-28"
    assert client.mode == "2026-07-28"
    assert client._session_kwargs["read_timeout_seconds"] == 3600.0
    discovery = manager.new_client({}, timeout=mcp_client_module.DISCOVERY_READ_TIMEOUT_S)
    assert discovery._session_kwargs["read_timeout_seconds"] == 30.0
    assert isinstance(client.transport, StreamableHttpTransport)
    assert client.transport.url == "http://localhost:12631"


def test_request_headers_merges_static_and_dynamic():
    manager = MCPClientManager(cp_url="http://localhost:12631", workspace_id="ws-1")
    headers = manager.request_headers({"X-Session-Id": "s1"})
    assert headers == {
        "X-Workspace-Id": "ws-1",
        "X-Session-Id": "s1",
    }


class TestMCPClientManager:
    @pytest.fixture
    def manager(self):
        return MCPClientManager(
            cp_url="http://localhost:12631",
            server_name="cp",
            workspace_id="ws-1",
        )

    @pytest.fixture
    def log_sink(self):
        """Capture loguru output in a list for assertions."""
        messages = []
        sink_id = logger.add(messages.append, level="INFO")
        yield messages
        logger.remove(sink_id)

    def test_initial_state(self, manager):
        assert manager.initialized is False
        assert manager.tools == []
        assert manager.server_name == "cp"

    @pytest.mark.asyncio
    async def test_initialize_sets_initialized(self, manager):
        with patch("xihe_agent.adapters.mcp_client.Client", _FakeDiscoveryClient):
            await manager.initialize()

        assert manager.initialized is True

    @pytest.mark.asyncio
    async def test_tools_property_empty_before_init(self, manager):
        assert manager.tools == []

    @pytest.mark.asyncio
    async def test_initialize_populates_tools(self, manager):
        with (
            patch("xihe_agent.adapters.mcp_client.Client", _SingleToolDiscoveryClient),
            patch(
                "xihe_agent.adapters.mcp_client.as_langchain_tool",
                AsyncMock(return_value=_stub_tool("test_tool")),
            ),
        ):
            await manager.initialize()

        assert len(manager.tools) == 1
        assert manager.tools[0].spec.name == "test_tool"

    @pytest.mark.asyncio
    async def test_initialize_discovers_apply_patch_from_workspace_gateway(self, manager):
        with (
            patch("xihe_agent.adapters.mcp_client.Client", _ApplyPatchDiscoveryClient),
            patch(
                "xihe_agent.adapters.mcp_client.as_langchain_tool",
                AsyncMock(return_value=_stub_tool("apply_patch")),
            ),
        ):
            await manager.initialize()

        assert [tool.spec.name for tool in manager.tools] == ["apply_patch"]

    @pytest.mark.asyncio
    async def test_initialize_can_bind_request_workspace_before_discovery(self):
        manager = MCPClientManager(
            cp_url="http://localhost:12631",
            server_name="cp",
        )
        with patch("xihe_agent.adapters.mcp_client.Client", _FakeDiscoveryClient):
            await manager.initialize(workspace_id="request-workspace")

        assert manager.workspace_id == "request-workspace"
        transport = manager._discovery_client.args[0]
        assert transport.headers["X-Workspace-Id"] == "request-workspace"

    @pytest.mark.asyncio
    async def test_initialize_configures_only_the_cp_logical_endpoint(self, manager):
        with patch("xihe_agent.adapters.mcp_client.Client", _FakeDiscoveryClient):
            await manager.initialize()

        transport = manager._discovery_client.args[0]
        assert transport.url == "http://localhost:12631"
        assert "remote" not in transport.url
        assert transport.headers["X-Workspace-Id"] == "ws-1"

    @pytest.mark.asyncio
    async def test_initialize_logs_formatted_tool_count(self, manager, log_sink):
        with (
            patch("xihe_agent.adapters.mcp_client.Client", _SingleToolDiscoveryClient),
            patch(
                "xihe_agent.adapters.mcp_client.as_langchain_tool",
                AsyncMock(return_value=_stub_tool("test_tool")),
            ),
        ):
            await manager.initialize()

        text = "\n".join(log_sink)
        assert "MCP initialized: 1 tools from ['test_tool']" in text
        assert "%d" not in text

    @pytest.mark.asyncio
    async def test_ensure_ready_logs_formatted_retry_message(self, manager, log_sink):
        manager.retry_interval = 0.0
        manager.max_retries = 1

        with patch("xihe_agent.adapters.mcp_client.Client", _FailingDiscoveryClient):
            # ensure_ready now returns (gives up) instead of raising
            await manager.ensure_ready()

        text = "\n".join(log_sink)
        assert "[LIFECYCLE] service=agent event=mcp_init_failed" in text
        assert "attempt=1/1" in text
        assert "[LIFECYCLE] service=agent event=mcp_giving_up" in text
        assert "maxRetries=1" in text

    @pytest.mark.asyncio
    async def test_chat_without_workspace_does_not_initialize_mcp(self, monkeypatch):
        mock_registry = MagicMock()
        mock_registry.get_or_create = AsyncMock()
        monkeypatch.setattr(main, "mcp_shard_registry", mock_registry)

        assert await main._get_mcp_tools(None) == []
        mock_registry.get_or_create.assert_not_awaited()


class TestSpawnAgentBudgetRefusal:
    """spawn_agent 预算拒绝的 Agent 消费者面。

    CP 的预算闸门（DelegationBudgetService → ``DELEGATION_LIMIT_EXCEEDED``）对
    CP-owned ``spawn_agent`` 的拒绝以 tool result 形态返回（``isError=true``，
    ``McpProxyController.cpToolResult`` 的 errorCode 分支：仅文本块、无
    structuredContent），不是 JSON-RPC error。本组用例钉住消费契约：

    - 拒绝不终止 run —— ``MCPAgentTool.execute`` 把 isError 结果转成
      "Tool error:" 文本返回，同一轮的后续 tool call 仍可发出；
    - 拒绝返回体的键集合不含内部策略（delegationPolicy /
      delegationMax*Ceiling / maxCount 原值不出现在返回体或模型可见文本中）。
    """

    @staticmethod
    def _refusal_result() -> SimpleNamespace:
        """CP 预算拒绝线型（fastmcp 解析后的 CallToolResult 形态，``raise_on_error=False``）。"""
        return SimpleNamespace(
            content=[TextContent(type="text", text="Tool error: DELEGATION_LIMIT_EXCEEDED")],
            structured_content=None,
            is_error=True,
        )

    @staticmethod
    def _refusal_wire_body() -> dict:
        """``McpProxyController.cpToolResult(requestBody, null, errorCode)`` 拒绝分支的线型镜像。"""
        return {
            "jsonrpc": "2.0",
            "id": 1,
            "result": {
                "resultType": "complete",
                "isError": True,
                "content": [{"type": "text", "text": "Tool error: DELEGATION_LIMIT_EXCEEDED"}],
            },
        }

    @staticmethod
    def _context() -> AgentContext:
        context = AgentContext.empty("session-budget")
        context.metadata.update(
            {"sessionId": "session-budget", "workspaceId": "workspace-1", "runId": "run-1"}
        )
        context.metadata["runLease"] = make_run_lease(
            run_id="run-1", session_id="session-budget", workspace_id="workspace-1"
        )
        return context

    @pytest.mark.asyncio
    async def test_budget_refusal_keeps_turn_alive_and_never_leaks_policy(self):
        """isError 拒绝不上抛、后续 tool call 仍可发出、无策略泄漏。"""
        context = self._context()
        calls: list[str] = []

        async def _call(name, arguments, headers):
            calls.append(name)
            if name == "spawn_agent":
                return self._refusal_result()
            return _tool_result("read-ok")

        manager = _fake_manager()
        manager.call_tool = AsyncMock(side_effect=_call)

        spawn = MCPAgentTool(_stub_tool("spawn_agent"), manager)
        result = await asyncio.wait_for(spawn.execute({"prompt": "child task"}, context), timeout=5)

        # isError=true 的 tool result 不上抛 —— run 不终止，本轮可继续。
        # `is_error` 作为协议字段随返回值带回（供上层出权威状态），
        # `content` 逐字节不变。
        assert result == {"content": "Tool error: DELEGATION_LIMIT_EXCEEDED", "is_error": True}

        # 拒绝返回体键集合不含内部策略键/原值（不泄漏 delegationPolicy /
        # delegationMax*Ceiling / maxCount）。
        body = self._refusal_wire_body()
        assert set(body) == {"jsonrpc", "id", "result"}
        assert set(body["result"]) == {"resultType", "isError", "content"}
        flattened = json.dumps(body, ensure_ascii=False)
        # CP 当前信封只有文本码、无 structuredContent ⇒ 不产生
        # `refusal_code`（绝不从文本猜码，spec §2 I2）。只有信封补上
        # structuredContent.code 后由下面新增用例覆盖。
        assert set(result) == {"content", "is_error"}
        for forbidden in (
            "delegationPolicy",
            "delegationMaxCountCeiling",
            "delegationMaxDepthCeiling",
            "maxCount",
        ):
            assert forbidden not in flattened, forbidden
            assert forbidden not in result["content"], forbidden

        # 同一轮的后续 tool call 仍可发出（拒绝不毒化工具面/manager）。
        reader = MCPAgentTool(_stub_tool("read_file"), manager)
        follow_up = await asyncio.wait_for(reader.execute({"path": "README.md"}, context), timeout=5)
        assert "read-ok" in follow_up["content"]
        assert calls == ["spawn_agent", "read_file"]

    @pytest.mark.asyncio
    async def test_structured_policy_payload_never_reaches_model_visible_content(self):
        """防御位：即便返回体夹带 structuredContent 策略键，文本块优先 —— 策略原值不进模型可见面。"""
        leaked = SimpleNamespace(
            content=[TextContent(type="text", text="Tool error: DELEGATION_LIMIT_EXCEEDED")],
            structured_content={
                "delegationPolicy": {"maxCount": 1, "maxDepth": 3},
                "delegationMaxCountCeiling": 8,
                "delegationMaxDepthCeiling": 3,
                "maxCount": 1,
            },
            is_error=True,
        )
        manager = _fake_manager(result=leaked)
        tool = MCPAgentTool(_stub_tool("spawn_agent"), manager)

        result = await asyncio.wait_for(
            tool.execute({"prompt": "child task"}, self._context()), timeout=5
        )

        assert result["content"] == "Tool error: DELEGATION_LIMIT_EXCEEDED"
        assert "maxCount" not in result["content"]
        assert "delegationPolicy" not in result["content"]


class TestRefusalCodeExtraction:
    """The refusal code comes from CP's structured
    envelope only, is shape-checked, and never widens the body channel."""

    @staticmethod
    def _context() -> AgentContext:
        context = AgentContext.empty("session-budget")
        context.metadata.update(
            {"sessionId": "session-budget", "workspaceId": "workspace-1", "runId": "run-1"}
        )
        context.metadata["runLease"] = make_run_lease(
            run_id="run-1", session_id="session-budget", workspace_id="workspace-1"
        )
        return context

    @staticmethod
    def _result(structured: object, *, is_error: bool = True) -> SimpleNamespace:
        return SimpleNamespace(
            content=[TextContent(type="text", text="Tool error: DELEGATION_LIMIT_EXCEEDED")],
            structured_content=structured,
            is_error=is_error,
        )

    @pytest.mark.asyncio
    async def test_structured_code_is_carried_verbatim(self):
        manager = _fake_manager(result=self._result({"code": "DELEGATION_LIMIT_EXCEEDED"}))
        tool = MCPAgentTool(_stub_tool("spawn_agent"), manager)

        result = await asyncio.wait_for(tool.execute({"prompt": "x"}, self._context()), timeout=5)

        assert result == {
            "content": "Tool error: DELEGATION_LIMIT_EXCEEDED",
            "is_error": True,
            "refusal_code": "DELEGATION_LIMIT_EXCEEDED",
        }

    @pytest.mark.asyncio
    @pytest.mark.parametrize(
        "bad_code",
        [
            "delegation_limit_exceeded",  # lowercase
            "DELEGATION LIMIT",  # space
            "DELEGATION:LIMIT",  # colon
            "DELEGATION_LIMIT\nEXCEEDED",  # newline
            "A" * 65,  # over the frozen bound
            "拒绝",  # non-ASCII
            "1DELEGATION",  # must start with a letter
            "",  # empty
            123,  # not a string
            None,
        ],
    )
    async def test_malformed_code_is_dropped_fail_closed(self, bad_code):
        manager = _fake_manager(result=self._result({"code": bad_code}))
        tool = MCPAgentTool(_stub_tool("spawn_agent"), manager)

        result = await asyncio.wait_for(tool.execute({"prompt": "x"}, self._context()), timeout=5)

        assert "refusal_code" not in result
        assert result["is_error"] is True
        # The body channel is untouched: still the plain CP text, never the code.
        assert result["content"] == "Tool error: DELEGATION_LIMIT_EXCEEDED"

    @pytest.mark.asyncio
    async def test_code_on_a_successful_result_is_not_a_refusal(self):
        manager = _fake_manager(
            result=SimpleNamespace(
                content=[TextContent(type="text", text='{"sessionId":"s-1"}')],
                structured_content={"code": "SOME_SUCCESS_CODE"},
                is_error=False,
            )
        )
        tool = MCPAgentTool(_stub_tool("skill_read"), manager)

        result = await asyncio.wait_for(tool.execute({}, self._context()), timeout=5)

        assert result["content"] == '{"sessionId":"s-1"}'
        assert "refusal_code" not in result
        assert result["entityRefs"] == [
            {"kind": "session", "id": "s-1", "workspaceId": "workspace-1"}
        ]

    @pytest.mark.asyncio
    @pytest.mark.parametrize("structured", [None, "code=DELEGATION_LIMIT_EXCEEDED", ["DELEGATION_LIMIT_EXCEEDED"]])
    async def test_non_mapping_structured_content_yields_no_code(self, structured):
        manager = _fake_manager(result=self._result(structured))
        tool = MCPAgentTool(_stub_tool("spawn_agent"), manager)

        result = await asyncio.wait_for(tool.execute({"prompt": "x"}, self._context()), timeout=5)

        assert "refusal_code" not in result
        assert result["is_error"] is True


class TestMCPAgentToolTimeout:
    @pytest.mark.asyncio
    async def test_execute_returns_error_on_timeout(self):
        async def _hang(*args, **kwargs):
            await asyncio.sleep(30)

        manager = _fake_manager(side_effect=_hang)
        tool = MCPAgentTool(_stub_tool("hanging_tool"), manager)
        context = AgentContext.empty(aggregate_id="ctx-timeout")
        context.runtime_state["toolWaits"] = {"hanging_tool": 0.05}

        result = await tool.execute({"path": "x"}, context)

        assert "timed out" in result["content"]
        assert "hanging_tool" in result["content"]

    @pytest.mark.asyncio
    async def test_execute_wraps_success(self):
        manager = _fake_manager(result=_tool_result("hello"))
        tool = MCPAgentTool(_stub_tool("ok_tool"), manager)
        context = AgentContext.empty(aggregate_id="ctx-ok")

        result = await tool.execute({}, context)

        assert "hello" in result["content"]

    @pytest.mark.asyncio
    async def test_gate_approval_wait_is_not_bounded_by_per_call_tool_wait(self):
        """闸门等待由 CP/用户决定，不受 per-call tool wait 约束。

        per-call wait 设为 0.05s 时，"等用户决定"仍可远超该值而不超时；
        重试只发生一次并携带 CP grant。短 wait 断言证明不了审批语义，
        因此这里直接钉住等待释放路径；
        等待由 waiter 释放，超时只来自 CP/用户一侧。
        """
        approval_tool = ApprovalAgentTool(timeout_seconds=5)
        context, _published = _publishing_context("session-gate-wait")
        context.runtime_state["toolWaits"] = {"write_file": 0.05}
        context.runtime_state["toolWaitOrigins"] = {"write_file": "per-call"}
        calls: list[dict[str, str]] = []

        async def _call(name, arguments, headers):
            calls.append(dict(headers))
            if len(calls) == 1:
                raise _gate_error("write_file")
            return _tool_result("gate-ok")

        manager = _fake_manager(approval_tool=approval_tool)
        manager.call_tool = AsyncMock(side_effect=_call)
        tool = MCPAgentTool(_stub_tool("write_file"), manager)

        task = asyncio.create_task(tool.execute({"path": "a.md", "content": "x"}, context))
        request_id = await _await_pending(approval_tool)
        # 让"等待用户决定"明显超过 per-call 的 0.05s（审批等待不计入 tool wait）。
        await asyncio.sleep(0.2)
        assert approval_tool.resolve_approval_status(request_id, True) == ("accepted", True)

        result = await asyncio.wait_for(task, timeout=5)

        assert "gate-ok" in result["content"]
        assert len(calls) == 2, "批准后只允许重试一次"
        assert APPROVAL_GRANT_HEADER not in calls[0]
        assert calls[1][APPROVAL_GRANT_HEADER] == request_id
