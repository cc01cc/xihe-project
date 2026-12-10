"""Pure helpers extracted from `api/chat.py` (task-1335).

Bodies are moved verbatim; `api/chat.py` re-exports both names so existing
imports and monkeypatch targets keep resolving.
"""

from __future__ import annotations

from typing import Any
from uuid import UUID

from xihe_agent.agent_runner.spawn_join import SpawnJoinError, validate_child_results
from xihe_agent.context.skill_catalog import render_from_component_sources

#: task-2207: a workspace-less Session (`toolMode=none`) has no MCP client, so `skill_read`
#: is not in the tool table. An empty external grant in a workspace Session is still `workspace`.
#: A catalog injected then would advertise a capability that can never be used.
SKILL_CATALOG_SKIPPED_NONE = "skill_catalog_skipped_tool_mode_none"


def render_skill_catalog_for_mode(
    tool_mode: str, context: Any, component_sources: Any
) -> tuple[str, dict[str, Any]]:
    """Render the skill slot only for a run that also has the reader tool.

    The listing and `skill_read` are one layer. All four `none` sources (API default,
    workspace-less Session, scheduled wake default, non-workspace ChatPanel) land here;
    suppressing the listing in one place keeps the directory and the tool table aligned.
    """
    if tool_mode == "none":
        return "", {
            "components": 0,
            "componentStatuses": [],
            "cpDiagnostics": [],
            "cpTruncated": False,
            "items": 0,
            "status": "skipped",
            "charged": 0,
            "truncated": False,
            "diagnostics": [SKILL_CATALOG_SKIPPED_NONE],
        }
    return render_from_component_sources(context, component_sources)


_CONTINUATION_FIELDS = frozenset(
    {
        "mode",
        "sourceRunId",
        "continuationRunId",
        "lineageId",
        "threadId",
        "checkpointId",
        "eventSequence",
        "branchId",
        "completedToolCallIds",
    }
)

#: task-2274: the spawn-join side channel. Optional so an existing CP that never spawns
#: joins stays byte-compatible; only `resume_pending` may carry it.
_CONTINUATION_OPTIONAL_FIELDS = frozenset({"childResults"})


def _validate_continuation(value: Any, *, run_id: str, content: str) -> dict[str, Any] | None:
    if value is None:
        return None
    if not isinstance(content, str) or not isinstance(value, dict):
        raise ValueError("continuation envelope is invalid")
    if not _CONTINUATION_FIELDS.issubset(value) or set(value) - _CONTINUATION_FIELDS - _CONTINUATION_OPTIONAL_FIELDS:
        raise ValueError("continuation envelope is invalid")
    mode = value.get("mode")
    if mode not in {"resume_pending", "append_user_turn"}:
        raise ValueError("continuation mode is invalid")
    uuid_fields = ("sourceRunId", "continuationRunId", "lineageId", "threadId", "branchId")
    normalized: dict[str, str] = {}
    for field in uuid_fields:
        raw = value.get(field)
        if not isinstance(raw, str):
            raise ValueError("continuation identity is invalid")
        try:
            parsed = str(UUID(raw)).lower()
        except ValueError as exc:
            raise ValueError("continuation identity is invalid") from exc
        if parsed != raw:
            raise ValueError("continuation identity is not canonical")
        normalized[field] = parsed
    checkpoint_id = value.get("checkpointId")
    if (
        not isinstance(checkpoint_id, str)
        or not checkpoint_id
        or len(checkpoint_id) > 128
        or not checkpoint_id.isprintable()
    ):
        raise ValueError("continuation checkpoint identity is invalid")
    event_sequence = value.get("eventSequence")
    if type(event_sequence) is not int or event_sequence < 0:
        raise ValueError("continuation event cursor is invalid")
    completed = value.get("completedToolCallIds")
    if not isinstance(completed, list) or len(completed) > 256:
        raise ValueError("continuation side-effect IDs are invalid")
    if any(
        not isinstance(item, str) or not item or len(item) > 128 or not item.isprintable() for item in completed
    ) or len(set(completed)) != len(completed):
        raise ValueError("continuation side-effect IDs are invalid")
    if normalized["continuationRunId"] != run_id:
        raise ValueError("continuation Run identity does not match request")
    if mode == "resume_pending" and content:
        raise ValueError("resume_pending cannot include a user turn")
    if mode == "append_user_turn" and not content.strip():
        raise ValueError("append_user_turn requires one user turn")
    child_results: list[dict[str, Any]] | None = None
    if "childResults" in value:
        if mode != "resume_pending":
            raise ValueError("childResults require resume_pending")
        try:
            child_results = validate_child_results(value.get("childResults"))
        except SpawnJoinError as exc:
            raise ValueError("continuation childResults are invalid") from exc
    return {
        **value,
        **normalized,
        "checkpointId": checkpoint_id,
        "eventSequence": event_sequence,
        "completedToolCallIds": list(completed),
        **({"childResults": child_results} if child_results is not None else {}),
    }




def xh_context_slots(skill_catalog: str = "", agent_memory: str = "") -> dict[str, str]:
    """PLAN-0632 Gate G-0: the single producer seam for the two context-block slots.

    `skill_catalog` and `agent_memory` are model-visible slots declared in
    ``llm.api_request.VARIABLES`` (mirrored by CP ``ApiRequestValidator.SCALARS`` and pinned
    by ``spec/fixtures/xh-variables.json``). The skills listing is filled in by PLAN-0628
    (``context.skill_catalog.render_from_component_sources``); memory by PLAN-0629.

    Two rules keep this from becoming a silent hole:

    * the keys are ALWAYS present, so a template that references a slot can never fall through
      to ``MISSING_VARIABLE`` just because a producer is unfinished — a run with no skills
      passes ``""``, which renders as nothing; and
    * a slot that is genuinely missing from the map still raises ``MISSING_VARIABLE`` in
      ``render_request`` - emptiness here is declared, not inferred from an absent key.
    """

    return {"skill_catalog": skill_catalog, "agent_memory": agent_memory}


#: task-83 (D-1869): addressee frame for wake-created runs.
#:
#: The measured cause is the transcript, not the identity plumbing: a woken run receives the
#: dispatcher's own first-person turns as its history (20 xhLead-authored assistant messages
#: preceded one such run, 4 of them in "我（派发方）… 派给 <peer>" voice) while both principals
#: CP-resolved instructions come out byte-identical, so nothing in its input says it is the
#: addressee. The frame is assembled here, on the text handed to the model only: the
#: CP-owned instructions baseline stays untouched (PLAN-0416 keeps that slot CP-owned),
#: no participant names are embedded, and the durable admitted prompt stays the raw text so
#: the audit still records what CP actually delivered.
WAKEE_ADDRESSEE_FRAME = (
    "[本轮你是被点名的一方] 下面这件事由会话里的另一位 agent 交给你执行。你不是派发方：\n"
    "1. 直接做这件事，只报告你自己做了什么——读了哪些路径、跑了哪些命令、产出哪些工件。\n"
    "2. 不要复述或改写派发话术，不要出现「派给某某」「我（派发方）」这类把任务又交出去的说法。\n"
    "3. 不要用它把同一件事再派给别人；那只会让任务在原地打转。\n\n"
)


def model_input_content(content: str, parent_run_id: str | None) -> str:
    """Return the text handed to the model for this run (task-83).

    A wake-created run (CP sends a non-empty parentRunId) gets the addressee frame in front
    of the delivered instruction; a root run is untouched. Kept as a function so both
    branches are assertable without driving the whole endpoint.
    """
    if not parent_run_id:
        return content
    return WAKEE_ADDRESSEE_FRAME + content
