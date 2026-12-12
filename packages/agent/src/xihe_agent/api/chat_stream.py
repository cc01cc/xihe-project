"""SSE event-stream runner for `/internal/v1/agent/chat`."""

from __future__ import annotations

from datetime import UTC, datetime
from typing import Any

from loguru import logger

from xihe_agent import event_keys as event_key
from xihe_agent.adapters.sse_adapter import render_sse
from xihe_agent.agent_runner.spawn_join import SPAWN_AGENT_CHECKPOINT_SAFE_SCHEMA, SPAWN_TOOL_NAME
from xihe_agent.llm.error_classification import LLM_VISION_ROUTE_UNSUPPORTED
from xihe_agent.run_lease import lease_headers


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


async def _attach_checkpoint_saver(
    *,
    chat_mod: Any,
    state: dict[str, Any],
    context: Any,
    all_tools: list[Any],
) -> Any:
    continuation = state["continuation"]
    user_id = state["user_id"]
    workspace_id = state["workspace_id"]
    run_id = state["run_id"]
    session_id = state["session_id"]

    has_owner_context = isinstance(user_id, str) and bool(workspace_id)
    if continuation is not None and not has_owner_context:
        raise chat_mod.CheckpointStoreError("Checkpoint owner context is unavailable")
    if not has_owner_context:
        logger.warning(
            "[LIFECYCLE] service=agent event=checkpoint_saver_disabled"
            " reason=owner_context_unavailable runId={} sessionId={}",
            run_id,
            session_id,
        )
        return None

    if continuation is not None and (
        context.branch_id != continuation["branchId"]
        or context.latest_sequence != continuation["eventSequence"]
    ):
        raise chat_mod.CheckpointStoreError("Continuation source checkpoint is stale")

    tool_specs = [
        spec for tool in all_tools if isinstance((spec := getattr(tool, "spec", None)), chat_mod.ToolSpec)
    ]
    saver_args = {
        "cp_url": chat_mod.CP_URL,
        "run_lease": state["run_lease"],
        "session_id": session_id,
        "user_id": user_id,
        "workspace_id": workspace_id,
        "event_sequence_provider": lambda: context.latest_sequence,
        "tool_specs": tool_specs,
        # task-2274: the spawn acknowledgement carries the CP invocation key and must be
        # storable, otherwise a spawning parent has no resumable checkpoint.
        "checkpoint_safe_schemas": {SPAWN_TOOL_NAME: SPAWN_AGENT_CHECKPOINT_SAFE_SCHEMA},
    }
    if continuation is None:
        return await chat_mod.CpAgentCheckpointSaver.create(source_run_id=run_id, **saver_args)

    saver = await chat_mod.CpAgentCheckpointSaver.attach(
        thread_id=continuation["threadId"],
        source_run_id=continuation["sourceRunId"],
        **saver_args,
    )
    trace = saver.trace_metadata
    if (
        saver.lineage_id != continuation["lineageId"]
        or trace.get("branchId") != continuation["branchId"]
        or trace.get("sourceRunId") != continuation["sourceRunId"]
    ):
        raise chat_mod.CheckpointStoreError("Continuation lineage does not match CP admission")
    return saver


async def _compact_and_truncate_context(
    *,
    chat_mod: Any,
    state: dict[str, Any],
    context: Any,
    policy: Any,
) -> Any:
    if state["continuation"] is not None:
        return None
    compaction = chat_mod.apply_compaction(
        context.messages,
        mode=policy.compaction_mode,
        prune_window_chars=policy.prune_window_chars,
        max_input_tokens=policy.max_input_tokens,
        estimated_input_tokens=chat_mod._estimate_input_tokens(context.messages),
    )
    if compaction is None:
        return None
    if compaction.tombstones or compaction.reverted:
        persisted = await state["run_event_store"].append(
            chat_mod.Event(
                aggregate_id=context.aggregate_id,
                sequence=0,
                type=event_key.CONTEXT_PRUNE.key,
                payload={
                    "tombstones": [item.to_payload() for item in compaction.tombstones],
                    "pruned_count": compaction.pruned_count,
                    "runId": state["run_id"],
                    "compaction": compaction.to_payload(),
                },
                created_at=datetime.now(UTC),
                correlation_id=state["run_id"],
            )
        )
        if isinstance(getattr(persisted, "sequence", None), int):
            context.set_latest_sequence(max(context.latest_sequence, persisted.sequence))
    context.messages = compaction.messages
    context.messages, inbound_truncation = chat_mod.truncate_for_run(context.messages)
    return inbound_truncation


