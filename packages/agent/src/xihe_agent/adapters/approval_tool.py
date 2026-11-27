import asyncio
from datetime import UTC, datetime, timedelta
from typing import Any
from uuid import uuid4

from langchain_core.tools import BaseTool
from loguru import logger
from pydantic import BaseModel

from xihe_agent.adapters.approval_protocol import (
    _SECRET_PATTERNS,  # noqa: F401  re-exported
    APPROVAL_DETAILS_PREVIEW_LIMIT,  # noqa: F401  re-exported
    APPROVAL_EVENT_SINK_KEY,
    APPROVAL_FEEDBACK_LIMIT,
    APPROVAL_REQUEST_ID_PATTERN,  # noqa: F401  re-exported
    APPROVAL_RESUME_LOOKUP_KEY,
    APPROVAL_RESUME_STATE_APPROVED,  # noqa: F401  re-exported
    APPROVAL_RESUME_STATE_EXPIRED,  # noqa: F401  re-exported
    APPROVAL_RESUME_STATE_PENDING,  # noqa: F401  re-exported
    APPROVAL_RESUME_STATE_REJECTED,  # noqa: F401  re-exported
    CHECKPOINT_SAFE_APPROVAL_INPUT_MAX_LENGTH,  # noqa: F401  re-exported
    EXTERNAL_WAIT_CEILING_S,
    REQUEST_APPROVAL_CHECKPOINT_SAFE_SCHEMA,
    REQUEST_APPROVAL_ENVELOPE_VERSION,  # noqa: F401  re-exported
    ApprovalCoordinatorResumeMixin,
    ApprovalEventSink,
    ApprovalExecutorUnsupportedError,  # noqa: F401  re-exported
    ApprovalExpiredError,
    ApprovalInput,
    ApprovalProtocolError,
    ApprovalRejectedError,
    ApprovalResumeLookup,  # noqa: F401  re-exported
    ApprovalRetryFailedError,  # noqa: F401  re-exported
    ApprovalTerminalError,  # noqa: F401  re-exported
    _approval_envelope_result,
    _configured_timeout_seconds,
    is_valid_approval_request_id,
    parse_approval_expiry,
    redact_approval_details,
)
from xihe_agent.interfaces.context import AgentContext
from xihe_agent.interfaces.tool import BaseAgentTool, ToolSpec

# Mirrors CP's own request-id validation (ApprovalAgentClient.status): the CP
# gate owns the id shape; anything else is a contract violation.
# Fail-closed ceiling for a pushed approval wait: a bogus far-future expiresAt
# must not produce an unbounded waiter.
# ---------------------------------------------------------------------------
# G3-a checkpoint-safe envelope (task-208 acceptance draft 判据 1/3/7)
# ---------------------------------------------------------------------------
#
# Symmetric to user_question_tool.py. Terminal semantics are UNCHANGED (PLAN-0381
# T3.2 / decision #23): a rejected or expired approval still raises
# ApprovalRejectedError / ApprovalExpiredError — those paths end the run by design
# and never produce a ToolMessage, so there is nothing to checkpoint-latch. The
# envelope is produced for the approved path (and carries the full status enum so a
# future ruling can envelope the terminal outcomes without a schema change; the
# enum/fields are the draft baseline, 只减不增).

