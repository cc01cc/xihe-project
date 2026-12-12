"""SSE mapping for one chat stream: envelope correlation, runner events, failure classification.

``api/chat_stream.py`` owns the orchestration and re-exports these names, so existing
import paths and monkeypatch targets keep resolving through the stream module.
"""

from __future__ import annotations

from typing import Any

from loguru import logger

from xihe_agent import event_keys as event_key


def _correlated_data(request_id: str, run_id: str, event_data: dict[str, Any]) -> dict[str, Any]:
    payload = dict(event_data)
    payload.setdefault("requestId", request_id)
    payload.setdefault("runId", run_id)
    return payload


def _error_payload(
    *,
    code: str,
    detail: str,
    retryable: bool,
    outcome: str,
    dimension: str | None = None,
) -> dict[str, Any]:
    payload: dict[str, Any] = {
        "code": code,
        "detail": detail,
        "retryable": retryable,
        "outcome": outcome,
        "type": "error",
    }
    if dimension:
        payload["dimension"] = dimension
    return payload


def _build_usage_payload(
    *,
    chat_mod: Any,
    state: dict[str, Any],
    event_data: dict[str, Any],
    model: Any,
    messages: list[Any],
) -> dict[str, Any]:
    request_config = state["request_config"]
    usage_data = dict(event_data.get("usage") or {})
    usage_data["estimatedInputTokens"] = model.estimated_input_tokens or chat_mod._estimate_input_tokens(messages)
    chat_mod._apply_provider_usage(usage_data, model)
    usage_data["windowTokens"] = chat_mod._model_window_tokens(request_config.model, state["config_snapshot"])
    usage_model = state["model_override"] or request_config.model
    if usage_model and request_config.provider and "/" not in usage_model:
        usage_model = f"{request_config.provider}/{usage_model}"
    usage_data["model"] = usage_model
    return {"usage": usage_data}


def _classify_stream_error(
    *,
    chat_mod: Any,
    event_data: dict[str, Any],
    llm_request_started: bool,
    assistant_chars: int,
) -> tuple[str, str, bool, str]:
    structured_code = event_data.get("code")
    if structured_code:
        code = str(structured_code)
        detail = str(event_data.get("error", "Agent stream failed"))
        retryable = False
    else:
        code, detail, retryable = chat_mod._classify_llm_exception(
            RuntimeError(str(event_data.get("error", "Agent stream failed")))
        )
    if llm_request_started and code in {chat_mod.LLM_PROVIDER_UNREACHABLE, "AGENT_STREAM_FAILED"}:
        outcome = "ambiguous"
    elif assistant_chars > 0:
        outcome = "partial"
    else:
        outcome = "error"
    return code, detail, retryable, outcome


def _map_stream_exception(
    *,
    chat_mod: Any,
    exc: Exception,
    request_id: str,
    session_id: str,
    workspace_id: str,
    run_id: str,
    llm_request_started: bool,
    assistant_chars: int,
) -> tuple[str, str, bool, str]:
    if isinstance(exc, chat_mod.ApprovalTerminalError):
        code = exc.code
        logger.info(
            "[LIFECYCLE] service=agent event=chat_approval_terminal"
            " requestId={} sessionId={} workspaceId={} runId={} errorCode={}",
            request_id,
            session_id,
            workspace_id,
            run_id,
            code,
        )
        return code, str(exc), False, "error"
    if isinstance(exc, chat_mod.ApiRequestError):
        logger.warning("API request rejected requestId={} runId={} code={}", request_id, run_id, exc.code)
        return exc.terminal_code, exc.code, False, "partial" if assistant_chars else "error"
    if isinstance(exc, chat_mod.ContextBuildError):
        logger.warning(
            "Context template build failed requestId={} runId={} errorType={}",
            request_id,
            run_id,
            type(exc).__name__,
            exc_info=True,
        )
        return "CONTEXT_BUILD_FAILED", "Context template snapshot is invalid", False, "error"

    code, detail, retryable = chat_mod._classify_llm_exception(exc)
    if llm_request_started and code in {chat_mod.LLM_PROVIDER_UNREACHABLE, "AGENT_STREAM_FAILED"}:
        outcome = "ambiguous"
    elif assistant_chars > 0:
        outcome = "partial"
    else:
        outcome = "error"
    logger.error(
        "[LIFECYCLE] service=agent event=chat_stream_failed"
        " requestId={} sessionId={} workspaceId={} runId={} errorCode={} errorType={}",
        request_id,
        session_id,
        workspace_id,
        run_id,
        code,
        type(exc).__name__,
    )
    return code, detail, retryable, outcome


def _render_runner_event(
    *,
    chat_mod: Any,
    state: dict[str, Any],
    event: Any,
    model: Any,
    messages: list[Any],
    inbound_truncation: Any,
    tracker: dict[str, Any],
) -> tuple[str, dict[str, Any]] | None:
    request_id = state["request_id"]
    session_id = state["session_id"]
    run_id = state["run_id"]
    if event.type == "token":
        token_chars = chat_mod._content_length(event.data.get("content"))
        tracker["token_count"] += 1
        tracker["event_index"] += 1
        if event.data.get("hint") != "reasoning":
            tracker["assistant_chars"] += token_chars
        logger.debug(
            "[LIFECYCLE] service=agent event=chat_stream_chunk"
            " requestId={} sessionId={} runId={} eventIndex={} tokenChars={}",
            request_id,
            session_id,
            run_id,
            tracker["event_index"],
            token_chars,
        )
        return event_key.TOKEN.key, event.data
    if event.type == "error":
        tracker["error_seen"] = True
        code, detail, retryable, outcome = _classify_stream_error(
            chat_mod=chat_mod,
            event_data=event.data,
            llm_request_started=tracker["llm_request_started"],
            assistant_chars=tracker["assistant_chars"],
        )
        tracker["terminal_error_code"] = code
        tracker["terminal_outcome"] = outcome
        if tracker["error_sent"]:
            return None
        tracker["error_sent"] = True
        dim = event.data.get("dimension")
        return event_key.ERROR.key, _error_payload(
            code=code,
            detail=detail,
            retryable=retryable,
            outcome=outcome,
            dimension=dim if isinstance(dim, str) and dim else None,
        )
    if event.type == "done":
        if tracker["terminal_sent"]:
            return None
        tracker["terminal_sent"] = True
        done_data = {**event.data, "type": "done", "outcome": tracker["terminal_outcome"]}
        if tracker["terminal_error_code"]:
            done_data["errorCode"] = tracker["terminal_error_code"]
        if inbound_truncation is not None and "agentContextTruncation" not in done_data:
            done_data["agentContextTruncation"] = inbound_truncation.to_wire()
        return event_key.DONE.key, done_data
    if event.type == "usage":
        return event_key.USAGE.key, _build_usage_payload(
            chat_mod=chat_mod, state=state, event_data=event.data, model=model, messages=messages
        )
    return event.type, event.data
