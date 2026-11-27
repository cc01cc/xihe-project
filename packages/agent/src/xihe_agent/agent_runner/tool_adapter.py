"""LangChain tool adapter + shared CP event helpers.

PLAN-0473 M1 (spec/agent-module-boundaries.md): `LCToolAdapter`, its
tool-schema/jit/diagnostics helpers, and the shared CP event write helpers
(D5 writer gate, bounded preview, run correlation, append-failure ledger)
moved out of `langgraph_runner.py` so registry/supervisor no longer import
runner-private symbols and the runner imports tool_adapter one-way.
Behavior moved verbatim; wire shapes stay byte-identical.
"""

import json
from typing import Any, Literal
from uuid import uuid4

from langchain_core.callbacks import AsyncCallbackManagerForToolRun
from langchain_core.messages import ToolMessage
from langchain_core.tools import BaseTool, ToolException
from loguru import logger

from xihe_agent.adapters.approval_tool import ApprovalTerminalError
from xihe_agent.agent_runner.checkpoint_resume_failpoint import pause_if_armed
from xihe_agent.agent_runner.credential_handoff import (
    CredentialHandoffError,
    RunScopedCredentialHandoff,
)
from xihe_agent.agent_runner.tool_adapter_support import (
    _JSON_SCHEMA_TYPES,  # noqa: F401  re-exported
    EVENT_STORE_FAILURES_KEY,  # noqa: F401  re-exported
    EVENT_WRITER_V2_ENV,  # noqa: F401  re-exported
    UNTRUSTED_CLOSE,  # noqa: F401  re-exported
    UNTRUSTED_OPEN,  # noqa: F401  re-exported
    LCToolAdapterSupport,
    _build_args_schema,
    _command_text,  # noqa: F401  re-exported
    _nested_agents_client,  # noqa: F401  re-exported
    _nested_agents_rules,
    _normalize_touched_path,  # noqa: F401  re-exported
    _python_type,  # noqa: F401  re-exported
    _raise_if_event_store_failed,  # noqa: F401  re-exported
    _record_event_store_failure,  # noqa: F401  re-exported
    _run_correlation,  # noqa: F401  re-exported
    _tool_event_payload,  # noqa: F401  re-exported
    build_tool_event_result,  # noqa: F401  re-exported
    event_writer_v2_enabled,  # noqa: F401  re-exported
    wrap_untrusted_tool_output,
)
from xihe_agent.agent_runner.tool_preview import (
    COMMAND_STDERR_PREVIEW_CHARS,
    COMMAND_STDOUT_PREVIEW_CHARS,
    RESULT_PREVIEW_LIMIT,
    bound_tool_preview,
)
from xihe_agent.context.diagnostics import (
    TOP_N as DIAGNOSTICS_TOP_N,
)
from xihe_agent.context.diagnostics import (
    Confidence,
    extract_command_result,
    extract_diagnostics,
    format_diagnostics_block,
    get_diagnostics_ledger,
    make_bundle,
    sort_diagnostics,
    truncate_middle,
)
from xihe_agent.context.loop_detection import LOOP_WINDOW_KEY, NO_PROGRESS_SIGNAL_KEY, LoopObservationWindow
from xihe_agent.interfaces.context import AgentContext
from xihe_agent.interfaces.event_store import EventStore
from xihe_agent.interfaces.tool import (
    ACQUIRE_CREDENTIAL_TOOL_NAME,
    CHECKPOINT_SAFE_OUTPUT_PREFIX,
    CHECKPOINT_SAFE_OUTPUT_SCHEMA_KEY,
    CHECKPOINT_SAFE_OUTPUT_SUFFIX,
    CREDENTIAL_DELIVERED_PLACEHOLDER,
    CREDENTIAL_HANDOFF_REQUIRED_KEY,
    TOOL_RESULT_REFUSAL_CODE_KEY,
    TOOL_RESULT_STATUS_KEY,
    BaseAgentTool,
    normalize_tool_refusal_code,
    project_tool_result_for_presentation,
    strict_json_loads,
)

__all__ = [
    "COMMAND_STDERR_PREVIEW_CHARS",
    "COMMAND_STDOUT_PREVIEW_CHARS",
    "EVENT_STORE_FAILURES_KEY",
    "EVENT_WRITER_V2_ENV",
    "LCToolAdapter",
    "RESULT_PREVIEW_LIMIT",
    "wrap_untrusted_tool_output",
    "bound_tool_preview",
    "build_tool_event_result",
    "event_writer_v2_enabled",
    "_build_args_schema",
]