# Same bound rationale as ask_user: schema bounds must accept every live arg the
# coordinator handles so validation stays in code and outcomes stay envelopes
# instead of dispatch-time projection failures. 65536 is the validator ceiling.
# Agent-side client shape for the CP C4 read-only endpoint (draft §2-C4, approval
# symmetric; implemented by the cp lane). Given a runId, return the durable
# approval row, or None when the run has none:
#   {"requestId": str, "state": "pending"|"approved"|"rejected"|"expired",
#    "feedback": str | None, "expiresAt": str | None}   # ISO-8601
class ApprovalCoordinator(ApprovalCoordinatorResumeMixin):
    """Coordinates pending approvals and publishes run-scoped request events."""

    def __init__(self, timeout_seconds: float | None = None) -> None:
        self.timeout_seconds = timeout_seconds if timeout_seconds is not None else _configured_timeout_seconds()
        self.pending_requests: dict[str, asyncio.Event] = {}
        self.pending_payloads: dict[str, dict[str, Any]] = {}
        self.approval_results: dict[str, bool] = {}
        # PLAN-0328 M1: rejection feedback travels CP → Agent and is surfaced to the
        # model/terminal error; it is never persisted here beyond the pending window.
        self.approval_feedback: dict[str, str] = {}
        self.completed_payloads: dict[str, dict[str, Any]] = {}
        self.completed_statuses: dict[str, str] = {}
        self.completed_decisions: dict[str, bool | None] = {}
        self.completed_at: dict[str, datetime] = {}

    async def request(
        self,
        action: str,
        details: str | None,
        context: AgentContext,
        event_sink: ApprovalEventSink | None,
        tool: str = "request_approval",
    ) -> dict[str, Any]:
        metadata = context.metadata
        # G3-a resume 认领: on replay after a restart the CP durable approval row
        # (keyed by runId, CP C4 read-only endpoint via the registered lookup)
        # settles the outcome BEFORE a new request is generated or published —
        # approved rows are consumed directly, pending rows re-arm the wait keyed
        # by the CP requestId, rejected/expired rows re-raise the same terminal
        # error the original wait produced. Without a registered lookup this is a
        # no-op.
        resume_lookup = metadata.get(APPROVAL_RESUME_LOOKUP_KEY)
        if callable(resume_lookup):
            row = await self._resume_row(resume_lookup, str(metadata.get("runId", "")))
            if row is not None:
                resumed = await self._request_from_resume_row(row, context, tool)
                if resumed is not None:
                    return resumed
        request_id = str(uuid4())
        event = asyncio.Event()
        now = datetime.now(UTC)
        preview, arguments_hash = redact_approval_details(details)
        payload = {
            "requestId": request_id,
            "runId": str(metadata.get("runId", "")),
            "sessionId": str(metadata.get("sessionId", context.aggregate_id)),
            "workspaceId": str(metadata.get("workspaceId", "")),
            "tool": tool,
            "action": action,
            "details": preview,
            "argumentsHash": f"sha256:{arguments_hash}",
            "expiresAt": (now + timedelta(seconds=self.timeout_seconds)).isoformat().replace("+00:00", "Z"),
        }
        self.pending_requests[request_id] = event
        self.pending_payloads[request_id] = payload

        if event_sink is None:
            self.pending_requests.pop(request_id, None)
            self.pending_payloads.pop(request_id, None)
            self.approval_feedback.pop(request_id, None)
            logger.error("Approval event sink is unavailable: requestId={}", request_id)
            raise RuntimeError("Approval request could not be delivered")

        try:
            # Publish before waiting so the user can resolve the blocked tool.
            await event_sink(payload)
            await asyncio.wait_for(event.wait(), timeout=self.timeout_seconds)
        except TimeoutError:
            logger.warning("Approval request expired: requestId={}", request_id)
            self.pending_requests.pop(request_id, None)
            self.pending_payloads.pop(request_id, None)
            self.approval_feedback.pop(request_id, None)
            self._complete(request_id, payload, "expired", None)
            raise ApprovalExpiredError(f"Approval request expired: {request_id}")
        except asyncio.CancelledError:
            # PLAN-0323 A-1: task cancellation (BaseException) must not leave
            # the request pending, otherwise get_pending() keeps replaying an
            # approval from a cancelled run.
            logger.warning("Approval request cancelled: requestId={}", request_id)
            self.pending_requests.pop(request_id, None)
            self.pending_payloads.pop(request_id, None)
            self.approval_feedback.pop(request_id, None)
            raise
        except Exception:
            self.pending_requests.pop(request_id, None)
            self.pending_payloads.pop(request_id, None)
            self.approval_feedback.pop(request_id, None)
            raise

        approved = self.approval_results.pop(request_id, False)
        feedback = self.approval_feedback.pop(request_id, None)
        self.pending_requests.pop(request_id, None)
        self.pending_payloads.pop(request_id, None)
        self._complete(request_id, payload, "approved" if approved else "rejected", approved)
        if not approved:
            # PLAN-0328 M1 (decision #23): rejection may carry user feedback; it travels with
            # the terminal error so the model/user sees why the action was refused.
            message = f"Approval request rejected: {request_id}"
            if feedback:
                message = f"{message}. User feedback: {feedback}"
            raise ApprovalRejectedError(message)
        # G3-a: the approved result is the request-approval envelope; feedback is
        # empty on approval (it only travels with a rejection, which is terminal).
        return _approval_envelope_result(request_id=request_id, status="approved")

    def resolve(self, request_id: str, approved: bool) -> bool:
        status, _ = self.resolve_status(request_id, approved)
        return status in {"accepted", "already_decided"}

    async def await_external(
        self,
        request_id: str,
        tool: str,
        expires_at: datetime,
        context: AgentContext | None = None,
    ) -> bool:
        """Wait for a CP-gate approval decision pushed through the respond route.

        PLAN-0328 T1.9 (post-gate): CP owns the durable approval row created when
        the MCP gate answered the first call with 409 APPROVAL_REQUIRED; the Agent
        only registers a local waiter keyed by the CP-provided request id. The
        waiter is registered before any other check or await, so a decision that
        arrives while the 409 is still being processed is never lost.

        Returns True once approved; raises ApprovalRejectedError (carrying
        feedback) on rejection and ApprovalExpiredError on expiry/deadline.
        """
        if not is_valid_approval_request_id(request_id):
            raise ApprovalProtocolError("CP gate approval request id is invalid")
        if request_id in self.pending_requests or request_id in self.completed_statuses:
            raise ApprovalProtocolError(f"CP gate approval request id is already known: {request_id}")
        event = asyncio.Event()
        payload = self._external_payload(request_id, tool, expires_at, context)
        self.pending_requests[request_id] = event
        self.pending_payloads[request_id] = payload

        try:
            deadline = parse_approval_expiry(expires_at)
        except ApprovalProtocolError:
            self._discard_pending(request_id)
            raise

        remaining = (deadline - datetime.now(UTC)).total_seconds()
        if remaining <= 0:
            self._discard_pending(request_id)
            self._complete(request_id, payload, "expired", None)
            raise ApprovalExpiredError(f"Approval request expired: {request_id}")
        if remaining > EXTERNAL_WAIT_CEILING_S:
            logger.warning(
                "CP gate approval wait clamped to local ceiling: requestId={} expiresAt={}",
                request_id,
                deadline.isoformat(),
            )
        try:
            await asyncio.wait_for(event.wait(), timeout=min(remaining, EXTERNAL_WAIT_CEILING_S))
        except TimeoutError:
            logger.warning("CP gate approval request expired while waiting: requestId={}", request_id)
            self._discard_pending(request_id)
            self._complete(request_id, payload, "expired", None)
            raise ApprovalExpiredError(f"Approval request expired: {request_id}")
        except asyncio.CancelledError:
            # Task cancellation must not leave a pending waiter that the respond
            # route could later resolve for a cancelled run.
            logger.warning("CP gate approval request cancelled: requestId={}", request_id)
            self._discard_pending(request_id)
            raise
        except Exception:
            logger.warning("CP gate approval wait failed: requestId={}", request_id, exc_info=True)
            self._discard_pending(request_id)
            raise

        approved = self.approval_results.pop(request_id, False)
        feedback = self.approval_feedback.pop(request_id, None)
        self._discard_pending(request_id)
        self._complete(request_id, payload, "approved" if approved else "rejected", approved)
        if not approved:
            message = f"Approval request rejected: {request_id}"
            if feedback:
                message = f"{message}. User feedback: {feedback}"
            raise ApprovalRejectedError(message)
        return True

    def _discard_pending(self, request_id: str) -> None:
        self.pending_requests.pop(request_id, None)
        self.pending_payloads.pop(request_id, None)
        self.approval_feedback.pop(request_id, None)

    # -- resume 认领 (G3-a A3: replay after restart claims the CP durable row) --
    @staticmethod
    def _resume_expires_at(row: dict[str, Any], request_id: str) -> datetime:
        raw = row.get("expiresAt")
        if not isinstance(raw, str) or not raw:
            raise ApprovalProtocolError("CP resume approval expiresAt is missing")
        try:
            parsed = datetime.fromisoformat(raw.replace("Z", "+00:00"))
        except ValueError:
            raise ApprovalProtocolError("CP resume approval expiresAt is malformed") from None
        if parsed.tzinfo is None:
            parsed = parsed.replace(tzinfo=UTC)
        return parsed

    def resolve_status(self, request_id: str, approved: bool, feedback: str | None = None) -> tuple[str, bool | None]:
        """Resolve one pending request; PLAN-0328 M1 adds optional rejection feedback."""
        self._purge_completed()
        event = self.pending_requests.get(request_id)
        if event is not None:
            if request_id in self.approval_results:
                existing = self.approval_results[request_id]
                return ("already_decided", existing) if existing == approved else ("conflict", existing)
            self.approval_results[request_id] = approved
            if feedback:
                self.approval_feedback[request_id] = feedback[:APPROVAL_FEEDBACK_LIMIT]
            event.set()
            return "accepted", approved

        if request_id in self.completed_statuses:
            decision = self.completed_decisions[request_id]
            if decision is None:
                return "expired", None
            return ("already_decided", decision) if decision == approved else ("conflict", decision)
        return "not_found", None

    def get_pending(self) -> list[dict[str, Any]]:
        self._purge_completed()
        return list(self.pending_payloads.values())

    def get_status(self, request_id: str) -> dict[str, Any] | None:
        self._purge_completed()
        if request_id in self.pending_payloads:
            return {"status": "pending", **self.pending_payloads[request_id]}
        if request_id in self.completed_statuses:
            payload = self.completed_payloads[request_id]
            return {
                "status": self.completed_statuses[request_id],
                "approved": self.completed_decisions[request_id],
                **payload,
            }
        return None

    def _complete(
        self,
        request_id: str,
        payload: dict[str, Any],
        status: str,
        decision: bool | None,
    ) -> None:
        self.completed_payloads[request_id] = payload
        self.completed_statuses[request_id] = status
        self.completed_decisions[request_id] = decision
        self.completed_at[request_id] = datetime.now(UTC)

    def _purge_completed(self) -> None:
        cutoff = datetime.now(UTC) - timedelta(seconds=self.timeout_seconds)
        for request_id, completed_at in list(self.completed_at.items()):
            if completed_at < cutoff:
                self.completed_at.pop(request_id, None)
                self.completed_payloads.pop(request_id, None)
                self.completed_statuses.pop(request_id, None)
                self.completed_decisions.pop(request_id, None)
                self.approval_feedback.pop(request_id, None)


