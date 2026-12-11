import asyncio
import warnings
from collections.abc import Callable
from typing import Any

from fastmcp import Client
from fastmcp.client.transports import StreamableHttpTransport
from langchain_core._api import LangChainBetaWarning
from langchain_core.tools import BaseTool
from loguru import logger

from xihe_agent.adapters.approval_tool import (
    ApprovalAgentTool,
    ApprovalTerminalError,
)
from xihe_agent.adapters.checkpoint_safe_tools import schema_for_tool
from xihe_agent.adapters.mcp_wait import (
    _APPROVAL_PROBLEM_WRAPPER_KEYS,  # noqa: F401  re-exported
    _CHECKPOINT_RESUME_FIXTURE_SCHEMA,
    _JOB_SCOPED_TOOLS,  # noqa: F401  re-exported
    APPROVAL_GRANT_HEADER,  # noqa: F401  re-exported
    APPROVAL_REQUIRED_CODE,  # noqa: F401  re-exported
    DEFAULT_MAX_RETRIES,
    DEFAULT_RETRY_INTERVAL,
    DISCOVERY_READ_TIMEOUT_S,
    PER_CALL_TIMEOUT_HEADER,  # noqa: F401  re-exported
    SESSION_READ_HANG_BACKSTOP_S,
    STATELESS_PROTOCOL_VERSION,
    ApprovalGateSignal,  # noqa: F401  re-exported
    MCPAgentToolWaitMixin,
    ToolWait,  # noqa: F401  re-exported
    _approval_problem_from_data,  # noqa: F401  re-exported
    _checkpoint_resume_fixture_enabled,
    _context_headers,
    _env_override,  # noqa: F401  re-exported
    _internal_httpx_client_factory,
    _mcp_error_from,  # noqa: F401  re-exported
    _parse_timeout_s,  # noqa: F401  re-exported
    _per_call_timeout_header,  # noqa: F401  re-exported
    _refresh_default_timeout,
    _resolve_tool_wait,
    _result_refusal_code,
    _result_text,
    classify_approval_gate_failure,  # noqa: F401  re-exported
)
from xihe_agent.interfaces.context import AgentContext
from xihe_agent.interfaces.tool import (
    BaseAgentTool,
    ToolSpec,
)
from xihe_agent.interfaces.tool_entity_refs import (
    TOOL_RESULT_ENTITY_REFS_KEY,
    merge_entity_refs,
    normalize_entity_refs,
)

# PLAN-0308 M1: the effective default is resolved in the module that owns the
# wait policy (`mcp_wait`); the name is re-materialised here because
# `tests/unit/test_mcp_timeout_parse.py` reloads THIS module and expects the
# default to follow the environment at reload time.
DEFAULT_MCP_TOOL_TIMEOUT_S: float = _refresh_default_timeout()

# PLAN-0308 M2（决策 #34）：客户端栈迁移到 `langchain[mcp]`（fastmcp 4.x + mcp 2.x）。
# `langchain.mcp` 处于 beta（导入时发一次 LangChainBetaWarning），本模块按路线 C
# 有意采用该命名空间，导入期抑制该警告。
with warnings.catch_warnings():
    warnings.simplefilter("ignore", LangChainBetaWarning)
    from langchain.mcp import as_langchain_tool

# 目标协议世代：2026-07-28（无会话/每请求独立信封）。CP 出站已固定声明该版本
# （决策 #34），Runtime rmcp 全版本支持；客户端以版本串直接采纳、免 server/discover 探测。
# Local MCP (CP→Runtime) must return in seconds; a stuck POST is a bug, and the
# authoritative per-call bound is `asyncio.wait_for` in MCPAgentTool (see spec S2).
# PLAN-0308 M1（spec S1/S2）：本模块只做三条判断，不做任何计算——
# 下发值性质为 per-call → 用下发值（压过本模块 ENV）；
# 否则本模块 ENV 显式 → 用 ENV；
# 否则用下发值；都没有 → 代码默认。
# 权威等待界由 `asyncio.wait_for` 承担；传输层读超时显式设为挂死兜底
# （3600s，位于所有逻辑授权值之外），避免 SDK 默认值抢先于授权值
# （T3.1：fastmcp 不传 timeout 时 SDK 默认 read=300s，会被误当"无限"）。
# 发现/初始化路径不经 wait_for 包裹（持锁、非逐调用），单独用短界，
# 避免兜底把发现挂死窗口从 300s 放大到 3600s（评审修复）。
# The fake remote MCP fixture exposes this deliberately tiny result only in
# the isolated PLAN-0510 checkpoint-resume Host lane. It is not a production
# tool registration and must never make arbitrary MCP output checkpointable.
# PLAN-0308 M1 T1.9（决策 #27/#28）：调用方 → CP 的 per-call 入站头。
# CP 下发原始 per-call 值（run payload 的 `toolTimeouts`），Agent 随对应工具调用携带；
# 值只由 CP 计算/校验，本模块不改写。CP 校验后以出站头 X-Xihe-Tool-Timeout-S/-Origin 转发 Runtime。
# PLAN-0337 M2：审批触发权归 CP。本模块**不再持有**需审批工具的本地清单，也不做任何
# 前置判定——工具分类与「是否需要人工确认」的唯一权威是 CP（`ToolFaceRegistry` + 闸门）。
# 首个调用直达 CP 闸门；闸门以 409 APPROVAL_REQUIRED 返回时由 `_retry_after_gate` 处理。


