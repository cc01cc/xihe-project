"""Per-event-type handlers for the context projection.

`apply_event` in `context_apply.py` owns the dispatch and the run-id bookkeeping; the
event bodies that write history or epoch state live here. `context_apply.py` mixes this
class in, so `AgentContext` (and the re-exported `AgentContextApplyMixin`) keeps the same
method surface.
"""

from __future__ import annotations

import hashlib
from dataclasses import replace
from typing import Any

from xihe_agent.interfaces.context_epoch import (
    ContextEpoch,
    ContextSource,
    _pairing_field,
    bound_tool_arguments,
    compact_json,
    message_from_dict,
    parse_tool_result,
)
from xihe_agent.interfaces.message import MessageRole, TextMessage, ToolCallRef

#: The metadata-only event families: one handler per family keeps `apply_event` a dispatch.
TASKPLAN_EVENTS = frozenset(
    {
        "taskplan.created",
        "taskplan.updated",
        "taskplan.item_added",
        "taskplan.item_updated",
        "taskplan.item_completed",
    }
)
QUESTION_EVENTS = frozenset({"question.asked", "question.answered"})


class AgentContextEventHandlers:
    """Event bodies; the host class (`AgentContext`) declares the fields read here."""

    # Host fields (annotation only; a same-name annotation on the concrete class wins).
    epoch: ContextEpoch | None
    latest_sequence: int
    messages: list[TextMessage]
    metadata: dict[str, Any]
    runtime_state: dict[str, Any]
    _blocked_native_runs: Any
    _message_run_ids: Any
    _native_replaced_hashes: Any
    _native_replaced_occurrences: Any

    def _apply_fork_seed(self, payload: dict[str, Any]) -> None:
        seed = payload.get("summary_seed")
        if not isinstance(seed, dict):
            raise ValueError("session.forked summary_seed must be an object")
        raw_messages = seed.get("messages")
        context_epoch = seed.get("contextEpoch")
        if not isinstance(raw_messages, list) or not isinstance(context_epoch, str) or not context_epoch:
            raise ValueError("session.forked summary_seed requires messages and child contextEpoch")

        messages: list[TextMessage] = []
        for raw_message in raw_messages:
            if not isinstance(raw_message, dict):
                raise ValueError("session.forked summary_seed message must be an object")
            role = raw_message.get("role")
            content = raw_message.get("content")
            if role not in {"human", "ai", "tool"} or not isinstance(content, str):
                raise ValueError("session.forked summary_seed message has invalid role/content")
            # Contract §9: seeds carry only role/content — tool messages
            # degrade explicitly (no id) instead of fabricating a pair.
            messages.append(message_from_dict(raw_message))

        summary = seed.get("summary", "")
        summary_hash = seed.get("summaryHash", "")
        if not isinstance(summary, str) or not isinstance(summary_hash, str):
            raise ValueError("session.forked summary and summaryHash must be strings")
        if bool(summary.strip()) != bool(summary_hash.strip()):
            raise ValueError("session.forked summary and summaryHash must be present together")

        previous = self.epoch or ContextEpoch(epoch_id="", baseline_hash="", system_messages=[])
        system_messages = previous.system_messages
        if summary:
            system_messages = ["Conversation summary of compacted history:", summary]
        self.messages = messages
        self.runtime_state.clear()
        self.epoch = ContextEpoch(
            epoch_id=context_epoch,
            baseline_hash=previous.baseline_hash,
            system_messages=system_messages,
            sources=previous.sources,
            source_hash=previous.source_hash,
            summary_hash=summary_hash,
            l1_rendered=previous.l1_rendered,
            l1_root_id=previous.l1_root_id,
            env_branch=previous.env_branch,
            env_head=previous.env_head,
            env_is_repository=previous.env_is_repository,
            l1_status=previous.l1_status,
            env_status=previous.env_status,
            env_observed_at=previous.env_observed_at,
            env_cwd=previous.env_cwd,
            env_platform=previous.env_platform,
            env_shell=previous.env_shell,
            env_roots=previous.env_roots,
        )

    def _apply_session_forked(self, payload: dict[str, Any]) -> None:
        forked_from: dict[str, str] = {}
        if payload.get("source_session_id"):
            forked_from["source_session_id"] = payload["source_session_id"]
        if payload.get("anchor_message_id"):
            forked_from["anchor_message_id"] = payload["anchor_message_id"]
        self.metadata["forked_from"] = forked_from
        if "summary_seed" in payload:
            self._apply_fork_seed(payload)

    def _apply_tool_called(self, payload: dict[str, Any]) -> None:
        """Contract §6: merge consecutive declarations into one ai message.

        A payload without a resolvable call id must NOT fabricate a pair —
        it degrades to an explicit ai text fact (no tool_calls entry).
        """
        call_id = _pairing_field(payload, "toolCallId", "call_id")
        tool_name = _pairing_field(payload, "toolName", "tool_name") or "unknown"
        raw_arguments = payload.get("arguments")
        if raw_arguments is None:
            raw_arguments = payload.get("tool_input")
        arguments = bound_tool_arguments(raw_arguments)
        if not call_id:
            fact = f"[unpaired tool call: {tool_name}] {compact_json(arguments)}"
            self.messages.append(TextMessage(role="ai", content=fact, degraded=True))
            return
        ref = ToolCallRef(call_id=call_id, tool_name=tool_name, arguments=arguments)
        last = self.messages[-1] if self.messages else None
        if isinstance(last, TextMessage) and last.role == "ai" and last.tool_calls:
            self.messages[-1] = replace(last, tool_calls=(*last.tool_calls, ref))
        else:
            self.messages.append(TextMessage(role="ai", content="", tool_calls=(ref,)))

    def _apply_tool_called_event(self, payload: dict[str, Any]) -> None:
        """`tool.called`: runtime keeps its existing shape, history gets the declaration."""
        self.runtime_state.setdefault("tool_calls", []).append(
            {
                "call_id": _pairing_field(payload, "toolCallId", "call_id") or None,
                "tool_name": _pairing_field(payload, "toolName", "tool_name") or None,
                "tool_input": payload.get("arguments", payload.get("tool_input", {})),
            }
        )
        self._apply_tool_called(payload)

    def _add_tool_result_message(self, payload: dict[str, Any]) -> None:
        """Contract §3/§5: pairing fields + shape-based content, always appended.

        Unlike `_add_message_from_payload`, an EMPTY result is still a real
        result — it must not be silently dropped.
        """
        call_id = _pairing_field(payload, "toolCallId", "call_id")
        parsed = parse_tool_result(payload.get("result"))
        status = str(payload.get("status") or "completed")
        self.messages.append(
            TextMessage(
                role="tool",
                content=parsed.content,
                tool_call_id=call_id,
                tool_name=_pairing_field(payload, "toolName", "tool_name"),
                status=status,
                truncated=parsed.truncated,
                artifact_ref=parsed.artifact_ref,
                artifact_status=parsed.artifact_status,
                size_bytes=parsed.size_bytes,
                error_code=parsed.error_code,
                legacy_normalized=parsed.legacy_normalized,
                degraded=not call_id,
                origin_sequence=self.latest_sequence,
            )
        )

    def _add_message_from_payload(self, payload: dict[str, Any], role: str) -> None:
        content = ""
        if isinstance(payload.get("message"), dict):
            content = payload["message"].get("content", "")
            role = payload["message"].get("role", role)
        elif payload.get("content"):
            content = payload["content"]
        elif payload.get("result"):
            result = payload["result"]
            content = result.get("content", str(result)) if isinstance(result, dict) else str(result)
        elif payload.get("token"):
            content = payload["token"]
        if content:
            # Contract §5 roles are closed-vocabulary; normalize anything else
            # the same way message_from_dict does instead of storing it.
            valid_roles: dict[str, MessageRole] = {"system": "system", "human": "human", "ai": "ai", "tool": "tool"}
            resolved_role = valid_roles.get(role, "human")
            self.messages.append(TextMessage(role=resolved_role, content=content, origin_sequence=self.latest_sequence))

    def _apply_epoch_event(self, payload: dict[str, Any]) -> None:
        """`epoch.started` / `epoch.replaced`: keep the observed env/source state.

        CP setEpoch passthrough honors payload keys, else previous.
        """
        prev_epoch = self.epoch
        self.epoch = ContextEpoch(
            epoch_id=payload.get("epoch_id", ""),
            baseline_hash=payload.get("baseline_hash", ""),
            system_messages=payload.get("system_messages", []),
            sources=[
                ContextSource(
                    key=s["key"],
                    source_type=s.get("source_type", "agents_md"),
                    content=str(s.get("content") or ""),
                    content_hash=str(s.get("content_hash") or ""),
                )
                for s in payload.get("sources", [])
                if isinstance(s, dict)
            ],
            source_hash=payload.get("source_hash", payload.get("baseline_hash", "")),
            summary_hash=payload.get("summary_hash", ""),
            l1_rendered=payload.get("l1_rendered", ""),
            l1_status=payload.get("l1_status", prev_epoch.l1_status if prev_epoch else ""),
            l1_root_id=payload.get("l1_root_id", prev_epoch.l1_root_id if prev_epoch else ""),
            env_branch=prev_epoch.env_branch if prev_epoch else "",
            env_head=prev_epoch.env_head if prev_epoch else "",
            env_is_repository=prev_epoch.env_is_repository if prev_epoch else False,
            env_status=payload.get("env_status", prev_epoch.env_status if prev_epoch else ""),
            env_observed_at=payload.get("env_observed_at", prev_epoch.env_observed_at if prev_epoch else ""),
            env_cwd=payload.get("env_cwd", prev_epoch.env_cwd if prev_epoch else None),
            env_platform=payload.get("env_platform", prev_epoch.env_platform if prev_epoch else None),
            env_shell=payload.get("env_shell", prev_epoch.env_shell if prev_epoch else None),
            env_roots=(
                {
                    str(root_id): dict(facts)
                    for root_id, facts in payload.get("env_roots", {}).items()
                    if isinstance(root_id, str) and isinstance(facts, dict)
                }
                if isinstance(payload.get("env_roots"), dict)
                else (prev_epoch.env_roots if prev_epoch else {})
            ),
        )

    def _apply_compaction_event(self, payload: dict[str, Any]) -> None:
        """`compaction.applied` / `compaction.manual_applied`.

        Summary lives only in epoch.system_messages (SUM); messages is truncated to the
        keep-recent tail and never receives the summary (no double-write). The manual
        compaction type applies identically — both carry the same payload.
        """
        keep_from = max(0, len(self.messages) - 10)
        self._blocked_native_runs.update(
            self._message_run_ids[id(message)]
            for message in self.messages[:keep_from]
            if id(message) in self._message_run_ids and message.role in {"ai", "tool"}
        )
        self.messages = list(self.messages[keep_from:])
        prev = self.epoch or ContextEpoch(epoch_id="", baseline_hash="", system_messages=[])
        self.epoch = ContextEpoch(
            epoch_id=payload.get("contextEpoch", prev.epoch_id),
            baseline_hash=prev.baseline_hash,
            system_messages=[
                "Conversation summary of compacted history:",
                payload.get("summary", ""),
            ],
            sources=prev.sources,
            source_hash=prev.source_hash,
            summary_hash=payload.get("summaryHash", ""),
            l1_rendered=prev.l1_rendered,
            # Compaction must not drop env/source state
            # (mirrors CP applyCompaction — replay parity, current-state §2).
            l1_status=prev.l1_status,
            l1_root_id=prev.l1_root_id,
            env_branch=prev.env_branch,
            env_head=prev.env_head,
            env_is_repository=prev.env_is_repository,
            env_status=prev.env_status,
            env_observed_at=prev.env_observed_at,
            env_cwd=prev.env_cwd,
            env_platform=prev.env_platform,
            env_shell=prev.env_shell,
            env_roots=prev.env_roots,
        )

    def _apply_env_updated(self, payload: dict[str, Any]) -> None:
        prev = self.epoch or ContextEpoch(epoch_id="", baseline_hash="", system_messages=[])
        env_roots = dict(prev.env_roots)
        if isinstance(payload.get("env_roots"), dict):
            env_roots = {
                str(root_id): dict(facts)
                for root_id, facts in payload["env_roots"].items()
                if isinstance(root_id, str) and isinstance(facts, dict)
            }
        root_id = str(payload.get("root_id") or "")
        working_root_id = str(payload.get("working_root_id") or "")
        working_projection = not root_id or not working_root_id or root_id == working_root_id
        self.epoch = ContextEpoch(
            epoch_id=prev.epoch_id,
            baseline_hash=prev.baseline_hash,
            system_messages=prev.system_messages,
            sources=prev.sources,
            source_hash=prev.source_hash,
            summary_hash=prev.summary_hash,
            l1_rendered=prev.l1_rendered,
            env_branch=payload.get("branch", prev.env_branch) if working_projection else prev.env_branch,
            env_head=payload.get("head", prev.env_head) if working_projection else prev.env_head,
            env_is_repository=bool(payload.get("is_repository", prev.env_is_repository))
            if working_projection
            else prev.env_is_repository,
            # New keys copy-on-present (mirror CP applyEnvUpdated);
            # unmarked events preserve the previous state/fact values.
            l1_status=prev.l1_status,
            l1_root_id=prev.l1_root_id,
            env_status=payload.get("env_status", prev.env_status) if working_projection else prev.env_status,
            env_observed_at=payload.get("env_observed_at", prev.env_observed_at)
            if working_projection
            else prev.env_observed_at,
            env_cwd=payload.get("env_cwd", prev.env_cwd) if working_projection else prev.env_cwd,
            env_platform=payload.get("env_platform", prev.env_platform) if working_projection else prev.env_platform,
            env_shell=payload.get("env_shell", prev.env_shell) if working_projection else prev.env_shell,
            env_roots=env_roots,
        )

    def _apply_taskplan_event(self, event_type: str, payload: dict[str, Any]) -> None:
        if event_type == "taskplan.created":
            self._apply_taskplan_created(payload)
        elif event_type == "taskplan.updated":
            self._apply_taskplan_updated(payload)
        elif event_type == "taskplan.item_added":
            self._apply_taskplan_item_added(payload)
        else:
            self._apply_taskplan_item_changed(event_type, payload)

    def _apply_taskplan_created(self, payload: dict[str, Any]) -> None:
        self.metadata["task_plan"] = {
            "run_id": payload.get("run_id"),
            "goal": payload.get("goal", ""),
            "items": [],
            "current_item_id": None,
            "state": "active",
        }

    def _apply_taskplan_updated(self, payload: dict[str, Any]) -> None:
        tp = self.metadata.get("task_plan", {})
        if "goal" in payload:
            tp["goal"] = payload["goal"]
        if "state" in payload:
            tp["state"] = payload["state"]
        if "current_item_id" in payload:
            tp["current_item_id"] = payload["current_item_id"]
        self.metadata["task_plan"] = tp

    def _apply_taskplan_item_added(self, payload: dict[str, Any]) -> None:
        tp = self.metadata.get("task_plan", {"items": []})
        items = tp.get("items", [])
        items.append(
            {
                "id": payload.get("item_id"),
                "title": payload.get("title", ""),
                "status": "pending",
                "position": len(items),
            }
        )
        tp["items"] = items
        self.metadata["task_plan"] = tp

    def _apply_taskplan_item_changed(self, event_type: str, payload: dict[str, Any]) -> None:
        tp = self.metadata.get("task_plan", {"items": []})
        item_id = payload.get("item_id")
        for item in tp.get("items", []):
            if item.get("id") == item_id:
                if event_type == "taskplan.item_completed":
                    item["status"] = "completed"
                    item["evidence"] = payload.get("evidence", "")
                else:
                    if "status" in payload:
                        item["status"] = payload["status"]
                    if "evidence" in payload:
                        item["evidence"] = payload["evidence"]
                break
        self.metadata["task_plan"] = tp

    def _apply_question_event(self, event_type: str, payload: dict[str, Any]) -> None:
        if event_type == "question.asked":
            questions = self.metadata.setdefault("questions", [])
            questions.append(
                {
                    "id": payload.get("question_id"),
                    "text": payload.get("text", ""),
                    "status": "pending",
                }
            )
            return
        question_id = payload.get("question_id")
        for q in self.metadata.get("questions", []):
            if q.get("id") == question_id:
                q["status"] = "answered"
                q["answer"] = payload.get("answer", "")
                break

    def _apply_assistant_responded(self, payload: dict[str, Any], run_id: str, sequence: int) -> None:
        """Durable assistant reply; applied identically to llm.token (same conversation).

        A native carrier replaces the run's ai/tool history in place: the replaced bodies
        cannot be resurrected, and the durable copy keeps their hashes/occurrences as the
        prune targets.
        """
        raw_message = payload.get("message")
        if not (
            isinstance(raw_message, dict)
            and any(key in raw_message for key in ("apiTypeId", "apiTypeVersion", "nativeRecords"))
        ):
            self._add_message_from_payload(payload, "ai")
            return
        native_message = replace(message_from_dict(raw_message), origin_sequence=sequence)
        if not run_id:
            raise ValueError("Native history requires existing Run identity")
        replaced_messages = [
            message
            for message in self.messages
            if message.role in {"ai", "tool"} and self._message_run_ids.get(id(message)) == run_id
        ]
        occurrences = {(message.origin_sequence, message.tool_call_id) for message in replaced_messages}
        for message in replaced_messages:
            occurrences.update(self._native_replaced_occurrences.get(id(message), set()))
        self._native_replaced_hashes[id(native_message)] = {
            hashlib.sha256(message.content.encode("utf-8", errors="replace")).hexdigest()
            for message in replaced_messages
        }
        for message in replaced_messages:
            self._native_replaced_hashes[id(native_message)].update(
                self._native_replaced_hashes.get(id(message), set())
            )
        self.messages = [
            message
            for message in self.messages
            if message.role not in {"ai", "tool"} or self._message_run_ids.get(id(message)) != run_id
        ]
        if any(message.pruned for message in replaced_messages):
            self._blocked_native_runs.add(run_id)
        if run_id not in self._blocked_native_runs:
            self.messages.append(native_message)
            self._native_replaced_occurrences[id(native_message)] = occurrences
