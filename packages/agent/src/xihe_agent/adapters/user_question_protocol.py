"""Support module split out of `user_question_tool.py` (task-1335).

Moved verbatim; the original module re-exports these names so existing
imports keep resolving.
"""

from __future__ import annotations

import asyncio
import json
import math
from collections.abc import Awaitable, Callable
from dataclasses import dataclass, field
from datetime import UTC, datetime, timedelta
from typing import Any

from loguru import logger

from xihe_agent.interfaces.tool import CheckpointSafeToolSchema

USER_QUESTION_EVENT_SINK_KEY = "_user_question_event_sink"


UserQuestionEventSink = Callable[[dict[str, Any]], Awaitable[None]]


PARENT_RUN_ID_KEY = "parentRunId"


MAX_QUESTION_LENGTH = 2000


DEFAULT_WAIT_CEILING_S = 3600.0


MAX_TIMEOUT_SECONDS = 3600.0


COMPLETED_RETENTION_S = 3600.0


STATUS_ANSWERED = "answered"


STATUS_NO_ANSWER = "no_answer"


STATUS_REFUSED = "refused"


STATUS_ERROR = "error"


STATE_PENDING = "pending"


STATE_EXPIRED = "expired"


STATE_CANCELLED = "cancelled"


ASK_USER_ENVELOPE_VERSION = "ask-user-envelope.v1"


CHECKPOINT_SAFE_QUESTION_INPUT_MAX_LENGTH = 65536


ASK_USER_CHECKPOINT_SAFE_SCHEMA = CheckpointSafeToolSchema(
    version=ASK_USER_ENVELOPE_VERSION,
    input_schema={
        "type": "object",
        "properties": {
            "question": {"type": "string", "maxLength": CHECKPOINT_SAFE_QUESTION_INPUT_MAX_LENGTH},
            "timeoutSeconds": {"type": "number"},
        },
        "required": ["question"],
        "additionalProperties": False,
    },
    output_schema={
        "type": "object",
        "properties": {
            "questionId": {"type": "string", "maxLength": 64},
            "status": {
                "type": "string",
                "enum": [STATUS_ANSWERED, STATUS_NO_ANSWER, STATUS_REFUSED, STATUS_ERROR],
            },
            # CP caps durable answers at MAX_ANSWER_LENGTH = 2000
            # (UserQuestionService); 4096 leaves headroom without unbounding the
            # payload. Only meaningful for status=answered; "" otherwise.
            "answer": {"type": "string", "maxLength": 4096},
            # CP problem code (e.g. SUBAGENT_QUESTION_REFUSED); "" unless
            # status=refused/error.
            "code": {"type": "string", "maxLength": 64},
        },
        "required": ["questionId", "status"],
        "additionalProperties": False,
    },
)


USER_QUESTION_RESUME_LOOKUP_KEY = "_user_question_resume_lookup"


UserQuestionResumeLookup = Callable[[str], Awaitable[dict[str, Any] | None]]


REASON_TIMEOUT = "timeout"


REASON_LOCAL_CEILING = "local_ceiling"


NO_ANSWER_CONTENT = (
    "No answer before the deadline (no_answer). Continue without an answer; "
    "do not invent or assume one."
)


CODE_SUBAGENT_QUESTION_REFUSED = "SUBAGENT_QUESTION_REFUSED"


SUBAGENT_QUESTION_REFUSED_CONTENT = (
    "Only a root run may ask the user a question; this run was spawned by a parent run. "
    "A child run cannot open the human channel — pass the question back to the parent run and "
    "let it ask on your behalf."
)


class UserQuestionRefusedError(Exception):
    """CP refused the question (a problem ``code`` such as ``SUBAGENT_QUESTION_REFUSED``).

    Explicit carrier for :func:`_refused_code`: whoever learns CP said no (today the tests, and
    any future relay-refusal channel) raises this so :meth:`UserQuestionCoordinator.ask` turns
    the refusal into a readable result instead of waiting for an answer that never comes.
    """

    def __init__(self, code: str) -> None:
        super().__init__(code)
        self.code = code


@dataclass
class PendingQuestion:
    """One blocked ask_user wait, keyed by the run that asked it."""

    local_id: str
    run_id: str
    session_id: str
    payload: dict[str, Any]
    event: asyncio.Event = field(default_factory=asyncio.Event)
    answer: str | None = None
    answered_question_id: str | None = None
    asked_at: datetime = field(default_factory=lambda: datetime.now(UTC))