async def _fetch_images_if_present(*, chat_mod: Any, state: dict[str, Any]) -> list[str]:
    image_refs = chat_mod.normalize_image_refs(state["data"].get("images"))
    if not image_refs:
        return []
    from xihe_agent.llm.api_sender import vision_route_supported

    if not vision_route_supported(state["api_type"].id, state["grant"].get("visionSupported") is True):
        raise chat_mod.ApiRequestError(LLM_VISION_ROUTE_UNSUPPORTED)
    return await chat_mod.fetch_image_data_urls(
        image_refs,
        cp_url=chat_mod.CP_URL,
        run_lease=state["run_lease"],
        run_id=state["run_id"],
        workspace_id=state["workspace_id"],
    )


def _render_context_slots(
    *,
    chat_mod: Any,
    state: dict[str, Any],
    context: Any,
    all_tools: list[Any],
) -> tuple[str, str, str]:
    request_id = state["request_id"]
    run_id = state["run_id"]
    data = state["data"]
    tool_mode = state["tool_mode"]

    path_mention_block, path_diag = chat_mod.render_for_context(context, state["path_mentions"])
    if path_diag["requested"]:
        context.runtime_state["pathMentionDiagnostics"] = path_diag
        logger.info(
            "path mentions requested={} inlined={} pathOnly={} denied={} truncated={}",
            path_diag["requested"],
            path_diag["inlined"],
            len(path_diag["pathOnly"]),
            len(path_diag["denied"]),
            len(path_diag["truncated"]),
        )

    skill_content, skill_diag = chat_mod.render_skill_catalog_for_mode(
        tool_mode, context, data.get("componentSources")
    )
    visible_tools = {
        getattr(spec, "name", "")
        for tool in all_tools
        if isinstance((spec := getattr(tool, "spec", None)), chat_mod.ToolSpec)
    }
    if skill_content and "skill_read" not in visible_tools:
        skill_content = ""
        skill_diag = {
            **skill_diag,
            "status": "skipped",
            "diagnostics": [*skill_diag.get("diagnostics", []), "skill_catalog_without_skill_read"],
        }
    if skill_diag["components"]:
        context.runtime_state["skillCatalogDiagnostics"] = skill_diag
        skill_log = skill_diag.get("injection_log") or {}
        logger.info(
            "[LIFECYCLE] service=agent event=skill_catalog_charge requestId={} runId={}"
            " components={} items={} status={} charged={} truncated={}"
            " codes={} windowTokens={} poolTokens={} usedTokens={} skillsCapTokens={}",
            request_id,
            run_id,
            skill_diag["components"],
            skill_diag["items"],
            skill_diag["status"],
            skill_diag["charged"],
            skill_diag["truncated"],
            ",".join(skill_diag["diagnostics"]) or "-",
            skill_log.get("windowTokens"),
            skill_log.get("total"),
            (skill_log.get("bySource") or {}).get("skills"),
            (skill_log.get("caps") or {}).get("skills"),
        )

    memory_content, memory_diag = chat_mod.render_memory_from_component_sources(
        context, data.get("componentSources")
    )
    if memory_diag["components"]:
        context.runtime_state["agentMemoryDiagnostics"] = memory_diag
        logger.info(
            "agent memory components={} entries={} status={} charged={} truncated={} unavailable={}",
            memory_diag["components"],
            memory_diag["entries"],
            memory_diag["status"],
            memory_diag["charged"],
            memory_diag["truncated"],
            memory_diag["unavailable"],
        )
    return path_mention_block, skill_content, memory_content


async def _prepare_runner_and_inputs(
    *,
    chat_mod: Any,
    state: dict[str, Any],
) -> tuple[Any, list[Any], Any, Any, Any, Any, Any]:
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
