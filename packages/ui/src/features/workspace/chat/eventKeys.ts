export type EventKind =
    | "sse"
    | "user_sse"
    | "workspace_event"
    | "agent_event"
    | "channel_event"
    | "log";

// 该联合必须与 `packages/xhkit/src/gates/check-event-keys.mts` 的 KINDS 一致：
// 声明未登记的 kind 会被根门判 unknown-kind。

export interface EventKey {
    readonly key: string;
    readonly owner: string;
    readonly kind: EventKind;
}

function eventKey(key: string, owner: string, kind: EventKind): EventKey {
    return Object.freeze({ key, owner, kind });
}

/** Single event-key entry for the UI module. */
export const EventKeys = {
    TOKEN: eventKey("token", "chat", "sse"),
    DONE: eventKey("done", "chat", "sse"),
    ERROR: eventKey("error", "chat", "sse"),
    HEARTBEAT: eventKey("heartbeat", "platform", "sse"),
    CONNECTED: eventKey("connected", "platform", "user_sse"),
    APPROVAL_REQUEST: eventKey("approval_request", "approval", "sse"),
    APPROVAL_DECIDED: eventKey("approval_decided", "approval", "sse"),
    TOOL_EXEC_APPROVAL_REQUIRED: eventKey(
        "tool_exec_approval_required",
        "approval",
        "sse",
    ),
    TOOL_EXEC_DENIED: eventKey("tool_exec_denied", "approval", "sse"),
    DERIVED_STATE_CHANGED: eventKey("derived_state_changed", "notifications", "sse"),
    CONTEXT_SOURCES_CHANGED: eventKey("context_sources_changed", "context", "sse"),
    RUN_CHECKPOINT: eventKey("run_checkpoint", "chat", "sse"),
    USAGE: eventKey("usage", "chat", "sse"),
    CONTEXT_OVERFLOW_RETRY: eventKey("context_overflow_retry", "context", "sse"),
    CONTEXT_COMPACTION_CIRCUIT: eventKey(
        "context_compaction_circuit",
        "context",
        "sse",
    ),
    TRANSPORT_PROGRESS: eventKey("transport_progress", "chat", "sse"),
    TRANSPORT_ATTEMPT: eventKey("transport_attempt", "chat", "sse"),
    STATUS: eventKey("status", "chat", "sse"),
    TOOL_CALL: eventKey("tool_call", "chat", "sse"),
    TOOL_RESULT: eventKey("tool_result", "chat", "sse"),

    PARTICIPANT_NOTIFIED: eventKey("participant_notified", "notifications", "user_sse"),
    USER_QUESTION: eventKey("user_question", "notifications", "user_sse"),
    ANNOUNCEMENT_CHANGED: eventKey("announcement_changed", "notifications", "user_sse"),
    SECURITY_NOTICE_CREATED: eventKey("security_notice_created", "notifications", "user_sse"),

    SNAPSHOT_REQUIRED: eventKey("snapshot_required", "workspace", "workspace_event"),
    SCHEDULED_TASKS_CHANGED: eventKey(
        "scheduled_tasks_changed",
        "workspace",
        "workspace_event",
    ),
    PLUGIN_BINDING: eventKey("plugin_binding", "workspace", "workspace_event"),
    WORKSPACE_STATUS: eventKey("workspace_status", "workspace", "workspace_event"),
    FILE_CHANGED: eventKey("file_changed", "workspace", "workspace_event"),
    WORKSPACE_EVENT_ERROR: eventKey(
        "workspace_event_error",
        "workspace",
        "workspace_event",
    ),
} as const;
