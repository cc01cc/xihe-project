"""SSE event-stream runner for `/internal/v1/agent/chat`.

The orchestration lives here; the run-setup helpers live in
``api/chat_stream_prepare.py`` and the SSE event mapping in ``api/chat_stream_sse.py``.
Both are re-exported below so existing imports and their tests keep resolving on this
module.
"""

from __future__ import annotations

from typing import Any

from loguru import logger

from xihe_agent import event_keys as event_key
from xihe_agent.adapters.sse_adapter import render_sse
from xihe_agent.api.chat_stream_prepare import (
    _attach_checkpoint_saver,
    _compact_and_truncate_context,
    _fetch_images_if_present,
    _render_context_slots,
)
from xihe_agent.api.chat_stream_sse import (
    _build_usage_payload,  # noqa: F401  re-export
    _classify_stream_error,  # noqa: F401  re-export
    _correlated_data,
    _error_payload,
    _map_stream_exception,
    _render_runner_event,
)
from xihe_agent.run_lease import lease_headers


async def _prepare_runner_and_inputs(
    *,
    chat_mod: Any,
    state: dict[str, Any],
) -> tuple[Any, list[Any], Any, Any, Any, Any]:
    request_id = state["request_id"]
    session_id = state["session_id"]
    workspace_id = state["workspace_id"]
    run_id = state["run_id"]
    run_lease = state["run_lease"]
    tool_mode = state["tool_mode"]
    config_snapshot = state["config_snapshot"]
    request_config = state["request_config"]
    continuation = state["continuation"]

    run_headers = {
        "X-Session-Id": session_id,
        "X-Chat-Run-Id": run_id,
        **lease_headers(run_lease),
    }
    mcp_tools = await chat_mod._get_tools_for_mode(tool_mode, workspace_id, run_headers)
    if config_snapshot.get_bool("agent-config", "useSupervisor") and tool_mode == "workspace":
        raise chat_mod.ApprovalExecutorUnsupportedError(
            "Approval is not supported by the buffered supervisor executor"
        )

    context = await state["run_context_provider"].load(session_id, after_sequence=0, run_id=run_id)
    context.runtime_state.update(
        {
            "user_name": state["user_name"],
            "instructions": state["instructions"],
            "toolWaits": state["tool_waits"],
            "toolWaitOrigins": state["tool_wait_origins"],
            "systemToolWait": state["system_tool_wait"],
            "toolTimeouts": state["tool_timeouts"],
            "pathMentions": state["path_mentions"],
        }
    )
    context.metadata.update(
        {
            "requestId": request_id,
            "runId": run_id,
            "runLease": run_lease,
            "parentRunId": state["parent_run_id"],
            "sessionId": session_id,
            "workspaceId": workspace_id,
            "branchId": context.branch_id,
            "windowTokens": chat_mod._model_window_tokens(request_config.model, config_snapshot),
        }
    )

    all_tools = [] if tool_mode == "none" else [chat_mod.approval_tool, chat_mod.user_question_tool]
    if mcp_tools:
        all_tools = chat_mod.assemble_declared_tools(mcp_tools, context) + all_tools
    all_tools = chat_mod.attach_conditional_faces(context, all_tools)

    checkpoint_saver = await _attach_checkpoint_saver(
        chat_mod=chat_mod, state=state, context=context, all_tools=all_tools
    )
    policy = chat_mod._resolve_policy_for_model(state["model_override"] or request_config.model, config_snapshot)
    inbound_truncation = await _compact_and_truncate_context(
        chat_mod=chat_mod, state=state, context=context, policy=policy
    )
    transport_events = chat_mod.observability.TransportEventQueue()
    image_data_urls = await _fetch_images_if_present(chat_mod=chat_mod, state=state)
    path_mention_block, skill_catalog_content, memory_content = _render_context_slots(
        chat_mod=chat_mod, state=state, context=context, all_tools=all_tools
    )

    api_type = state["api_type"]
    model = chat_mod.ApiChatModel(
        api_type=api_type,
        grant=state["grant"],
        body_source=state["template_snapshot"]["template"]["bodySource"],
        values={
            "model": str(state["model_override"]),
            "user_input": chat_mod.append_to_user_input(state["prompt_content"], path_mention_block),
            "agent_instructions": state["instructions"],
            "rag_context": state["rag_context"],
            "conversation_history": (
                [] if continuation is not None else chat_mod.native_history(context.messages, api_type)
            ),
            "tools": chat_mod.native_tools(all_tools, api_type),
            **chat_mod.xh_context_slots(skill_catalog=skill_catalog_content, agent_memory=memory_content),
        },
        request_id=request_id,
        timeout=request_config.timeout,
        sampling_overrides=state["sampling_overrides"] or None,
        token_estimator=chat_mod._estimate_native_body_tokens,
        transport_sink=transport_events.sink,
        include_initial_messages=continuation is not None,
        image_data_urls=image_data_urls,
        fingerprint_enabled=chat_mod._resolve_provider_fingerprint_enabled(config_snapshot),
        audit_tier=chat_mod._resolve_provider_audit_tier(config_snapshot),
        cp_url=chat_mod.CP_URL,
        run_lease=run_lease,
        run_id=run_id,
    )
    request_runner = chat_mod.LangGraphRunner(model_factory=lambda _model: model, event_store=state["run_event_store"])
    resume_pending = continuation is not None and continuation["mode"] == "resume_pending"
    messages = [] if resume_pending else [chat_mod.TextMessage(role="human", content=state["prompt_content"])]
    loop_thresholds, loop_exempt_tools = chat_mod._resolve_loop_guard(config_snapshot)
    guidance_consumer = chat_mod.GuidanceConsumer(
        base_url=chat_mod.CP_URL, run_lease=run_lease, run_id=run_id
    )
    config = chat_mod.RunnerConfig(
        model=state["model_override"] or request_config.model,
        system_prompt="",
        tools=all_tools,
        context=context,
        cancel_event=state["cancel_event"],
        budget=chat_mod._resolve_run_budget(config_snapshot),
        loop=loop_thresholds,
        loop_exempt_tools=loop_exempt_tools,
        prune_window_chars=policy.prune_window_chars,
        compaction_mode=policy.compaction_mode,
        branch_id=context.branch_id,
        template_context=True,
        admitted_prompt=None if resume_pending else state["content"],
        transport_events=transport_events,
        continuation=continuation,
        checkpoint_saver=checkpoint_saver,
        guidance=guidance_consumer,
        agent_context_truncation=(inbound_truncation.to_wire() if inbound_truncation is not None else None),
    )
    return request_runner, messages, config, model, guidance_consumer, inbound_truncation


