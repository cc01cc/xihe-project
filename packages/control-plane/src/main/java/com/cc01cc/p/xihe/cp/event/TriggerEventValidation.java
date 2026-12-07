package com.cc01cc.p.xihe.cp.event;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** Closed-set validation for immutable event drafts. */
public final class TriggerEventValidation {

    private static final int MAX_KEY = 200;

    private TriggerEventValidation() {
    }

    public static TriggerRecords.EventDraft requireValid(TriggerRecords.EventDraft draft) {
        requireText(draft.eventKey(), "eventKey", MAX_KEY);
        requireValue(draft.type(), "type");
        requireValue(draft.workspaceId(), "workspaceId");
        requireValue(draft.sourceKind(), "sourceKind");
        requireText(draft.sourceId(), "sourceId", MAX_KEY);
        requireValue(draft.actorKind(), "actorKind");
        requireText(draft.actorId(), "actorId", MAX_KEY);
        requireText(draft.subjectType(), "subjectType", 64);
        requireText(draft.subjectId(), "subjectId", MAX_KEY);
        requireValue(draft.visibility(), "visibility");
        requireValue(draft.occurredAt(), "occurredAt");
        requireValue(draft.payload(), "payload");
        if (draft.sourceKind() != draft.type().sourceKind()) {
            throw invalid("sourceKind does not match event type");
        }
        if (draft.visibility() != draft.type().visibility()) {
            throw invalid("visibility does not match event type");
        }
        if (draft.automationDepth() < 0 || draft.automationDepth() > 4) {
            throw invalid("automationDepth must be between 0 and 4");
        }
        if (draft.automationDepth() > 0 && draft.rootEventId() == null) {
            throw invalid("rootEventId is required when automationDepth > 0");
        }
        requirePayloadShape(draft.type(), draft.payload());
        return draft;
    }

    private static void requirePayloadShape(TriggerTypes.EventType type, ObjectNode payload) {
        switch (type) {
            case APPROVAL_REQUESTED -> requireFields(payload, "requestId", "runId", "sessionId",
                    "tool", "actionClass", "expiresAt");
            case USER_QUESTION_ASKED -> requireFields(payload, "questionId", "runId",
                    "sessionId", "onBehalfOfUserId", "subjectUserId");
            case CHAT_RUN_TERMINAL -> requireFields(payload, "runId", "sessionId", "status",
                    "terminalOutcome", "terminalAt");
            case JOB_TERMINAL -> requireFields(payload, "jobId", "status", "scope", "endedAt");
            case WORKSPACE_FILE_CHANGED -> requireFields(payload, "sourceEventId", "rootId", "path",
                    "changeType");
            case SCHEDULE_DUE -> requireFields(payload, "scheduleId", "occurrenceKey",
                    "scheduledFor", "ownerPrincipalId");
            case CALENDAR_STARTING_SOON -> requireFields(payload, "occurrenceId", "occurrenceKey",
                    "startsAt", "offsetSec");
            case WORKSPACE_TASK_COMPLETED -> {
                requireFields(payload, "taskId", "revision", "completedAt", "completedBy",
                        "ownerPrincipalId", "refs");
                if (!payload.path("refs").isArray()) {
                    throw invalid("event payload refs must be an array");
                }
            }
            case RUN_CONTEXT_ASSEMBLED -> {
                requireFields(payload, "runId", "sessionId", "budgetUsed", "budgetLimit",
                        "compressed", "sources", "refs");
                requireArray(payload, "sources");
                requireArray(payload, "refs");
            }
            case TOOL_SURFACE_ASSEMBLED -> {
                requireFields(payload, "runId", "sessionId", "toolMode", "taskSummary",
                        "availableTools", "allowedTools", "callHistory", "refs");
                requireArray(payload, "availableTools");
                requireArray(payload, "allowedTools");
                requireArray(payload, "callHistory");
                requireArray(payload, "refs");
            }
            case SKILL_SURFACE_ASSEMBLED -> {
                requireFields(payload, "runId", "sessionId", "taskSummary", "boundSkills",
                        "hitRecords", "refs");
                requireArray(payload, "boundSkills");
                requireArray(payload, "hitRecords");
                requireArray(payload, "refs");
            }
            case WEBHOOK_RECEIVED -> {
                requireFields(payload, "externalEventId", "receivedAt", "contentType",
                        "bodySha256", "body");
                if (!payload.path("body").isTextual()
                        || payload.path("bodySha256").asText().length() != 64) {
                    throw invalid("webhook payload body and bodySha256 are invalid");
                }
            }
        }
    }

    private static void requireArray(ObjectNode payload, String field) {
        if (!payload.path(field).isArray()) {
            throw invalid("event payload " + field + " must be an array");
        }
    }

    private static void requireFields(ObjectNode payload, String... names) {
        if (payload == null || !payload.isObject()) {
            throw invalid("event payload must be an object");
        }
        for (String name : names) {
            JsonNode value = payload.get(name);
            if (value == null || value.isNull()
                    || (value.isTextual() && value.asText().isBlank())) {
                throw invalid("event payload is missing " + name);
            }
        }
    }

    private static void requireText(String value, String name, int maxLength) {
        if (value == null || value.isBlank() || value.length() > maxLength) {
            throw invalid(name + " must be non-blank and at most " + maxLength + " characters");
        }
    }

    private static void requireValue(Object value, String name) {
        if (value == null) {
            throw invalid(name + " is required");
        }
    }

    private static IllegalArgumentException invalid(String message) {
        return new IllegalArgumentException("TRIGGER_INVALID: " + message);
    }
}