# PLAN-0328 T1.9（post-gate）：CP MCP 闸门对无有效 grant 的 ASK 返回 HTTP 409，
# 其 RFC 9457 扩展必须以 JSON-RPC error.data 形态到达本模块（fastmcp 4.x/mcp 2.x
# 传输层会丢弃非 JSON-RPC 错误体并合成为通用 -32603；这不是本模块可调整的）。
# 本模块只消费安全扩展（requestId/tool/expiresAt），永不记录错误体或工具参数原文。
class MCPAgentTool(MCPAgentToolWaitMixin, BaseAgentTool):
    """A discovered MCP tool; executes through a per-call fastmcp `Client`.

    PLAN-0308 决策 #34：`langchain.mcp` 不提供逐调用头通道（transport 头仅在
    构造期静态注入），而审批 grant / per-call 超时 / 运行上下文头必须随调用变化，
    因此执行路径改用「逐调用构造短生命周期 Client（携带当期头集合）」；发现期
    的 LangChain 工具仅保留给 registry/supervisor 直连路径（`base_tool`）。
    """

    def __init__(self, tool: BaseTool, manager: "MCPClientManager") -> None:
        self._tool = tool
        self._manager = manager

    @property
    def base_tool(self) -> BaseTool:
        """Return the LangChain tool for LangGraph adapters (registry/supervisor path)."""
        return self._tool

    async def execute(self, input: dict[str, Any], context: AgentContext) -> dict[str, Any]:
        started = asyncio.get_running_loop().time()
        try:
            payload = dict(input)
            # Workspace-relative paths only: models often send "/file.md".
            for key in ("path", "file_path"):
                val = payload.get(key)
                if isinstance(val, str) and val.startswith("/") and not val.startswith("//") and ".." not in val:
                    payload[key] = val[1:]
            headers = _context_headers(context, self._tool.name, payload)
            # PLAN-0337 M2：单一派发路径。是否弹窗由 CP 闸门判定；本模块不预判、不预取 grant，
            # 仅在闸门返回 409 APPROVAL_REQUIRED 时等待决定并携 grant 重试一次（_retry_after_gate）。
            # PLAN-0308 M1：等待值由 CP 计算（含余量与冷启动增量），本模块只执行；
            # T1.8：toolCallId 与 CP/Runtime 共用，超时可跨三层串时间线（spec S5.1）。
            wait = _resolve_tool_wait(self._tool.name, context)
            logger.info(
                "[LIFECYCLE] service=agent event=mcp_tool_wait tool={} toolCallId={}"
                + " waitS={} source={} valueOrigin={}",
                self._tool.name,
                wait.tool_call_id or "-",
                wait.seconds,
                wait.source,
                wait.value_origin or "",
            )
            result = await self._dispatch(payload, headers, context, wait)
            elapsed_ms = int((asyncio.get_running_loop().time() - started) * 1000)
            content = _result_text(result)
            refusal_code = _result_refusal_code(result)
            is_error = bool(getattr(result, "is_error", False))
            structured = getattr(result, "structured_content", None)
            entity_refs = merge_entity_refs(
                normalize_entity_refs(
                    structured,
                    tool_name=self._tool.name,
                    workspace_id=context.metadata.get("workspaceId"),
                ),
                normalize_entity_refs(
                    content,
                    tool_name=self._tool.name,
                    workspace_id=context.metadata.get("workspaceId"),
                ),
            )
            wait = _resolve_tool_wait(self._tool.name, context)
            # 下游（CP/Runtime）返回的错误以 "Tool error:" 前缀透传（与 CP 操作记录同一约定）：
            # 该跳未到界，只转发下游结论 → origin=downstream（spec S5.1 规则 2）。
            downstream_error = content.startswith("Tool error:")
            logger.info(
                "[LIFECYCLE] service=agent event=mcp_tool_ok tool={} toolCallId={} elapsedMs={} outcome={} origin={}",
                self._tool.name,
                wait.tool_call_id or "-",
                elapsed_ms,
                "error" if downstream_error else "ok",
                "downstream" if downstream_error else "-",
            )
            # PLAN-0649 M1 (spec §1): `is_error` is the protocol field, not a text
            # heuristic — the adapter turns it into the authoritative card status;
            # `refusal_code` is the shape-checked CP verdict. Both are additive
            # keys; `content` (the withheld/withheld-plus-text wire form) is
            # unchanged.
            outcome: dict[str, Any] = {"content": content}
            if is_error:
                outcome["is_error"] = True
            if refusal_code is not None:
                outcome["refusal_code"] = refusal_code
            if entity_refs:
                outcome[TOOL_RESULT_ENTITY_REFS_KEY] = entity_refs
            return outcome
        except ApprovalTerminalError:
            raise
        except TimeoutError:
            elapsed_ms = int((asyncio.get_running_loop().time() - started) * 1000)
            timed_out = _resolve_tool_wait(self._tool.name, context)
            logger.error(
                "[LIFECYCLE] service=agent event=mcp_tool_timeout tool={} {} elapsedMs={}",
                self._tool.name,
                timed_out.timeout_signature(),
                elapsed_ms,
            )
            return {
                "content": (
                    f"Tool error: MCP tool '{self._tool.name}' timed out after "
                    f"{timed_out.seconds:.0f}s ({timed_out.timeout_signature()})."
                ),
                # PLAN-0649 M1: a local failure is still a failed call, but it is
                # never a CP refusal — no `refusal_code` (spec §2 I2).
                "is_error": True,
            }
        except Exception as e:
            logger.warning("MCP tool {} failed: {}", self._tool.name, e)
            return {"content": f"Tool error: {e}", "is_error": True}

    @property
    def spec(self) -> ToolSpec:
        args_schema = self._tool.args_schema
        if isinstance(args_schema, dict):
            input_schema = args_schema
        elif args_schema:
            if hasattr(args_schema, "model_json_schema"):
                input_schema = args_schema.model_json_schema()
            else:
                # pydantic v1-compatible fastmcp tools expose only .schema().
                input_schema = args_schema.schema()
        else:
            input_schema = {}
        checkpoint_safe_schema = (
            _CHECKPOINT_RESUME_FIXTURE_SCHEMA
            if self._tool.name == "remote_mutate" and _checkpoint_resume_fixture_enabled()
            else schema_for_tool(self._tool.name)
        )
        return ToolSpec(
            name=self._tool.name,
            description=self._tool.description or "",
            input_schema=input_schema,
            checkpoint_safe_schema=checkpoint_safe_schema,
            requires_originating_tool_call_id=True,
        )