def _envelope_result(envelope: dict[str, Any], **extra: Any) -> dict[str, Any]:
    result: dict[str, Any] = {
        "content": json.dumps(envelope, ensure_ascii=False, sort_keys=True, separators=(",", ":")),
        **envelope,
    }
    result.update(extra)
    return result


def _ask_user_envelope(
    *, question_id: str, status: str, answer: str = "", code: str = ""
) -> dict[str, Any]:
    # Always emit the full field set (answer/code as "" when not applicable) so the
    # canonical form is stable across paths; the schema whitelist is exactly these
    # four fields — the question body never appears here (draft 判据 4).
    return {"questionId": question_id, "status": status, "answer": answer, "code": code}


def _error_result(code: str, message: str) -> dict[str, Any]:
    """Local validation failure → status=error envelope (draft 判据 3 mapping:
    INVALID_QUESTION / INVALID_TIMEOUT are error; refusals are refused)."""
    return _envelope_result(
        _ask_user_envelope(question_id="", status=STATUS_ERROR, code=code),
        message=message,
    )


def _refused_code(exc: BaseException) -> str | None:
    """Return the CP problem code when ``exc`` carries a refusal, else ``None``.

    Recognised shapes, duck-typed on purpose (the tool keeps no CP-client import): an explicit
    :class:`UserQuestionRefusedError`, any exception exposing a non-empty string ``code``, and an
    ``httpx.HTTPStatusError``-shaped 409 whose problem body carries ``code``. A 409 whose body has
    no readable code is still not a transport bug, but there is no code to report, so the original
    failure is re-raised instead of being turned into a guess.
    """
    if isinstance(exc, UserQuestionRefusedError):
        return exc.code
    code = getattr(exc, "code", None)
    if isinstance(code, str) and code:
        return code
    response = getattr(exc, "response", None)
    if response is not None and getattr(response, "status_code", None) == 409:
        try:
            body = response.json()
        except Exception:
            logger.warning("User question refusal body is not JSON; re-raising the transport error")
            return None
        if isinstance(body, dict):
            body_code = body.get("code")
            if isinstance(body_code, str) and body_code:
                return body_code
    return None


def _refusal_result(
    code: str, question_id: str = "", message: str | None = None
) -> dict[str, Any]:
    """CP/local refusal → status=refused envelope (draft 判据 3 mapping: the 子会话门,
    QUESTION_ALREADY_PENDING and every CP 409 problem code are refused, never error
    and never a fabricated no_answer)."""
    if message is None:
        if code == CODE_SUBAGENT_QUESTION_REFUSED:
            message = SUBAGENT_QUESTION_REFUSED_CONTENT
        else:
            message = f"User question refused by CP ({code}); it was not delivered."
    return _envelope_result(
        _ask_user_envelope(question_id=question_id, status=STATUS_REFUSED, code=code),
        message=message,
    )