# PLAN-0410 T2.3: per-run ledger of required EventStore append failures kept on
# the run's AgentContext.metadata (not a wire field; never sent back to CP).
# PLAN-0381 T1.2 / D5 writer gate (contract: evidence/m1-contract.md §1).
# Default OFF = legacy-compatible payloads byte-for-byte; rollout opens the
# gate only after readers are deployed (reader-first), closes it before rollback.
class LCToolAdapter(LCToolAdapterSupport, BaseTool):
    """Wraps a `BaseAgentTool` so LangGraph can invoke it."""

    # PLAN-0342 T1.2 / decision #10: structured diagnostics travel on the
    # ToolMessage artifact channel (never on the model wire); pydantic requires
    # the annotated override of the inherited field.
    response_format: Literal["content", "content_and_artifact"] = "content_and_artifact"

    def _build_diagnostics(
        self,
        parsed: tuple[str, str, int] | None,
        kwargs: dict[str, Any],
    ) -> dict[str, Any] | None:
        """PLAN-0342 T1.1/T1.3/T1.4: L0/L2 bundle, or ``None`` when untriggered.

        Only a non-zero, parseable command result yields a bundle; a miss
        degenerates to an empty-item bundle with ``confidence: low`` (L2)
        instead of guessing. A parsed zero exit records an observed clean pass
        so a later reappearance re-injects (decision #3 regression signal).
        """
        # Kept on the concrete class (not the mixin) so tests can monkeypatch the
        # module-level `extract_diagnostics` seam that this body resolves.
        if parsed is None:
            return None
        stdout, stderr, exit_code = parsed
        session_id = self._context.aggregate_id or "-"
        if exit_code == 0:
            get_diagnostics_ledger().new_items(session_id, [])
            return None
        items = extract_diagnostics(stdout, stderr, exit_code, command=_command_text(kwargs))
        new_items = get_diagnostics_ledger().new_items(session_id, items)
        confidence: Confidence = "high" if items else "low"
        bundle = make_bundle(sort_diagnostics(new_items)[:DIAGNOSTICS_TOP_N], len(new_items), confidence)
        logger.debug(
            "diagnostics: exitCode={} parsed={} new={} attached={}",
            exit_code,
            len(items),
            len(new_items),
            len(bundle["items"]),
        )
        return bundle

    def _parse_input(
        self, tool_input: str | dict[str, Any], tool_call_id: str | None
    ) -> str | dict[str, Any]:
        # Lives on the concrete class, not on the mixin: the `super()` below must
        # resolve to LangChain's BaseTool, which is this class's own base.
        safe_schema = self._tool.spec.checkpoint_safe_schema
        if safe_schema is None:
            return super()._parse_input(tool_input, tool_call_id)
        # String input is unreachable via the production graph: api_sender._call requires object args.
        try:
            safe_schema.project_input(tool_input)
        except (TypeError, ValueError):
            raise ToolException("INVALID_TOOL_ARGUMENTS") from None
        provided = set(tool_input) if isinstance(tool_input, dict) else set()
        parsed = super()._parse_input(tool_input, tool_call_id)
        if isinstance(parsed, dict):
            return {key: value for key, value in parsed.items() if key in provided or key == "tool_call_id"}
        return parsed

    def __init__(
        self,
        tool: BaseAgentTool,
        context: AgentContext,
        event_store: EventStore | None,
        credential_handoff: RunScopedCredentialHandoff | None = None,
    ):
        super().__init__(
            name=tool.spec.name,
            description=tool.spec.description,
            args_schema=_build_args_schema(tool.spec),
            handle_tool_error=bool(tool.spec.checkpoint_safe_schema),
        )
        self._tool = tool
        self._context = context
        self._event_store = event_store
        self._credential_handoff = credential_handoff

    async def _arun(
        self,
        run_manager: AsyncCallbackManagerForToolRun | None = None,
        **kwargs: Any,
    ) -> tuple[str | ToolMessage, dict[str, Any] | None]:
        """Execute the tool; return ``(content, artifact)``.

        PLAN-0342 T1.2: a failed, parseable command result yields a diagnostics
        bundle that is attached to the durable ``tool.result`` payload and the
        ToolMessage artifact; the formatted block (when there are items) and the
        middle-truncated raw output stay inside the untrusted envelope.
        """
        # Share LangChain's tool-run identity with SSE start/end and the CP MCP header.
        tool_spec = self._tool.spec
        credential_tool = tool_spec.name == ACQUIRE_CREDENTIAL_TOOL_NAME
        safe_schema = tool_spec.checkpoint_safe_schema
        needs_originating_id = (
            credential_tool or safe_schema is not None or tool_spec.requires_originating_tool_call_id
        )
        originating_tool_call_id = kwargs.pop("tool_call_id", None) if needs_originating_id else None
        if needs_originating_id and (
            not isinstance(originating_tool_call_id, str)
            or not originating_tool_call_id
            or len(originating_tool_call_id) > 128
            or "\x00" in originating_tool_call_id
        ):
            if credential_tool:
                raise CredentialHandoffError("Credential handoff is unavailable")
            raise ValueError("Originating tool call identity is invalid")
        if credential_tool and self._credential_handoff is None:
            raise CredentialHandoffError("Credential handoff is unavailable")
        if safe_schema is not None:
            try:
                kwargs = safe_schema.project_input(kwargs)
            except (TypeError, ValueError):
                # task-113: the parse-time guard above validates the raw model
                # arguments; this one catches a value injected between parse and
                # dispatch (the pre-task-143 ask_user crash: the framework filled
                # an omitted optional field with None). A model-argument problem
                # must surface as a structured tool error, never as a stream-fatal
                # exception that turns the Run into AGENT_STREAM_FAILED.
                raise ToolException("INVALID_TOOL_ARGUMENTS") from None
        # Keep the LangChain execution id for event/MCP telemetry; it is not
        # the model's originating tool_call_id used by the volatile handoff.
        call_id = str(run_manager.run_id) if run_manager is not None else str(uuid4())
        # Exact Host failpoint: the LangGraph model-step checkpoint already
        # contains the pending AI tool call, while no durable tool.called
        # event or external side effect has happened yet. Keep it before the
        # EventStore append so the checkpoint cursor still matches branch head.
        await pause_if_armed("before_tool_dispatch", tool_spec.name)
        await self._append_tool_called(call_id, kwargs)
        previous_tool_call_id = self._context.metadata.get("toolCallId")
        previous_originating_tool_call_id = self._context.metadata.get("originatingToolCallId")
        self._context.metadata["toolCallId"] = call_id
        if needs_originating_id:
            self._context.metadata["originatingToolCallId"] = originating_tool_call_id
        try:
            # PLAN-0493 T2.1: tier-1 admission before execution. Refuse closes
            # the durable pair with the hint text (Run keeps going); escalate
            # flips the metadata flag the runner reads to stop the stream.
            window = self._context.metadata.get(LOOP_WINDOW_KEY)
            pre_message = ""
            if isinstance(window, LoopObservationWindow):
                pre = window.pre_check(self._tool.spec.name, kwargs)
                if pre.level in ("refuse", "escalate"):
                    notice = pre.message or (
                        f"Run stopped: no progress detected ({pre.signal})."
                    )
                    if pre.level == "escalate":
                        self._context.metadata[NO_PROGRESS_SIGNAL_KEY] = pre.signal
                    await self._append_tool_result(
                        call_id,
                        CREDENTIAL_DELIVERED_PLACEHOLDER
                        if credential_tool
                        else project_tool_result_for_presentation(notice),
                        status="failed",
                    )
                    return wrap_untrusted_tool_output(notice), None
                pre_message = pre.message
            try:
                result = await self._tool.execute(kwargs, self._context)
                # Exact Host failpoint: CP/Runtime has completed the mutation,
                # but LangGraph has not received a ToolMessage and cannot have
                # checkpointed the result.
                await pause_if_armed("after_tool_dispatch", tool_spec.name)
            except ApprovalTerminalError:
                # PLAN-0381 T3.2 / m3-contract §1.1：审批终态走独立事件序列，
                # 不落 failed tool.result（已知边界，契约登记）。
                if isinstance(window, LoopObservationWindow):
                    window.record_result(
                        self._tool.spec.name,
                        kwargs,
                        ok=False,
                        error_key="approval_terminal",
                    )
                raise
            except Exception as exc:
                # T3.2 failed write path：先闭合 durable 事件对（有界 error
                # preview + status=failed），再原样 re-raise——缺果声明在下一轮
                # 会被回放成「run interrupted」，failed 被缺省读成 completed 都
                # 是伪造。append 自身失败只记日志，不吞原异常。
                if isinstance(window, LoopObservationWindow):
                    rec = window.record_result(
                        self._tool.spec.name,
                        kwargs,
                        ok=False,
                        error_key=type(exc).__name__,
                    )
                    if rec.level == "escalate":
                        self._context.metadata[NO_PROGRESS_SIGNAL_KEY] = rec.signal
                try:
                    await self._append_tool_result(
                        call_id,
                        CREDENTIAL_DELIVERED_PLACEHOLDER
                        if credential_tool
                        else project_tool_result_for_presentation("Tool execution failed"),
                        status="failed",
                    )
                except Exception:
                    logger.error(
                        "failed to close tool.result for failed callId={}",
                        call_id,
                        exc_info=True,
                    )
                # Do not let arbitrary exception text escape through graph logs
                # or SSE error details; the source exception may contain tool data.
                raise RuntimeError("Tool execution failed") from None
            content = result.get("content", result)
            if not isinstance(content, str):
                content = str(content)
            # PLAN-0649 M1 (spec §1/§2): the tool reports the protocol `is_error`
            # flag and CP's shape-checked `refusal_code`. Neither is derived from
            # the result text, and neither widens the body channel. `is True`
            # keeps a truthy string from being read as a failure flag.
            tool_error = isinstance(result, dict) and result.get("is_error") is True
            refusal_code = normalize_tool_refusal_code(
                result.get("refusal_code") if isinstance(result, dict) else None
            )

            parsed = extract_command_result(content)
            if credential_tool or safe_schema is not None:
                diagnostics = None
            else:
                try:
                    diagnostics = self._build_diagnostics(parsed, kwargs)
                except Exception as exc:  # diagnostics must never break the run
                    logger.warning(
                        "diagnostics extraction failed; continuing without bundle",
                        error=str(exc),
                        exc_info=True,
                    )
                    diagnostics = None
            safe_output = None
            safe_output_content = None
            if safe_schema is not None and diagnostics is None and not pre_message:
                try:
                    safe_output = safe_schema.project_output(strict_json_loads(content))
                    safe_output_content = json.dumps(
                        safe_output,
                        ensure_ascii=False,
                        sort_keys=True,
                        separators=(",", ":"),
                    )
                except (TypeError, ValueError):
                    # Never let malformed or duplicate-key JSON reach the model
                    # or durable ToolMessage. The generic result also ensures a
                    # failed schema check cannot echo the original content.
                    safe_output = None
                    safe_output_content = None
            safe_output_rejected = safe_schema is not None and safe_output_content is None
            safe_output_rejected_text = (
                "Tool result withheld: checkpoint-safe output validation failed."
            )
            # Only versioned, allowlisted outputs may cross a Run boundary.
            # The current Run still receives the existing bounded result below,
            # while the durable tool.result carries the bounded presentation
            # projection described next.
            preview_source = (
                safe_output_content
                if safe_schema is not None and safe_output_content is not None
                else safe_output_rejected_text
                if safe_output_rejected
                else content
            )
            preview, _preview_meta = bound_tool_preview(
                preview_source,
                parsed if safe_schema is None else None,
            )
            # PLAN-0497 T2.1: acquire_credential's delivered value stays in this
            # run's memory — the durable tool.result preview (the source for
            # history replay, UI projection and audit) carries only the fixed
            # placeholder, while the returned content below keeps the value for
            # the current model call.
            #
            # task-988: every other tool's durable result is an explicitly
            # marked, redacted, bounded presentation object. CP accepts the
            # marker only; legacy raw text stays withheld, so old records keep
            # their placeholder instead of suddenly surfacing a body. The
            # LangGraph checkpoint boundary is unchanged: the model wire payload
            # below still uses `preview` and no raw object is checkpointed.
            if credential_tool:
                durable_preview: Any = CREDENTIAL_DELIVERED_PLACEHOLDER
            else:
                durable_preview = project_tool_result_for_presentation(preview_source)
            # PLAN-0342 P2-4 → PLAN-0381 T2.3：48k middle truncation 保留为命令
            # 分支兜底（对 ≤4096 的 preview 恒 no-op）；非命令载荷同样只出
            # 有界 preview——`read_file` 等超限内容不再整段进模型。
            body = truncate_middle(preview) if parsed is not None and safe_schema is None else preview
            if diagnostics is not None and diagnostics["items"]:
                block = format_diagnostics_block(diagnostics["items"], diagnostics["total"])
                body = f"{body}\n{block}"
            wrapped = wrap_untrusted_tool_output(body)
            # PLAN-0627 M1 (D27-19 B′): path-local AGENTS.md rules ride the tool
            # result **tail**, outside the untrusted-tool-output envelope. The
            # durable tool.result payload appended above uses `durable_preview`
            # (raw tool output) and therefore never contains this block.
            nested_rules = await _nested_agents_rules(self._tool.spec.name, kwargs, self._context)
            text = f"{wrapped}\n{nested_rules}" if nested_rules else wrapped
            if pre_message:
                # PLAN-0493 T2.1 tier-1 warn: the hint rides along with the
                # executed result (the call runs; only the text is added).
                text = f"{text}\n{pre_message}"
            artifact = {"diagnostics": diagnostics} if diagnostics is not None else None
            if credential_tool:
                assert self._credential_handoff is not None
                assert isinstance(originating_tool_call_id, str)
                self._credential_handoff.store(originating_tool_call_id, text, secret_material=content)
                artifact = None

            await self._append_tool_result(
                call_id,
                durable_preview,
                diagnostics=diagnostics if credential_tool or safe_schema is not None else None,
                # PLAN-0649 M1 (spec §1): a refusal is a tool-level outcome, not a
                # Run failure (I4).
                # PLAN-0649 M2 (Lead 2026-11-03): the widening from "refusal only"
                # to **every** `is_error` — a failed tool call is failed whether or
                # not CP attached a code, so durable history and the card status stop
                # disagreeing. `refusalCode` stays the narrower signal (CP-decided
                # only). The pre-0649 payload set is a subset of today's: `status`
                # appears for plain errors too (legacy gate OFF writes it only when
                # it is not `completed`, which is exactly this case).
                status="failed" if (safe_output_rejected or tool_error or refusal_code) else "completed",
                refusal_code=refusal_code,
            )
            if isinstance(window, LoopObservationWindow):
                # Keep sensitive acquisition results out of even in-memory
                # observation records; other tools retain the original signal.
                rec = window.record_result(
                    self._tool.spec.name,
                    kwargs,
                    ok=not safe_output_rejected,
                    error_key="checkpoint_safe_schema" if safe_output_rejected else None,
                    result_text=(
                        CREDENTIAL_DELIVERED_PLACEHOLDER
                        if credential_tool
                        else safe_output_rejected_text
                        if safe_output_rejected
                        else preview_source
                    ),
                )
                if rec.level == "escalate":
                    self._context.metadata[NO_PROGRESS_SIGNAL_KEY] = rec.signal

            if credential_tool:
                return (
                    ToolMessage(
                        content=CREDENTIAL_DELIVERED_PLACEHOLDER,
                        tool_call_id=originating_tool_call_id,
                        name=ACQUIRE_CREDENTIAL_TOOL_NAME,
                        additional_kwargs={CREDENTIAL_HANDOFF_REQUIRED_KEY: True},
                        status="success",
                    ),
                    None,
                )
            if safe_output_rejected:
                return safe_output_rejected_text, None
            if (
                safe_schema is not None
                and safe_output is not None
                and not nested_rules
                and not diagnostics
                and not pre_message
            ):
                assert isinstance(originating_tool_call_id, str)
                return (
                    ToolMessage(
                        content=(
                            f"{CHECKPOINT_SAFE_OUTPUT_PREFIX}"
                            f"{safe_output_content}"
                            f"{CHECKPOINT_SAFE_OUTPUT_SUFFIX}"
                        ),
                        tool_call_id=originating_tool_call_id,
                        name=tool_spec.name,
                        additional_kwargs={CHECKPOINT_SAFE_OUTPUT_SCHEMA_KEY: safe_schema.version},
                        status="success",
                    ),
                    None,
                )
            if (tool_error or refusal_code) and isinstance(originating_tool_call_id, str):
                # PLAN-0649 M1 (spec §1): `on_tool_end` only ever sees this
                # ToolMessage's `additional_kwargs` once the body is replaced by
                # the placeholder, so the authoritative status and the refusal
                # code ride here. `content` is the same `text` the string path
                # would return, so the model wire stays byte-identical (I1).
                tool_metadata: dict[str, Any] = {
                    TOOL_RESULT_STATUS_KEY: "failed" if (tool_error or refusal_code) else "completed"
                }
                if refusal_code:
                    tool_metadata[TOOL_RESULT_REFUSAL_CODE_KEY] = refusal_code
                return (
                    ToolMessage(
                        content=text,
                        tool_call_id=originating_tool_call_id,
                        name=tool_spec.name,
                        additional_kwargs=tool_metadata,
                    ),
                    artifact,
                )
            return text, artifact
        finally:
            if previous_tool_call_id is None:
                self._context.metadata.pop("toolCallId", None)
            else:
                self._context.metadata["toolCallId"] = previous_tool_call_id
            if previous_originating_tool_call_id is None:
                self._context.metadata.pop("originatingToolCallId", None)
            else:
                self._context.metadata["originatingToolCallId"] = previous_originating_tool_call_id

    def _run(self, **kwargs: Any) -> str:
        raise NotImplementedError("Use async run")