class MCPClientManager:
    def __init__(
        self,
        cp_url: str,
        server_name: str = "cp",
        workspace_id: str | None = None,
        approval_tool: ApprovalAgentTool | None = None,
        retry_interval: float = DEFAULT_RETRY_INTERVAL,
        max_retries: float = DEFAULT_MAX_RETRIES,
        on_use: Callable[[], None] | None = None,
    ):
        self.cp_url = cp_url
        self.server_name = server_name
        self.workspace_id = workspace_id
        self.approval_tool = approval_tool
        self.retry_interval = retry_interval
        self.max_retries = max_retries
        # PLAN-0588 §3.4: the shard registry touches `last_used` on every tool
        # call so a hot shard is never reclaimed by the idle TTL mid-run.
        self._on_use = on_use
        self._discovery_client: Client | None = None
        self._tools: list[BaseAgentTool] = []
        self._initialized = False
        self._lock = asyncio.Lock()

    @property
    def tools(self) -> list[BaseAgentTool]:
        return self._tools

    @property
    def initialized(self) -> bool:
        return self._initialized

    def _static_headers(self) -> dict[str, str]:
        headers: dict[str, str] = {}
        if self.workspace_id:
            headers["X-Workspace-Id"] = self.workspace_id
        return headers

    def request_headers(self, dynamic: dict[str, str]) -> dict[str, str]:
        """静态头（workspace/服务鉴权）+ 逐调用动态头的合并结果。"""
        return {**self._static_headers(), **dynamic}

    def new_client(self, headers: dict[str, str], timeout: float = SESSION_READ_HANG_BACKSTOP_S) -> Client:
        """构造一个携带指定头集合的 fastmcp 客户端（跨调用不复用，见决策 #34）。

        `timeout` = 传输层读超时兜底：逐调用路径用 3600s（位于授权值之外）；
        发现/初始化路径传 {@link DISCOVERY_READ_TIMEOUT_S}（短界，防持锁挂死）。
        """
        transport = StreamableHttpTransport(
            self.cp_url,
            headers=headers,
            httpx_client_factory=_internal_httpx_client_factory,
        )
        return Client(
            transport,
            name=self.server_name,
            mode=STATELESS_PROTOCOL_VERSION,
            timeout=timeout,
        )

    async def call_tool(self, name: str, arguments: dict[str, Any], headers: dict[str, str]) -> Any:
        """逐调用执行 tools/call：短生命周期 Client + 当期头集合（静态头在此合并）。

        `raise_on_error=False` 保留 `isError` 结果供上层归因（downstream 分类），
        与迁移前 langchain-mcp-adapters 的处置口径一致（spec S5.1）。
        """
        merged = self.request_headers(headers)
        if self._on_use is not None:
            # PLAN-0588 §3.4: tool calls keep the shard's `last_used` fresh.
            self._on_use()
        async with self.new_client(merged) as client:
            return await client.call_tool(name, arguments, raise_on_error=False)

    async def initialize(
        self,
        workspace_id: str | None = None,
        headers: dict[str, str] | None = None,
    ) -> None:
        async with self._lock:
            if self._initialized:
                if workspace_id and workspace_id != self.workspace_id:
                    raise ValueError("MCP client is already initialized for another workspace")
                return
            if workspace_id:
                self.workspace_id = workspace_id
            if not self.workspace_id:
                raise ValueError("XIHE_WORKSPACE_ID is required for MCP initialization")
            discovery_headers = self.request_headers(headers or {})
            discovery = self.new_client(discovery_headers, timeout=DISCOVERY_READ_TIMEOUT_S)
            async with discovery:
                raw_tools = await discovery.list_tools()
                lc_tools = [await as_langchain_tool(tool, discovery) for tool in raw_tools]
            self._discovery_client = discovery
            self._tools = [MCPAgentTool(tool, self) for tool in lc_tools]
            self._initialized = True
            logger.info(
                "MCP initialized: {} tools from {}",
                len(self._tools),
                [t.spec.name for t in self._tools],
            )

    async def discover_for_run(self, headers: dict[str, str], workspace_id: str | None = None) -> list[BaseAgentTool]:
        """Discover the catalog with this Run's identity, without caching it on the shard.

        A workspace shard is shared by many Sessions; its unscoped discovery cannot be the
        Run's effective tool set. This call sends `X-Session-Id` / `X-Chat-Run-Id` so CP applies
        the frozen grant before returning schemas, and returns a fresh, Run-local table.
        """
        if workspace_id:
            self.workspace_id = workspace_id
        if not self.workspace_id:
            raise ValueError("XIHE_WORKSPACE_ID is required for MCP discovery")
        merged = self.request_headers(headers)
        discovery = self.new_client(merged, timeout=DISCOVERY_READ_TIMEOUT_S)
        async with discovery:
            raw_tools = await discovery.list_tools()
            logger.info(
                "[LIFECYCLE] service=agent event=mcp_run_catalog runHeaders={} tools={}",
                ",".join(sorted(merged)),
                [getattr(tool, "name", None) for tool in raw_tools],
            )
            lc_tools = [await as_langchain_tool(tool, discovery) for tool in raw_tools]
        return [MCPAgentTool(tool, self) for tool in lc_tools]

    async def reinitialize(self, headers: dict[str, str] | None = None) -> None:
        async with self._lock:
            self._initialized = False
            self._discovery_client = None
            self._tools = []
        await self.initialize(headers=headers)

    async def ensure_ready(self) -> None:
        attempt = 0
        max_retries = self.max_retries if self.max_retries > 0 else 5
        backoff = self.retry_interval
        max_backoff = 30.0
        while True:
            try:
                await self.initialize()
                logger.info(
                    "[LIFECYCLE] service=agent event=mcp_init_ok toolsCount={} attempt={}",
                    len(self._tools),
                    attempt + 1,
                )
                return
            except Exception as exc:
                attempt += 1
                if attempt > max_retries:
                    logger.warning(
                        "[LIFECYCLE] service=agent event=mcp_giving_up maxRetries={} lastError={}", max_retries, exc
                    )
                    return
                logger.warning(
                    "[LIFECYCLE] service=agent event=mcp_init_failed error={} attempt={}/{} retryIn={:.1f}s",
                    exc,
                    attempt,
                    max_retries,
                    backoff,
                )
                await asyncio.sleep(backoff)
                backoff = min(backoff * 2, max_backoff)
