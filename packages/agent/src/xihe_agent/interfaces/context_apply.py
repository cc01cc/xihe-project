"""Support module split out of `context.py` (task-1335).

Moved verbatim; the original module re-exports these names so existing
imports keep resolving.
"""

from __future__ import annotations

from dataclasses import replace
from typing import TYPE_CHECKING, Any, cast

from xihe_agent.interfaces.context_epoch import (
    ContextEpoch,
    ContextSource,
    _derive_l1_status,
    _epoch_has_content,
    _pairing_field,
    bound_tool_arguments,
    compact_json,
    message_from_dict,
    parse_tool_result,
)
from xihe_agent.interfaces.event import Event
from xihe_agent.interfaces.message import MessageRole, TextMessage, ToolCallRef

if TYPE_CHECKING:  # the runtime class is the re-export host; only the name is needed here
    from xihe_agent.interfaces.context import AgentContext


class AgentContextApplyMixin:
    """Methods moved out of AgentContext.

    The host class (`AgentContext`) declares the fields below; this mixin only
    reads them, so they are restated here as the mixin's own attribute surface
    (a same-name annotation on the concrete class wins at runtime).
    """

    # Host fields (annotation only).
    aggregate_id: str
    branch_id: str
    epoch: ContextEpoch | None

    def set_latest_sequence(self, sequence: int) -> AgentContext:
        raise NotImplementedError

    def clear_runtime_state(self) -> AgentContext:
        raise NotImplementedError
    latest_sequence: int
    messages: list[TextMessage]
    metadata: dict[str, Any]
    runtime_state: dict[str, Any]
    # Host-private counters.
    _blocked_native_runs: Any
    _message_run_ids: Any
    _native_replaced_hashes: Any
    _native_replaced_occurrences: Any

    def __init__(self, *args: Any, **kwargs: Any) -> None:
        # Never instantiated on its own: the concrete class provides __init__.
        raise NotImplementedError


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
            # Contract §9: seeds only carry role/content today — tool messages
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


    def _add_tool_result_message(self, payload: dict[str, Any]) -> None:
        """Contract §3/§5: pairing fields + shape-based content, always appended.

        Unlike `_add_message_from_payload`, an EMPTY result is still a real
        result (V12) — it must not be silently dropped.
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


    def _apply_prune_tombstones(self, payload: dict[str, Any]) -> None:
        import hashlib

        tombstones = payload.get("tombstones") or []
        if not tombstones:
            return
        pruned_hashes = {t["content_hash"] for t in tombstones if isinstance(t, dict) and t.get("content_hash")}
        targets = [
            (
                t["sequence"] if type(t.get("sequence")) is int and t["sequence"] > 0 else 0,
                str(t.get("tool_call_id") or ""),
            )
            for t in tombstones
            if isinstance(t, dict)
        ]
        precise = any(sequence or call_id for sequence, call_id in targets)
        if not precise and not pruned_hashes:
            return

        def occurrence_hit(sequence: int, call_id: str) -> bool:
            # A known event sequence is authoritative. Preserve each tuple:
            # reusing a tool-call id in another Run must not widen this target.
            return any(
                sequence == target_sequence and (not target_call_id or call_id == target_call_id)
                if target_sequence
                else bool(target_call_id and call_id == target_call_id)
                for target_sequence, target_call_id in targets
            )

        def hit(message: TextMessage) -> bool:
            if precise:
                return occurrence_hit(message.origin_sequence, message.tool_call_id) or any(
                    occurrence_hit(sequence, call_id)
                    for sequence, call_id in self._native_replaced_occurrences.get(id(message), set())
                )
            digest = hashlib.sha256(message.content.encode("utf-8", errors="replace")).hexdigest()
            return digest in pruned_hashes or bool(self._native_replaced_hashes.get(id(message), set()) & pruned_hashes)

        placeholder = "[old tool result cleared]"
        retained: list[TextMessage] = []
        for message in self.messages:
            if not precise and message.native_records is None and message.role != "tool":
                retained.append(message)
                continue
            if not hit(message):
                retained.append(message)
                continue
            run_id = self._message_run_ids.get(id(message))
            if run_id:
                self._blocked_native_runs.add(run_id)
            if message.native_records is not None or message.role != "tool":
                continue
            if not message.content.strip() or message.content.startswith("[old tool result"):
                retained.append(message)
            else:
                retained.append(replace(message, content=placeholder, pruned=True))
        self.messages = retained


    def _apply_source_changed(self, payload: dict[str, Any]) -> None:
        status = payload.get("status", "updated")
        # PLAN-0382 (spec §3/§5): canonical l1_status — new key wins, legacy
        # events derive (created/updated→ok, failed/missing/unavailable direct).
        l1_status = _derive_l1_status(payload, status)
        prev = self.epoch or ContextEpoch(epoch_id="", baseline_hash="", system_messages=[])
        if l1_status in ("failed", "missing", "unavailable"):
            # Q2=A fail-closed family: clear the slot WITH its state mark and
            # drop the legacy `sources` array too — replay must never fall back
            # to it unmarked (BL-48). Env facts survive the clear.
            self.epoch = ContextEpoch(
                epoch_id=prev.epoch_id,
                baseline_hash="",
                system_messages=prev.system_messages,
                sources=[],
                source_hash="",
                summary_hash=prev.summary_hash,
                l1_rendered="",
                l1_status=l1_status,
                l1_root_id=str(payload.get("root_id") or payload.get("working_root_id")
                              or prev.l1_root_id or ""),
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
            self.metadata["context_sources"] = {
                "status": status,
                "source_hash": "",
            }
            return
        sources = [
            ContextSource(
                key=s.get("key", ""),
                source_type=s.get("source_type", "agents_md"),
                content=s.get("content", ""),
                content_hash=s.get("content_hash", ""),
            )
            for s in payload.get("sources", [])
            if isinstance(s, dict)
        ]
        source_hash = payload.get("source_hash", payload.get("baseline_hash", ""))
        self.epoch = ContextEpoch(
            epoch_id=prev.epoch_id,
            baseline_hash=source_hash,
            system_messages=prev.system_messages,
            sources=sources,
            source_hash=source_hash,
            summary_hash=prev.summary_hash,
            l1_rendered=payload.get("rendered_text", ""),
            l1_status=l1_status,
            l1_root_id=str(payload.get("root_id") or payload.get("working_root_id")
                          or prev.l1_root_id or ""),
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
        self.metadata["context_sources"] = {
            "status": status,
            "source_hash": source_hash,
        }


    def apply_event(self, event: Event) -> AgentContext:
        """Apply a domain event to reconstruct this context snapshot."""
        self.set_latest_sequence(event.sequence)
        payload = event.payload
        event_type = event.type
        before_messages = {id(message) for message in self.messages}
        run_id = str(payload.get("runId") or event.correlation_id or "")

        if event_type == "session.created":
            self.metadata.setdefault("workspace_id", payload.get("workspace_id"))
            self.metadata.setdefault("user_id", payload.get("user_id"))
            if payload.get("epoch_id"):
                self.epoch = ContextEpoch(
                    epoch_id=payload["epoch_id"],
                    baseline_hash=payload.get("baseline_hash", ""),
                    system_messages=payload.get("system_messages", []),
                )
        elif event_type == "prompt.admitted":
            self._add_message_from_payload(payload, "human")
        elif event_type == "llm.token":
            self._add_message_from_payload(payload, "ai")
        elif event_type == "assistant.responded":
            # PLAN-294 M1: durable assistant reply (decision #2/#6). Applied
            # identically to llm.token so snapshots reconstruct the same
            # conversation either way.
            raw_message = payload.get("message")
            if isinstance(raw_message, dict) and any(
                key in raw_message for key in ("apiTypeId", "apiTypeVersion", "nativeRecords")
            ):
                native_message = replace(message_from_dict(raw_message), origin_sequence=event.sequence)
                if not run_id:
                    raise ValueError("Native history requires existing Run identity")
                import hashlib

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
                    for message in self.messages
                    if message.role in {"ai", "tool"} and self._message_run_ids.get(id(message)) == run_id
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
            else:
                self._add_message_from_payload(payload, "ai")
        elif event_type == "tool.result":
            # PLAN-0381 T1.1/T1.5: pairing fields + shape-based result read.
            self._add_tool_result_message(payload)
        elif event_type == "tool.called":
            # PLAN-0381 T1.1: assistant tool-call declaration joins history
            # (contract §6 merge rule) — runtime_state keeps its legacy shape.
            self.runtime_state.setdefault("tool_calls", []).append(
                {
                    "call_id": _pairing_field(payload, "toolCallId", "call_id") or None,
                    "tool_name": _pairing_field(payload, "toolName", "tool_name") or None,
                    "tool_input": payload.get("arguments", payload.get("tool_input", {})),
                }
            )
            self._apply_tool_called(payload)
        elif event_type == "context.source_changed":
            # PLAN-0340: replace L1 half of epoch; never append into messages.
            self._apply_source_changed(payload)
        elif event_type in ("epoch.started", "epoch.replaced"):
            # PLAN-0382 T2.1: a new epoch keeps the observed env/source state
            # (CP setEpoch passthrough honors payload keys, else previous).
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
                l1_root_id=payload.get(
                    "l1_root_id", prev_epoch.l1_root_id if prev_epoch else ""
                ),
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
        elif event_type == "runtime.state_cleared":
            self.clear_runtime_state()
        elif event_type == "session.forked":
            forked_from: dict[str, str] = {}
            if payload.get("source_session_id"):
                forked_from["source_session_id"] = payload["source_session_id"]
            if payload.get("anchor_message_id"):
                forked_from["anchor_message_id"] = payload["anchor_message_id"]
            self.metadata["forked_from"] = forked_from
            if "summary_seed" in payload:
                self._apply_fork_seed(payload)
        elif event_type in ("compaction.applied", "compaction.manual_applied"):
            # PLAN-0341 T1.4 (V4): summary lives only in epoch.system_messages
            # (SUM). messages is truncated to the keep-recent tail — never
            # receives the summary (no double-write).
            # PLAN-0410 D7-B1=C: manual compaction writes the branch-targeted
            # type but applies identically — both types carry the same payload.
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
                # PLAN-0382 T2.1: compaction must not drop env/source state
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
        elif event_type == "context.prune":
            # PLAN-0341 T1.2: anti-resurrection — replace matching tool results
            # with the placeholder so replay cannot restore pruned content.
            self._apply_prune_tombstones(payload)
        elif event_type == "context.env_updated":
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
            working_projection = (
                not root_id or not working_root_id or root_id == working_root_id
            )
            self.epoch = ContextEpoch(
                epoch_id=prev.epoch_id,
                baseline_hash=prev.baseline_hash,
                system_messages=prev.system_messages,
                sources=prev.sources,
                source_hash=prev.source_hash,
                summary_hash=prev.summary_hash,
                l1_rendered=prev.l1_rendered,
                env_branch=payload.get("branch", prev.env_branch)
                if working_projection else prev.env_branch,
                env_head=payload.get("head", prev.env_head)
                if working_projection else prev.env_head,
                env_is_repository=bool(payload.get("is_repository", prev.env_is_repository))
                if working_projection else prev.env_is_repository,
                # PLAN-0382: new keys copy-on-present (mirror CP applyEnvUpdated);
                # legacy events preserve the previous state/fact values.
                l1_status=prev.l1_status,
                l1_root_id=prev.l1_root_id,
                env_status=payload.get("env_status", prev.env_status)
                if working_projection else prev.env_status,
                env_observed_at=payload.get("env_observed_at", prev.env_observed_at)
                if working_projection else prev.env_observed_at,
                env_cwd=payload.get("env_cwd", prev.env_cwd)
                if working_projection else prev.env_cwd,
                env_platform=payload.get("env_platform", prev.env_platform)
                if working_projection else prev.env_platform,
                env_shell=payload.get("env_shell", prev.env_shell)
                if working_projection else prev.env_shell,
                env_roots=env_roots,
            )
        elif event_type == "taskplan.created":
            self.metadata["task_plan"] = {
                "run_id": payload.get("run_id"),
                "goal": payload.get("goal", ""),
                "items": [],
                "current_item_id": None,
                "state": "active",
            }
        elif event_type == "taskplan.updated":
            tp = self.metadata.get("task_plan", {})
            if "goal" in payload:
                tp["goal"] = payload["goal"]
            if "state" in payload:
                tp["state"] = payload["state"]
            if "current_item_id" in payload:
                tp["current_item_id"] = payload["current_item_id"]
            self.metadata["task_plan"] = tp
        elif event_type == "taskplan.item_added":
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
        elif event_type == "taskplan.item_updated":
            tp = self.metadata.get("task_plan", {"items": []})
            item_id = payload.get("item_id")
            for item in tp.get("items", []):
                if item.get("id") == item_id:
                    if "status" in payload:
                        item["status"] = payload["status"]
                    if "evidence" in payload:
                        item["evidence"] = payload["evidence"]
                    break
            self.metadata["task_plan"] = tp
        elif event_type == "taskplan.item_completed":
            tp = self.metadata.get("task_plan", {"items": []})
            item_id = payload.get("item_id")
            for item in tp.get("items", []):
                if item.get("id") == item_id:
                    item["status"] = "completed"
                    item["evidence"] = payload.get("evidence", "")
                    break
            self.metadata["task_plan"] = tp
        elif event_type == "question.asked":
            questions = self.metadata.setdefault("questions", [])
            questions.append(
                {
                    "id": payload.get("question_id"),
                    "text": payload.get("text", ""),
                    "status": "pending",
                }
            )
        elif event_type == "question.answered":
            question_id = payload.get("question_id")
            for q in self.metadata.get("questions", []):
                if q.get("id") == question_id:
                    q["status"] = "answered"
                    q["answer"] = payload.get("answer", "")
                    break
        for message in self.messages:
            if id(message) not in before_messages and run_id:
                self._message_run_ids[id(message)] = run_id
        live_ids = {id(message) for message in self.messages}
        self._message_run_ids = {key: value for key, value in self._message_run_ids.items() if key in live_ids}
        self._native_replaced_hashes = {
            key: value for key, value in self._native_replaced_hashes.items() if key in live_ids
        }
        self._native_replaced_occurrences = {
            key: value for key, value in self._native_replaced_occurrences.items() if key in live_ids
        }
        return cast("AgentContext", self)

    @classmethod
    def from_snapshot(cls, snapshot: dict[str, Any]) -> AgentContext:
        # `cls` is the concrete `AgentContext` at runtime; mypy only sees this
        # mixin here, so the construction site is typed through `Any`.
        host: Any = cls
        ctx: Any = host(
            aggregate_id=snapshot["aggregate_id"],
            latest_sequence=snapshot.get("latest_sequence", 0),
            runtime_state=snapshot.get("runtime_state", {}),
            metadata=snapshot.get("metadata", {}),
            branch_id=snapshot.get("branch_id", "") or "",
        )
        for raw in snapshot.get("messages", []):
            ctx.messages.append(message_from_dict(raw))
        epoch_raw = snapshot.get("epoch")
        # PLAN-0416 D2: see _epoch_has_content — an all-empty epoch object is
        # CP's placeholder, not a baseline, and must not become a ContextEpoch.
        if epoch_raw and _epoch_has_content(epoch_raw):
            raw_env_roots = epoch_raw.get("env_roots")
            env_roots = (
                {
                    str(root_id): dict(facts)
                    for root_id, facts in raw_env_roots.items()
                    if isinstance(root_id, str) and isinstance(facts, dict)
                }
                if isinstance(raw_env_roots, dict)
                else {}
            )
            ctx.epoch = ContextEpoch(
                epoch_id=epoch_raw.get("epoch_id", ""),
                baseline_hash=epoch_raw.get("baseline_hash", epoch_raw.get("source_hash", "")),
                system_messages=epoch_raw.get("system_messages", []),
                sources=[
                    ContextSource(
                        key=s.get("key", ""),
                        source_type=s.get("source_type", "agents_md"),
                        content=s.get("content", ""),
                        content_hash=s.get("content_hash", ""),
                    )
                    for s in epoch_raw.get("sources", epoch_raw.get("l1_sources", []))
                    if isinstance(s, dict) and s.get("key")
                ],
                source_hash=epoch_raw.get("source_hash", ""),
                summary_hash=epoch_raw.get("summary_hash", ""),
                l1_rendered=epoch_raw.get("l1_rendered", ""),
                # PLAN-0382: env/source state + Runtime facts round-trip
                # (absent keys keep the ""/None defaults → legacy inference).
                # The three legacy env fields finally round-trip too — they
                # were dropped on both codec ends before (current-state §2).
                env_branch=epoch_raw.get("env_branch", ""),
                env_head=epoch_raw.get("env_head", ""),
                env_is_repository=bool(epoch_raw.get("env_is_repository", False)),
                l1_status=epoch_raw.get("l1_status", ""),
                env_status=epoch_raw.get("env_status", ""),
                env_observed_at=epoch_raw.get("env_observed_at") or "",
                env_cwd=epoch_raw.get("env_cwd"),
                env_platform=epoch_raw.get("env_platform"),
                env_shell=epoch_raw.get("env_shell"),
                l1_root_id=str(epoch_raw.get("l1_root_id", "") or ""),
                env_roots=env_roots,
            )
        return ctx


    def _epoch_to_dict(self) -> dict[str, Any]:
        if self.epoch is None:
            return {}
        epoch = self.epoch
        out: dict[str, Any] = {
            "epoch_id": epoch.epoch_id,
            "baseline_hash": epoch.baseline_hash,
            "system_messages": epoch.system_messages,
            "source_hash": epoch.source_hash,
            "summary_hash": epoch.summary_hash,
            "l1_rendered": epoch.l1_rendered,
            "sources": [
                {
                    "key": s.key,
                    "source_type": s.source_type,
                    "content": s.content,
                    "content_hash": s.content_hash,
                }
                for s in epoch.sources
            ],
            "l1_sources": [
                {
                    "key": s.key,
                    "source_type": s.source_type,
                    "content": s.content,
                    "content_hash": s.content_hash,
                }
                for s in epoch.sources
            ],
        }
        # PLAN-0382: emit only non-default state/fact keys so an absent key
        # round-trips as absent (spec §5 legacy inference depends on absence).
        if epoch.env_branch:
            out["env_branch"] = epoch.env_branch
        if epoch.env_head:
            out["env_head"] = epoch.env_head
        if epoch.env_is_repository:
            out["env_is_repository"] = True
        if epoch.l1_status:
            out["l1_status"] = epoch.l1_status
        if epoch.l1_root_id:
            out["l1_root_id"] = epoch.l1_root_id
        if epoch.env_status:
            out["env_status"] = epoch.env_status
        if epoch.env_observed_at:
            out["env_observed_at"] = epoch.env_observed_at
        if epoch.env_cwd is not None:
            out["env_cwd"] = epoch.env_cwd
        if epoch.env_platform is not None:
            out["env_platform"] = epoch.env_platform
        if epoch.env_shell is not None:
            out["env_shell"] = epoch.env_shell
        if epoch.env_roots:
            out["env_roots"] = epoch.env_roots
        return out