class ApprovalAgentTool(BaseAgentTool):
    """Agent-tool implementation of the approval request tool."""

    def __init__(self, timeout_seconds: float | None = None) -> None:
        self.coordinator = ApprovalCoordinator(timeout_seconds)
        self.pending_requests = self.coordinator.pending_requests
        self.pending_payloads = self.coordinator.pending_payloads
        self.approval_results = self.coordinator.approval_results

    async def execute(self, input: dict[str, Any], context: AgentContext) -> dict[str, Any]:
        action = input.get("action", "")
        details = input.get("details")
        tool = str(input.get("tool") or "request_approval")
        event_sink = context.metadata.get(APPROVAL_EVENT_SINK_KEY)
        if event_sink is not None and not callable(event_sink):
            event_sink = None
        return await self.coordinator.request(action, details, context, event_sink, tool)

    @property
    def spec(self) -> ToolSpec:
        return ToolSpec(
            name="request_approval",
            description="Request human approval before executing a sensitive operation",
            input_schema={
                "type": "object",
                "properties": {
                    "action": {"type": "string", "description": "Description of the action requiring approval"},
                    "details": {"type": "string", "description": "Additional details"},
                },
                "required": ["action"],
            },
            # G3-a 判据 1/7: a waiting approval run must checkpoint — the pending AI
            # message args project through this schema and the approved result
            # projects through the output envelope (判据 3).
            checkpoint_safe_schema=REQUEST_APPROVAL_CHECKPOINT_SAFE_SCHEMA,
        )

    @property
    def name(self) -> str:
        return self.spec.name

    @property
    def description(self) -> str:
        return self.spec.description

    def resolve_approval(self, request_id: str, approved: bool) -> bool:
        return self.coordinator.resolve(request_id, approved)

    async def await_external_approval(
        self,
        request_id: str,
        tool: str,
        expires_at: datetime,
        context: AgentContext | None = None,
    ) -> bool:
        """PLAN-0328 T1.9: wait for a CP-gate decision pushed through the respond route."""
        return await self.coordinator.await_external(request_id, tool, expires_at, context)

    def get_pending(self) -> list[dict[str, Any]]:
        return self.coordinator.get_pending()

    def resolve_approval_status(
        self, request_id: str, approved: bool, feedback: str | None = None
    ) -> tuple[str, bool | None]:
        return self.coordinator.resolve_status(request_id, approved, feedback)

    def get_approval_status(self, request_id: str) -> dict[str, Any] | None:
        return self.coordinator.get_status(request_id)