class UserQuestionResumeMixin:
    """Methods moved out of UserQuestionCoordinator."""
    delivered_at: Any
    pending_by_run: Any
    question_runs: Any
    wait_ceiling_seconds: Any


    def _resolve_timeout(
        self, timeout_seconds: Any
    ) -> tuple[float, datetime | None, str | None]:
        """Return ``(local wait, CP expiresAt (timed only), error)``.

        Absent/None = plain blocking ``ask`` (CP row has expires_at NULL; the Agent owns the
        deadline) → no ``expiresAt`` on the wire, local wait = ceiling.
        """
        if timeout_seconds is None:
            return self.wait_ceiling_seconds, None, None
        if isinstance(timeout_seconds, bool) or not isinstance(timeout_seconds, (int, float)):
            return 0.0, None, "timeoutSeconds must be a number of seconds"
        value = float(timeout_seconds)
        if not math.isfinite(value) or value <= 0:
            return 0.0, None, "timeoutSeconds must be a positive, finite number"
        clamped = min(value, MAX_TIMEOUT_SECONDS)
        if clamped != value:
            logger.warning(
                "User question timeout clamped to local ceiling: requested={} clamped={}",
                value,
                clamped,
            )
        return clamped, datetime.now(UTC) + timedelta(seconds=clamped), None


    async def _resume_row(
        self, lookup: UserQuestionResumeLookup, run_id: str
    ) -> dict[str, Any] | None:
        """Call the C4 resume lookup, mapping every failure to "no row".

        A failed lookup must never block the run: falling through to a fresh ask is
        fail-closed because CP's uq_user_questions_run_pending unique constraint
        refuses a duplicate pending row — the degradation is a refused envelope, not
        a second durable question.
        """
        try:
            row = await lookup(run_id)
        except Exception:
            logger.warning(
                "User question resume lookup failed; falling back to a fresh ask: runId={}",
                run_id,
                exc_info=True,
            )
            return None
        if not isinstance(row, dict) or not isinstance(row.get("questionId"), str) or not row["questionId"]:
            return None
        return row


    async def _ask_from_resume_row(
        self, row: dict[str, Any], run_id: str, session_id: str
    ) -> dict[str, Any] | None:
        """Map one CP durable waiting row (looked up by runId) to a tool result.

        Returns None for unrecognized states so the caller falls through to a fresh
        ask; every recognized state settles the wait WITHOUT publishing anything.
        """
        question_id = row["questionId"]
        state = row.get("state")
        if state == STATUS_ANSWERED:
            answer = row.get("answer")
            if not isinstance(answer, str) or not answer.strip():
                # A durable row without a usable answer never fabricates one.
                return _envelope_result(
                    _ask_user_envelope(question_id=question_id, status=STATUS_NO_ANSWER),
                    reason="resume_answer_missing",
                )
            self.question_runs[question_id] = run_id
            self.delivered_at[question_id] = datetime.now(UTC)
            return _envelope_result(
                _ask_user_envelope(
                    question_id=question_id, status=STATUS_ANSWERED, answer=answer
                )
            )
        if state in (STATE_EXPIRED, STATE_CANCELLED):
            return _envelope_result(
                _ask_user_envelope(question_id=question_id, status=STATUS_NO_ANSWER),
                reason=f"resume_{state}",
            )
        if state == STATE_PENDING:
            return await self._rearm_pending_question(row, run_id, session_id)
        logger.warning(
            "User question resume row has an unrecognized state: runId={} state={}",
            run_id,
            state,
        )
        return None


    async def _rearm_pending_question(
        self, row: dict[str, Any], run_id: str, session_id: str
    ) -> dict[str, Any]:
        """Re-arm the local wait for a CP row that is still pending.

        The question is deliberately NOT re-published: the user already sees the
        durable row (draft 判据 6 — a restarted run must never show a second
        question). The waiter keeps the ordinary runId keying; the answer push
        resolves it exactly like a fresh wait.

        L-8 (draft §4, conservative choice recorded): a timed row waits out only its
        REMAINING durable window and is never extended by the restart; a row without
        a usable expiresAt falls back to the local fail-closed ceiling.
        """
        question_id = row["questionId"]
        wait_timeout = self.wait_ceiling_seconds
        expires_at: datetime | None = None
        raw_expires = row.get("expiresAt")
        if isinstance(raw_expires, str) and raw_expires:
            try:
                expires_at = datetime.fromisoformat(raw_expires.replace("Z", "+00:00"))
            except ValueError:
                expires_at = None
            if expires_at is not None:
                if expires_at.tzinfo is None:
                    expires_at = expires_at.replace(tzinfo=UTC)
                remaining = (expires_at - datetime.now(UTC)).total_seconds()
                if remaining <= 0:
                    return _envelope_result(
                        _ask_user_envelope(question_id=question_id, status=STATUS_NO_ANSWER),
                        reason="resume_expired",
                    )
                wait_timeout = min(remaining, self.wait_ceiling_seconds)
        pending = PendingQuestion(
            local_id=question_id,
            run_id=run_id,
            session_id=session_id,
            payload={"questionId": question_id, "resumed": True},
        )
        self.pending_by_run[run_id] = pending
        logger.info(
            "User question wait re-armed from the durable row: id={} runId={}",
            question_id,
            run_id,
        )
        try:
            await asyncio.wait_for(pending.event.wait(), timeout=wait_timeout)
        except TimeoutError:
            self.pending_by_run.pop(run_id, None)
            reason = REASON_TIMEOUT if expires_at is not None else REASON_LOCAL_CEILING
            logger.warning(
                "Re-armed user question wait ended without an answer: id={} runId={} reason={}",
                question_id,
                run_id,
                reason,
            )
            return _envelope_result(
                _ask_user_envelope(question_id=question_id, status=STATUS_NO_ANSWER),
                reason=reason,
            )
        except asyncio.CancelledError:
            self.pending_by_run.pop(run_id, None)
            logger.warning(
                "Re-armed user question wait cancelled: id={} runId={}", question_id, run_id
            )
            raise
        answer = pending.answer
        self.pending_by_run.pop(run_id, None)
        if answer is None:
            return _envelope_result(
                _ask_user_envelope(question_id=question_id, status=STATUS_NO_ANSWER),
                reason=REASON_LOCAL_CEILING,
            )
        return _envelope_result(
            _ask_user_envelope(
                question_id=pending.answered_question_id or question_id,
                status=STATUS_ANSWERED,
                answer=answer,
            )
        )
