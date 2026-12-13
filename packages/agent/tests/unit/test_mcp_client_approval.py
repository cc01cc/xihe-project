"""MCP agent-tool approval protocol: gate waits, post-gate approvals and failure classes."""

import asyncio
import json
from unittest.mock import AsyncMock, MagicMock

import pytest
from _mcp_client_fixtures import (
    _await_pending,
    _fake_manager,
    _future_iso,
    _gate_error,
    _gate_problem,
    _publishing_context,
    _stub_tool,
    _tool_result,
)
from loguru import logger
from mcp.shared.exceptions import MCPError
from run_lease_support import make_run_lease

import xihe_agent.app_state as main
from xihe_agent.adapters.approval_tool import (
    ApprovalAgentTool,
    ApprovalExpiredError,
    ApprovalProtocolError,
    ApprovalRejectedError,
    ApprovalRetryFailedError,
)
from xihe_agent.adapters.mcp_client import (
    APPROVAL_GRANT_HEADER,
    MCPAgentTool,
    classify_approval_gate_failure,
)
from xihe_agent.interfaces.context import AgentContext


class TestMCPAgentToolApproval:
    @pytest.fixture
    def context(self):
        context = AgentContext.empty("session-1")
        context.metadata.update(
            {
                "sessionId": "session-1",
                "workspaceId": "workspace-1",
                "runId": "run-1",
            }
        )
        context.metadata["runLease"] = make_run_lease(
            run_id="run-1", session_id="session-1", workspace_id="workspace-1"
        )
        return context

    @pytest.fixture
    def log_sink(self):
        messages = []
        sink_id = logger.add(messages.append, level="INFO")
        yield messages
        logger.remove(sink_id)

    @pytest.mark.asyncio
    async def test_sensitive_tool_dispatches_without_any_local_approval(self, context):
        """写类工具首调用直达 CP 闸门，Agent 不做本地前置审批。"""
        context.metadata["toolCallId"] = "item-1"
        context.metadata["originatingToolCallId"] = "provider-call-id-not-a-uuid"
        approval_tool = MagicMock(spec=ApprovalAgentTool)
        approval_tool.execute = AsyncMock()
        manager = _fake_manager(approval_tool=approval_tool, result=_tool_result("ok"))
        tool = MCPAgentTool(_stub_tool("write_file"), manager)

        result = await tool.execute({"path": "README.md"}, context)

        assert "ok" in result["content"]
        approval_tool.execute.assert_not_awaited()
        headers = manager.call_tool.await_args.args[2]
        assert headers == {
            "X-Session-Id": "session-1",
            "X-Chat-Run-Id": "run-1",
            "x-xh-run-lease": context.metadata["runLease"],
            # Canonical tool-call correlation header.
            "X-Tool-Call-Id": "item-1",
            "X-Originating-Tool-Call-Id": "provider-call-id-not-a-uuid",
        }
        assert APPROVAL_GRANT_HEADER not in headers

    @pytest.mark.asyncio
    async def test_apply_patch_dispatches_without_any_local_approval(self, context):
        """apply_patch 与其它写类工具同一路径，均由 CP 闸门裁决。"""
        context.metadata["toolCallId"] = "item-apply-patch"
        approval_tool = MagicMock(spec=ApprovalAgentTool)
        approval_tool.execute = AsyncMock()
        manager = _fake_manager(approval_tool=approval_tool, result=_tool_result("patched"))
        tool = MCPAgentTool(_stub_tool("apply_patch"), manager)
        patch_arguments = {
            "patches": [
                {
                    "path": "new.md",
                    "expectedHash": "",
                    "hunks": [{"before": "", "after": "new"}],
                }
            ]
        }

        result = await tool.execute(patch_arguments, context)

        assert "patched" in result["content"]
        approval_tool.execute.assert_not_awaited()
        headers = manager.call_tool.await_args.args[2]
        assert APPROVAL_GRANT_HEADER not in headers
        assert manager.call_tool.await_args.args[1] == patch_arguments

    @pytest.mark.asyncio
    async def test_read_only_tool_propagates_run_context_without_approval(self, context):
        approval_tool = MagicMock(spec=ApprovalAgentTool)
        approval_tool.execute = AsyncMock()
        manager = _fake_manager(approval_tool=approval_tool, result=_tool_result("read-result"))
        tool = MCPAgentTool(_stub_tool("read_file"), manager)

        result = await tool.execute({"path": "README.md"}, context)

        assert "read-result" in result["content"]
        approval_tool.execute.assert_not_awaited()
        headers = manager.call_tool.await_args.args[2]
        assert headers == {
            "X-Session-Id": "session-1",
            "X-Chat-Run-Id": "run-1",
            "x-xh-run-lease": context.metadata["runLease"],
        }

    @pytest.mark.asyncio
    async def test_job_scoped_tool_dispatch_sends_x_job_id(self, context):
        """job-scoped dispatch 携带 X-Job-头。

        `get/cancel_background_process` 的实参已知 jobId（Runtime handle）时发送；
        `start_background_process` 尚无 jobId，不发送；CP 侧仅转发。
        """
        manager = _fake_manager(
            approval_tool=MagicMock(spec=ApprovalAgentTool),
            result=_tool_result("running"),
        )
        get_tool = MCPAgentTool(_stub_tool("get_background_process"), manager)

        await get_tool.execute({"jobId": "runtime-job-1"}, context)

        headers = manager.call_tool.await_args.args[2]
        assert headers["X-Job-Id"] == "runtime-job-1"

        manager_start = _fake_manager(
            approval_tool=MagicMock(spec=ApprovalAgentTool),
            result=_tool_result("new-job"),
        )
        start_tool = MCPAgentTool(_stub_tool("start_background_process"), manager_start)

        await start_tool.execute({"command": "echo"}, context)

        assert "X-Job-Id" not in manager_start.call_tool.await_args.args[2]

    @pytest.mark.asyncio
    async def test_spawn_agent_uses_cp_mcp_context_and_existing_approval_retry(self, context):
        context.metadata["toolCallId"] = "spawn-item-1"
        approval_tool = ApprovalAgentTool(timeout_seconds=5)
        calls: list[tuple[dict, dict[str, str]]] = []

        async def _call(name, arguments, headers):
            calls.append((dict(arguments), dict(headers)))
            if len(calls) == 1:
                raise _gate_error("spawn_agent")
            return _tool_result('{"sessionId":"child-session","runId":"child-run"}')

        manager = _fake_manager(approval_tool=approval_tool)
        manager.call_tool = AsyncMock(side_effect=_call)
        arguments = {"prompt": "child task"}
        tool = MCPAgentTool(_stub_tool("spawn_agent"), manager)

        task = asyncio.create_task(tool.execute(arguments, context))
        request_id = await _await_pending(approval_tool)
        assert request_id == "apr-00000001"
        assert approval_tool.resolve_approval_status(request_id, True) == ("accepted", True)
        result = await asyncio.wait_for(task, timeout=5)

        assert "child-session" in result["content"]
        assert len(calls) == 2
        assert calls[0] == (
            arguments,
            {
                "X-Session-Id": "session-1",
                "X-Chat-Run-Id": "run-1",
                "x-xh-run-lease": context.metadata["runLease"],
                "X-Tool-Call-Id": "spawn-item-1",
            },
        )
        assert calls[1][0] == calls[0][0], "approval retry must retain identical spawn arguments"
        assert calls[1][1] == {
            **calls[0][1],
            APPROVAL_GRANT_HEADER: request_id,
        }
        assert approval_tool.get_pending() == []

    @pytest.mark.asyncio
    async def test_per_call_timeout_header_attached_only_for_named_tool(self, context):
        """per-call 原始值随对应工具调用携带（CP 校验后采纳）。"""
        context.runtime_state["toolTimeouts"] = {"read_file": 120}
        manager = _fake_manager(result=_tool_result("ok"))

        tool = MCPAgentTool(_stub_tool("read_file"), manager)
        await tool.execute({}, context)
        assert manager.call_tool.await_args.args[2]["X-Xihe-Tool-Timeout-Per-Call"] == "120"

        other = MCPAgentTool(_stub_tool("list_directory"), manager)
        await other.execute({}, context)
        assert "X-Xihe-Tool-Timeout-Per-Call" not in manager.call_tool.await_args.args[2]

    @pytest.mark.asyncio
    async def test_per_call_timeout_header_present_on_mutation_call(self, context):
        """写类工具同样走单一派发路径，per-call 头与只读路径同一规则。"""
        context.runtime_state["toolTimeouts"] = {"execute_command": 120}
        approval_tool = MagicMock(spec=ApprovalAgentTool)
        approval_tool.execute = AsyncMock()
        manager = _fake_manager(approval_tool=approval_tool, result=_tool_result("ok"))
        tool = MCPAgentTool(_stub_tool("execute_command"), manager)

        await tool.execute({}, context)

        headers = manager.call_tool.await_args.args[2]
        assert headers["X-Xihe-Tool-Timeout-Per-Call"] == "120"
        assert APPROVAL_GRANT_HEADER not in headers

    @pytest.mark.asyncio
    async def test_dispatch_wait_is_logged_with_tool_call_id(self, context, log_sink):
        """派发等待值打点，随 toolCallId 串三层时间线。"""
        context.metadata["toolCallId"] = "call-9"
        context.runtime_state["toolWaits"] = {"execute_command": 124}
        context.runtime_state["toolWaitOrigins"] = {"execute_command": "per-call"}
        manager = _fake_manager(result=_tool_result("ok"))
        tool = MCPAgentTool(_stub_tool("execute_command"), manager)

        await tool.execute({}, context)

        text = "\n".join(log_sink)
        assert "event=mcp_tool_wait" in text
        assert "toolCallId=call-9" in text
        assert "waitS=124" in text
        assert "valueOrigin=per-call" in text

    @pytest.mark.asyncio
    async def test_per_call_timeout_header_skips_invalid_values(self, context):
        """非法 per-call 值（CP 不会产生）不携带头，避免把坏值送给 CP。"""
        context.runtime_state["toolTimeouts"] = {"execute_command": 0, "write_file": "abc"}
        approval_tool = MagicMock(spec=ApprovalAgentTool)
        approval_tool.execute = AsyncMock(return_value={"requestId": "grant-1"})
        manager = _fake_manager(approval_tool=approval_tool, result=_tool_result("ok"))

        for name in ("execute_command", "write_file"):
            tool = MCPAgentTool(_stub_tool(name), manager)
            await tool.execute({}, context)
            assert "X-Xihe-Tool-Timeout-Per-Call" not in manager.call_tool.await_args.args[2]

    @pytest.mark.asyncio
    async def test_chat_with_workspace_initializes_mcp_on_demand(self, monkeypatch):
        mock_manager = MagicMock()
        mock_manager.tools = []
        mock_registry = MagicMock()
        mock_registry.get_or_create = AsyncMock(return_value=MagicMock(manager=mock_manager))
        monkeypatch.setattr(main, "mcp_shard_registry", mock_registry)

        assert await main._get_mcp_tools("request-workspace") == []
        mock_registry.get_or_create.assert_awaited_once_with("request-workspace")

    @pytest.mark.asyncio
    async def test_each_workspace_reads_its_own_shard(self, monkeypatch):
        class _Manager:
            def __init__(self, workspace_id):
                self.workspace_id = workspace_id
                self.tools = [type("Tool", (), {"spec": type("Spec", (), {"name": f"{workspace_id}-tool"})()})()]

        class _Registry:
            def __init__(self):
                self.calls = []

            async def get_or_create(self, workspace_id):
                self.calls.append(workspace_id)
                return type("Shard", (), {"manager": _Manager(workspace_id)})()

        registry = _Registry()
        monkeypatch.setattr(main, "mcp_shard_registry", registry)

        tools_a = await main._get_mcp_tools("workspace-a")
        tools_b = await main._get_mcp_tools("workspace-b")

        assert registry.calls == ["workspace-a", "workspace-b"]
        # Isolation: no tool discovered for one workspace is reused for another.
        assert [tool.spec.name for tool in tools_a] == ["workspace-a-tool"]
        assert [tool.spec.name for tool in tools_b] == ["workspace-b-tool"]