async def stream_chat_events(*, chat_mod: Any, state: dict[str, Any]):
    """Drive one chat run's SSE stream, resolving monkeypatchable hooks from ``chat_mod``."""
    request_id = state["request_id"]
    session_id = state["session_id"]
    workspace_id = state["workspace_id"]
    run_id = state["run_id"]

    tracker: dict[str, Any] = {
        "terminal_sent": False,
        "error_sent": False,
        "error_seen": False,
        "llm_request_started": False,
        "terminal_outcome": "success",
        "terminal_error_code": None,
        "token_count": 0,
        "assistant_chars": 0,
        "event_index": 0,
    }
    guidance_consumer = None
    inbound_truncation = None

    def correlate(payload: dict[str, Any]) -> dict[str, Any]:
        return _correlated_data(request_id, run_id, payload)

    try:
        yield render_sse(event_key.STATUS.key, correlate({"phase": "rag", "state": state["rag_state"]}))
        (
            request_runner,
            messages,
            config,
            model,
            guidance_consumer,
            inbound_truncation,
        ) = await _prepare_runner_and_inputs(chat_mod=chat_mod, state=state)

        tracker["llm_request_started"] = True
        async for event in request_runner.stream(messages, config):
            rendered = _render_runner_event(
                chat_mod=chat_mod,
                state=state,
                event=event,
                model=model,
                messages=messages,
                inbound_truncation=inbound_truncation,
                tracker=tracker,
            )
            if rendered is not None:
                yield render_sse(rendered[0], correlate(rendered[1]))
    except Exception as exc:
        tracker["error_seen"] = True
        code, detail, retryable, outcome = _map_stream_exception(
            chat_mod=chat_mod,
            exc=exc,
            request_id=request_id,
            session_id=session_id,
            workspace_id=workspace_id,
            run_id=run_id,
            llm_request_started=tracker["llm_request_started"],
            assistant_chars=tracker["assistant_chars"],
        )
        tracker["terminal_error_code"] = code
        tracker["terminal_outcome"] = outcome
        if not tracker["error_sent"]:
            tracker["error_sent"] = True
            yield render_sse(
                event_key.ERROR.key,
                correlate(_error_payload(code=code, detail=detail, retryable=retryable, outcome=outcome)),
            )
    finally:
        chat_mod.run_cancel_registry.unregister(run_id)
        await chat_mod._close_guidance_consumer(guidance_consumer)

    if not tracker["terminal_sent"]:
        tracker["terminal_sent"] = True
        if not tracker["error_seen"]:
            tracker["terminal_outcome"] = "ambiguous"
        done_data: dict[str, Any] = {"type": "done", "synthetic": True, "outcome": tracker["terminal_outcome"]}
        if tracker["error_seen"] and tracker["terminal_error_code"]:
            done_data["errorCode"] = tracker["terminal_error_code"]
        if inbound_truncation is not None:
            done_data["agentContextTruncation"] = inbound_truncation.to_wire()
        yield render_sse(event_key.DONE.key, correlate(done_data))

    logger.info(
        "[LIFECYCLE] service=agent event=chat_stream_finished"
        " requestId={} sessionId={} workspaceId={} runId={} tokenCount={} assistantChars={} outcome={}",
        request_id,
        session_id,
        workspace_id,
        run_id,
        tracker["token_count"],
        tracker["assistant_chars"],
        tracker["terminal_outcome"],
    )