class ApprovalTool(BaseTool):
    """Legacy LangChain BaseTool implementation kept for supervisor/registry compatibility."""

    name: str = "request_approval"
    description: str = "Request human approval before executing a sensitive operation"
    args_schema: type[BaseModel] = ApprovalInput

    pending_requests: dict[str, asyncio.Event] = {}
    pending_payloads: dict[str, dict[str, Any]] = {}
    approval_results: dict[str, bool] = {}

    def _run(self, action: str, details: str | None = None) -> str:
        raise NotImplementedError("Use async run")

    async def _arun(self, action: str, details: str | None = None) -> str:
        request_id = str(uuid4())
        event = asyncio.Event()
        self.pending_requests[request_id] = event
        self.pending_payloads[request_id] = {
            "action": action,
            "details": details or "",
            "request_id": request_id,
        }

        logger.info("Approval requested: id=%s action=%s", request_id, action)

        await event.wait()

        result = self.approval_results.pop(request_id, False)
        self.pending_requests.pop(request_id, None)
        self.pending_payloads.pop(request_id, None)

        if result:
            return f"Approved: {action}"
        return f"Rejected: {action}"

    def resolve_approval(self, request_id: str, approved: bool) -> bool:
        if request_id not in self.pending_requests:
            return False
        self.approval_results[request_id] = approved
        self.pending_requests[request_id].set()
        return True

    def get_pending(self) -> list[dict[str, Any]]:
        return list(self.pending_payloads.values())
