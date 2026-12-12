"""Setup phase for one chat stream: checkpoint saver, compaction, context slots, images.

Every function here takes the route module (``chat_mod``) and the run state dict, because
the chat route resolves its collaborators through that module (tests substitute the same
seams). ``api/chat_stream.py`` keeps the orchestration and re-exports these names so
existing import paths keep resolving.
"""

from __future__ import annotations

from datetime import UTC, datetime
from typing import Any

from loguru import logger

from xihe_agent import event_keys as event_key
from xihe_agent.agent_runner.spawn_join import SPAWN_AGENT_CHECKPOINT_SAFE_SCHEMA, SPAWN_TOOL_NAME
from xihe_agent.llm.error_classification import LLM_VISION_ROUTE_UNSUPPORTED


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
        context.branch_id != continuation["branchId"] or context.latest_sequence != continuation["eventSequence"]
    ):
        raise chat_mod.CheckpointStoreError("Continuation source checkpoint is stale")

    tool_specs = [spec for tool in all_tools if isinstance((spec := getattr(tool, "spec", None)), chat_mod.ToolSpec)]
    saver_args = {
        "cp_url": chat_mod.CP_URL,
        "run_lease": state["run_lease"],
        "session_id": session_id,
        "user_id": user_id,
        "workspace_id": workspace_id,
        "event_sequence_provider": lambda: context.latest_sequence,
        "tool_specs": tool_specs,
        # The spawn acknowledgement carries the CP invocation key and must be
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

    skill_content, skill_diag = chat_mod.render_skill_catalog_for_mode(tool_mode, context, data.get("componentSources"))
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

    memory_content, memory_diag = chat_mod.render_memory_from_component_sources(context, data.get("componentSources"))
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