class TestMCPAgentToolPostGateApproval:
    @pytest.fixture
    def context(self):
        context = AgentContext.empty("session-gate")
        context.metadata.update(
            {
                "sessionId": "session-gate",
                "workspaceId": "workspace-1",
                "runId": "run-1",
            }
        )
        context.metadata["runLease"] = make_run_lease(
            run_id="run-1", session_id="session-gate", workspace_id="workspace-1"
        )
        return context

    @pytest.fixture
    def log_sink(self):
        messages = []
        sink_id = logger.add(messages.append, level="DEBUG")
        yield messages
        logger.remove(sink_id)

    @pytest.mark.asyncio
    @pytest.mark.parametrize("tool_name", ["read_file", "apply_patch"])
    async def test_gate_409_approve_retries_once_with_grant_header(self, context, tool_name):
        """写类工具首调用也不带 grant；闸门批准后仅重试一次并携 CP grant。"""
        approval_tool = ApprovalAgentTool(timeout_seconds=5)
        calls: list[dict[str, str]] = []
        arguments = (
            {"path": "notes/a.md"}
            if tool_name == "read_file"
            else {
                "patches": [
                    {
                        "path": "new.md",
                        "expectedHash": "",
                        "hunks": [{"before": "", "after": "new"}],
                    }
                ]
            }
        )

        async def _call(name, arguments, headers):
            calls.append(headers)
            if len(calls) == 1:
                raise _gate_error(tool_name)
            return _tool_result("gate-ok")

        manager = _fake_manager(approval_tool=approval_tool)
        manager.call_tool = AsyncMock(side_effect=_call)
        tool = MCPAgentTool(_stub_tool(tool_name), manager)

        task = asyncio.create_task(tool.execute(arguments, context))
        request_id = await _await_pending(approval_tool)
        assert request_id == "apr-00000001"
        assert approval_tool.resolve_approval_status(request_id, True) == ("accepted", True)

        result = await asyncio.wait_for(task, timeout=5)

        assert "gate-ok" in result["content"]
        assert len(calls) == 2
        assert APPROVAL_GRANT_HEADER not in calls[0], (
            "首个 dispatch 必须无 grant 头：审批权在 CP 闸门，Agent 不得先自行取得本地 grant"
        )
        assert calls[1][APPROVAL_GRANT_HEADER] == request_id
        # The retry must be the identical MCP call (same JSON-RPC bound payload).
        assert manager.call_tool.await_args_list[0].args[1] == manager.call_tool.await_args_list[1].args[1]
        assert approval_tool.get_pending() == []

    @pytest.mark.asyncio
    async def test_gate_409_rejection_is_terminal_with_feedback_and_no_retry(self, context):
        approval_tool = ApprovalAgentTool(timeout_seconds=5)
        manager = _fake_manager(approval_tool=approval_tool, side_effect=[_gate_error("read_file")])
        tool = MCPAgentTool(_stub_tool("read_file"), manager)

        task = asyncio.create_task(tool.execute({"path": "notes/a.md"}, context))
        request_id = await _await_pending(approval_tool)
        assert approval_tool.resolve_approval_status(request_id, False, "policy says no") == (
            "accepted",
            False,
        )

        with pytest.raises(ApprovalRejectedError, match="policy says no"):
            await asyncio.wait_for(task, timeout=5)

        assert manager.call_tool.await_count == 1
        assert approval_tool.get_pending() == []
        assert approval_tool.get_approval_status(request_id)["status"] == "rejected"

    @pytest.mark.asyncio
    async def test_gate_409_expiry_is_terminal_and_queryable(self, context):
        approval_tool = ApprovalAgentTool(timeout_seconds=5)

        async def _call(name, arguments, headers):
            raise _gate_error("read_file", expiresAt=_future_iso(0.15))

        manager = _fake_manager(approval_tool=approval_tool)
        manager.call_tool = AsyncMock(side_effect=_call)
        tool = MCPAgentTool(_stub_tool("read_file"), manager)

        with pytest.raises(ApprovalExpiredError):
            await asyncio.wait_for(tool.execute({}, context), timeout=5)

        assert manager.call_tool.await_count == 1
        assert approval_tool.get_pending() == []
        status = approval_tool.get_approval_status("apr-00000001")
        assert status is not None
        assert status["status"] == "expired"
        # A late decision cannot revive an expired CP gate request.
        assert approval_tool.resolve_approval_status("apr-00000001", True) == ("expired", None)

    @pytest.mark.asyncio
    async def test_second_gate_409_fails_closed_without_third_call(self, context):
        approval_tool = ApprovalAgentTool(timeout_seconds=5)
        manager = _fake_manager(
            approval_tool=approval_tool,
            side_effect=[_gate_error("read_file"), _gate_error("read_file")],
        )
        tool = MCPAgentTool(_stub_tool("read_file"), manager)

        task = asyncio.create_task(tool.execute({}, context))
        request_id = await _await_pending(approval_tool)
        assert approval_tool.resolve_approval_status(request_id, True) == ("accepted", True)

        with pytest.raises(ApprovalRetryFailedError):
            await asyncio.wait_for(task, timeout=5)

        assert manager.call_tool.await_count == 2
        assert approval_tool.get_pending() == []

    @pytest.mark.asyncio
    async def test_retry_side_generic_mcp_error_fails_closed(self, context):
        """403/grant-mismatch surface as non-approval MCP errors; the retry must not loop."""
        approval_tool = ApprovalAgentTool(timeout_seconds=5)
        manager = _fake_manager(
            approval_tool=approval_tool,
            side_effect=[
                _gate_error("read_file"),
                MCPError(-32603, "Server returned an error response", data=None),
            ],
        )
        tool = MCPAgentTool(_stub_tool("read_file"), manager)

        task = asyncio.create_task(tool.execute({}, context))
        request_id = await _await_pending(approval_tool)
        assert approval_tool.resolve_approval_status(request_id, True) == ("accepted", True)

        with pytest.raises(ApprovalRetryFailedError):
            await asyncio.wait_for(task, timeout=5)

        assert manager.call_tool.await_count == 2

    @pytest.mark.asyncio
    async def test_gate_retry_path_publishes_no_local_approval_event(self):
        """闸门路径下 Agent 不发布任何本地审批事件（sink 保持空）。"""
        approval_tool = ApprovalAgentTool(timeout_seconds=5)
        context, published = _publishing_context("session-gate-only")
        calls: list[dict[str, str]] = []

        async def _call(name, arguments, headers):
            calls.append(headers)
            if len(calls) == 1:
                raise _gate_error("write_file")
            return _tool_result("write-ok")

        manager = _fake_manager(approval_tool=approval_tool)
        manager.call_tool = AsyncMock(side_effect=_call)
        tool = MCPAgentTool(_stub_tool("write_file"), manager)

        task = asyncio.create_task(tool.execute({"path": "a.md", "content": "x"}, context))
        cp_request_id = await _await_pending(approval_tool)
        assert approval_tool.resolve_approval_status(cp_request_id, True) == ("accepted", True)

        result = await asyncio.wait_for(task, timeout=5)

        assert "write-ok" in result["content"]
        assert len(calls) == 2
        assert APPROVAL_GRANT_HEADER not in calls[0]
        assert calls[1][APPROVAL_GRANT_HEADER] == cp_request_id
        assert published == [], "审批由 CP 闸门唯一触发，Agent 不得发布本地审批事件"

    @pytest.mark.asyncio
    @pytest.mark.parametrize(
        "overrides",
        [
            {"approvalRequestId": None},
            {"approvalRequestId": "bad id!"},
            {"approvalRequestId": "x" * 200},
            {"expiresAt": None},
            {"expiresAt": "not-a-timestamp"},
            {"tool": "write_file"},
            {"retryHeader": "X-Other-Header"},
            {"status": 403},
        ],
    )
    async def test_gate_409_malformed_signal_fails_closed_without_state(self, context, overrides):
        approval_tool = ApprovalAgentTool(timeout_seconds=5)
        manager = _fake_manager(approval_tool=approval_tool)
        problem_overrides = dict(overrides)
        signal_tool = problem_overrides.pop("tool", "read_file")
        manager.call_tool = AsyncMock(side_effect=_gate_error(signal_tool, **problem_overrides))
        tool = MCPAgentTool(_stub_tool("read_file"), manager)

        with pytest.raises(ApprovalProtocolError):
            await asyncio.wait_for(tool.execute({}, context), timeout=5)

        assert manager.call_tool.await_count == 1
        assert approval_tool.coordinator.pending_requests == {}
        assert approval_tool.coordinator.pending_payloads == {}

    @pytest.mark.asyncio
    async def test_gate_409_without_structured_payload_fails_closed(self, context):
        approval_tool = ApprovalAgentTool(timeout_seconds=5)
        manager = _fake_manager(approval_tool=approval_tool)
        manager.call_tool = AsyncMock(side_effect=MCPError(-32003, "APPROVAL_REQUIRED", data=None))
        tool = MCPAgentTool(_stub_tool("read_file"), manager)

        with pytest.raises(ApprovalProtocolError):
            await asyncio.wait_for(tool.execute({}, context), timeout=5)

        assert manager.call_tool.await_count == 1
        assert approval_tool.coordinator.pending_requests == {}

    @pytest.mark.asyncio
    async def test_unknown_mcp_error_keeps_legacy_tool_error(self, context):
        """When CP answers with the problem+json 409 (no durable row), the SDK
        synthesizes a generic -32603 with no data; the Agent must not wait or retry."""
        approval_tool = ApprovalAgentTool(timeout_seconds=5)
        manager = _fake_manager(approval_tool=approval_tool)
        manager.call_tool = AsyncMock(side_effect=MCPError(-32603, "Server returned an error response", data=None))
        tool = MCPAgentTool(_stub_tool("read_file"), manager)

        result = await asyncio.wait_for(tool.execute({}, context), timeout=5)

        assert result["content"].startswith("Tool error:")
        assert manager.call_tool.await_count == 1
        assert approval_tool.coordinator.pending_requests == {}

    @pytest.mark.asyncio
    async def test_gate_wait_cancellation_cleans_pending(self, context):
        approval_tool = ApprovalAgentTool(timeout_seconds=5)
        manager = _fake_manager(approval_tool=approval_tool)
        manager.call_tool = AsyncMock(side_effect=_gate_error("read_file"))
        tool = MCPAgentTool(_stub_tool("read_file"), manager)

        task = asyncio.create_task(tool.execute({}, context))
        request_id = await _await_pending(approval_tool)
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task

        assert approval_tool.coordinator.pending_requests == {}
        assert approval_tool.coordinator.pending_payloads == {}
        assert approval_tool.resolve_approval_status(request_id, True) == ("not_found", None)

    @pytest.mark.asyncio
    async def test_gate_paths_never_log_raw_arguments_or_bodies(self, context, log_sink):
        secret = "TOP-SECRET-MARKER"
        approval_tool = ApprovalAgentTool(timeout_seconds=5)
        calls: list[dict[str, str]] = []

        async def _call(name, arguments, headers):
            calls.append(headers)
            if len(calls) == 1:
                raise _gate_error("read_file", rawArguments={"content": secret})
            return _tool_result("gate-ok")

        manager = _fake_manager(approval_tool=approval_tool)
        manager.call_tool = AsyncMock(side_effect=_call)
        tool = MCPAgentTool(_stub_tool("read_file"), manager)

        task = asyncio.create_task(tool.execute({"path": "a.md", "content": secret}, context))
        request_id = await _await_pending(approval_tool)
        assert approval_tool.resolve_approval_status(request_id, True) == ("accepted", True)
        await asyncio.wait_for(task, timeout=5)

        text = "\n".join(log_sink)
        assert secret not in text
        # Positive control: the safe identifier is logged for cross-hop tracing.
        assert "approvalRequestId=apr-00000001" in text

    @pytest.mark.asyncio
    async def test_malformed_signal_error_message_never_echoes_payload(self, context, log_sink):
        secret = "TOP-SECRET-MARKER"
        approval_tool = ApprovalAgentTool(timeout_seconds=5)
        manager = _fake_manager(approval_tool=approval_tool)
        manager.call_tool = AsyncMock(
            side_effect=_gate_error("read_file", approvalRequestId=None, rawArguments={"content": secret})
        )
        tool = MCPAgentTool(_stub_tool("read_file"), manager)

        with pytest.raises(ApprovalProtocolError) as error:
            await asyncio.wait_for(tool.execute({}, context), timeout=5)

        assert secret not in str(error.value)
        assert secret not in "\n".join(log_sink)


