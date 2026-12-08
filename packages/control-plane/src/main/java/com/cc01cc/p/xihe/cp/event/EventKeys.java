package com.cc01cc.p.xihe.cp.event;

import java.util.Objects;

/**
 * Single event-key entry for the control plane.
 *
 * <p>Keys are wire or log facts. Business code should reference these constants instead of
 * repeating string literals. The root checker reads the {@code EventKey.of(...)} declarations
 * and validates owner/kind, duplicate keys, cross-module ownership and alias retirement.</p>
 */
public final class EventKeys {

    public static final EventKey TOKEN = EventKey.of("token", "chat", "sse");
    public static final EventKey DONE = EventKey.of("done", "chat", "sse");
    public static final EventKey ERROR = EventKey.of("error", "chat", "sse");
    public static final EventKey HEARTBEAT = EventKey.of("heartbeat", "platform", "sse");
    public static final EventKey CONNECTED = EventKey.of("connected", "platform", "user_sse");
    public static final EventKey APPROVAL_REQUEST =
            EventKey.of("approval_request", "approval", "sse");
    public static final EventKey APPROVAL_DECIDED =
            EventKey.of("approval_decided", "approval", "sse");
    public static final EventKey TOOL_EXEC_APPROVAL_REQUIRED =
            EventKey.of("tool_exec_approval_required", "approval", "sse");
    public static final EventKey TOOL_EXEC_DENIED =
            EventKey.of("tool_exec_denied", "approval", "sse");
    public static final EventKey DERIVED_STATE_CHANGED =
            EventKey.of("derived_state_changed", "notifications", "sse");
    public static final EventKey CONTEXT_SOURCES_CHANGED =
            EventKey.of("context_sources_changed", "context", "sse");
    public static final EventKey AGENT_PRINCIPAL_DISABLED =
            EventKey.of("agent_principal_disabled", "principal", "sse");
    public static final EventKey RUN_CHECKPOINT =
            EventKey.of("run_checkpoint", "chat", "sse");
    public static final EventKey USAGE = EventKey.of("usage", "chat", "sse");
    public static final EventKey CONTEXT_OVERFLOW_RETRY =
            EventKey.of("context_overflow_retry", "context", "sse");
    public static final EventKey CONTEXT_COMPACTION_CIRCUIT =
            EventKey.of("context_compaction_circuit", "context", "sse");
    public static final EventKey TRANSPORT_PROGRESS =
            EventKey.of("transport_progress", "chat", "sse");
    public static final EventKey TRANSPORT_ATTEMPT =
            EventKey.of("transport_attempt", "chat", "sse");
    public static final EventKey STATUS = EventKey.of("status", "chat", "sse");
    public static final EventKey TOOL_CALL = EventKey.of("tool_call", "chat", "sse");
    public static final EventKey TOOL_RESULT = EventKey.of("tool_result", "chat", "sse");

    public static final EventKey PARTICIPANT_NOTIFIED =
            EventKey.of("participant_notified", "notifications", "user_sse");
    public static final EventKey USER_QUESTION =
            EventKey.of("user_question", "notifications", "user_sse");
    public static final EventKey ANNOUNCEMENT_CHANGED =
            EventKey.of("announcement_changed", "notifications", "user_sse");
    public static final EventKey SECURITY_NOTICE_CREATED =
            EventKey.of("security_notice_created", "notifications", "user_sse");

    public static final EventKey SNAPSHOT_REQUIRED =
            EventKey.of("snapshot_required", "workspace", "workspace_event");
    public static final EventKey SCHEDULED_TASKS_CHANGED =
            EventKey.of("scheduled_tasks_changed", "workspace", "workspace_event");
    public static final EventKey PLUGIN_BINDING =
            EventKey.of("plugin_binding", "workspace", "workspace_event");
    public static final EventKey WORKSPACE_STATUS =
            EventKey.of("workspace_status", "workspace", "workspace_event");
    public static final EventKey FILE_CHANGED =
            EventKey.of("file_changed", "workspace", "workspace_event");
    public static final EventKey WORKSPACE_EVENT_ERROR =
            EventKey.of("workspace_event_error", "workspace", "workspace_event");

    /**
     * task-1660: canonical log key retired from the BL-303 alias
     * `session_messages_pagination_required` (alias window closed 2026-11-19).
     */
    public static final EventKey MESSAGES_PAGE_REQUIRED =
            EventKey.of("messages_page_required", "messages", "log");

    private EventKeys() {
    }

    /** One declared event key with its ownership and surface kind. */
    public record EventKey(String key, String owner, String kind) {

        public EventKey {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(owner, "owner");
            Objects.requireNonNull(kind, "kind");
            if (key.isBlank() || owner.isBlank() || kind.isBlank()) {
                throw new IllegalArgumentException("event key, owner and kind must be non-blank");
            }
        }

        public static EventKey of(String key, String owner, String kind) {
            return new EventKey(key, owner, kind);
        }
    }
}
