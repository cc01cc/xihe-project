"""Single event-key entry for the Agent module.

Business code references these constants instead of repeating wire or internal event names.
The root checker reads ``EventKey(...)`` declarations and validates ownership, duplicates and
cross-module conflicts.
"""

from dataclasses import dataclass

from xihe_agent.interfaces.event import EventType


@dataclass(frozen=True, slots=True)
class EventKey[KeyT: str]:
    key: KeyT
    owner: str
    kind: str


TOKEN = EventKey("token", "chat", "sse")
DONE = EventKey("done", "chat", "sse")
ERROR = EventKey("error", "chat", "sse")
USAGE = EventKey("usage", "chat", "sse")
STATUS = EventKey("status", "chat", "sse")
TOOL_CALL = EventKey("tool_call", "chat", "sse")
TOOL_RESULT = EventKey("tool_result", "chat", "sse")
LLM_USAGE = EventKey("llm_usage", "chat", "agent_event")

APPROVAL_REQUEST = EventKey("approval_request", "approval", "agent_event")
SESSION_QUESTION_ASKED = EventKey("session_question_asked", "notifications", "agent_event")

PROMPT_ADMITTED: EventKey[EventType] = EventKey("prompt.admitted", "context", "agent_event")
CONTEXT_PRUNE: EventKey[EventType] = EventKey("context.prune", "context", "agent_event")
ASSISTANT_RESPONDED: EventKey[EventType] = EventKey("assistant.responded", "chat", "agent_event")
TOOL_CALLED: EventKey[EventType] = EventKey("tool.called", "tool", "agent_event")
TOOL_RESULT_RECORDED: EventKey[EventType] = EventKey("tool.result", "tool", "agent_event")

# task-1660: canonical log key retiring the BL-303 alias `agent_context_truncated`
# (alias window closed 2026-11-19).
CONTEXT_TRUNCATED = EventKey("context_truncated", "context", "log")


EVENT_KEYS = (
    TOKEN,
    DONE,
    ERROR,
    USAGE,
    STATUS,
    TOOL_CALL,
    TOOL_RESULT,
    LLM_USAGE,
    APPROVAL_REQUEST,
    SESSION_QUESTION_ASKED,
    PROMPT_ADMITTED,
    CONTEXT_PRUNE,
    ASSISTANT_RESPONDED,
    TOOL_CALLED,
    TOOL_RESULT_RECORDED,
    CONTEXT_TRUNCATED,
)