class TestApprovalGateClassifier:
    def test_returns_none_for_unrelated_failures(self):
        assert classify_approval_gate_failure(RuntimeError("boom"), "read_file") is None
        assert classify_approval_gate_failure(TimeoutError("slow"), "read_file") is None
        other_code = MCPError(-32002, "FORBIDDEN", data={"status": 403, "code": "FORBIDDEN"})
        assert classify_approval_gate_failure(other_code, "read_file") is None
        generic = MCPError(-32603, "Server returned an error response", data=None)
        assert classify_approval_gate_failure(generic, "read_file") is None

    def test_parses_nested_and_string_payloads(self):
        problem = _gate_problem("read_file")
        wrapped = MCPError(-32001, "APPROVAL_REQUIRED", data={"error": {"data": problem}})
        signal = classify_approval_gate_failure(wrapped, "read_file")
        assert signal is not None
        assert signal.request_id == "apr-00000001"
        assert signal.tool == "read_file"
        assert signal.expires_at.tzinfo is not None

        as_string = MCPError(-32001, "APPROVAL_REQUIRED", data=json.dumps(problem))
        assert classify_approval_gate_failure(as_string, "read_file").request_id == "apr-00000001"

    def test_missing_request_id_fails_closed(self):
        exc = _gate_error("read_file", approvalRequestId="")
        with pytest.raises(ApprovalProtocolError, match="approvalRequestId"):
            classify_approval_gate_failure(exc, "read_file")
