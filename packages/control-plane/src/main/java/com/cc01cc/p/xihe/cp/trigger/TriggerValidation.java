package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerJson;
import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/** Closed-set validation shared by subscription writes and event registration. */
public final class TriggerValidation {

    private static final int MAX_TEXT = 2000;
    private static final Set<String> FILTER_KEYS = Set.of(
            "sessionIds", "runStatuses", "jobStatuses", "pathPrefixes", "changeTypes",
            "actorKinds", "excludeActor", "refs");

    private TriggerValidation() {
    }

    public static TriggerRecords.Subscription requireValidSubscription(
            UUID workspaceId,
            String ownerPrincipalKind,
            UUID ownerPrincipalId,
            TriggerTypes.EventType eventType,
            ObjectNode filter,
            TriggerTypes.HandlerKind handlerKind,
            TriggerTypes.ActionKind actionKind,
            ObjectNode actionSpec,
            String createdByPrincipalKind,
            UUID createdByPrincipalId) {
        requireValue(workspaceId, "workspaceId");
        if (!"user".equals(ownerPrincipalKind) && !"agent".equals(ownerPrincipalKind)) {
            throw invalid("ownerPrincipalKind must be user or agent");
        }
        requireValue(ownerPrincipalId, "ownerPrincipalId");
        requireValue(eventType, "eventType");
        requireValue(handlerKind, "handlerKind");
        requireValue(actionKind, "actionKind");
        requireValue(actionSpec, "actionSpec");
        if (!"user".equals(createdByPrincipalKind) && !"agent".equals(createdByPrincipalKind)
                && !"system".equals(createdByPrincipalKind)) {
            throw invalid("createdByPrincipalKind must be user, agent or system");
        }
        requireValue(createdByPrincipalId, "createdByPrincipalId");
        if (handlerKind != TriggerTypes.requiredHandler(actionKind)) {
            throw invalid("handlerKind does not match actionKind");
        }
        if (!TriggerTypes.actionAllowed(actionKind, eventType)) {
            throw invalid("actionKind is not allowed for eventType");
        }
        ObjectNode safeFilter = TriggerJson.objectNode(filter);
        validateFilter(safeFilter);
        validateActionSpec(eventType, actionKind, actionSpec);
        return new TriggerRecords.Subscription(UUID.randomUUID(), workspaceId, ownerPrincipalKind,
                ownerPrincipalId, eventType, safeFilter, handlerKind, actionKind, actionSpec.deepCopy(),
                true, null, 0, createdByPrincipalKind, createdByPrincipalId);
    }

    public static TriggerRecords.NotifyHumanSpec notifyHumanSpec(ObjectNode actionSpec) {
        if (actionSpec == null || !actionSpec.isObject()) {
            throw invalid("notify_human actionSpec must be an object");
        }
        Set<String> keys = fieldNames(actionSpec);
        if (!keys.equals(Set.of("selector", "title", "body"))
                && !keys.equals(Set.of("selector", "title"))) {
            throw invalid("notify_human actionSpec accepts only selector, title and body");
        }
        TriggerTypes.RecipientSelector selector =
                TriggerTypes.RecipientSelector.fromWire(actionSpec.path("selector").asText());
        String title = requiredString(actionSpec, "title", 200);
        String body = optionalString(actionSpec, "body", MAX_TEXT);
        return new TriggerRecords.NotifyHumanSpec(selector, title, body);
    }

    public static boolean filterExcludesActor(ObjectNode filter) {
        return filter != null && filter.path("excludeActor").asBoolean(false);
    }

    private static void validateFilter(ObjectNode filter) {
        for (String key : fieldNames(filter)) {
            if (!FILTER_KEYS.contains(key)) {
                throw invalid("filter key is not in the closed set: " + key);
            }
        }
        requireStringArray(filter, "sessionIds", true, 100, 36);
        requireStringArray(filter, "runStatuses", false, 20, 32);
        requireStringArray(filter, "jobStatuses", false, 20, 32);
        requireStringArray(filter, "pathPrefixes", false, 32, 512);
        requireStringArray(filter, "changeTypes", false, 20, 32);
        requireStringArray(filter, "refs", false, 32, 200);
        JsonNode actorKinds = filter.get("actorKinds");
        if (actorKinds != null) {
            requireStringArray(filter, "actorKinds", false, 3, 16);
            for (JsonNode actor : actorKinds) {
                TriggerTypes.ActorKind.fromWire(actor.asText());
            }
        }
        JsonNode excludeActor = filter.get("excludeActor");
        if (excludeActor != null && !excludeActor.isBoolean()) {
            throw invalid("filter.excludeActor must be boolean");
        }
    }

    private static void validateActionSpec(TriggerTypes.EventType eventType,
                                            TriggerTypes.ActionKind actionKind,
                                            ObjectNode actionSpec) {
        switch (actionKind) {
            case NOTIFY_HUMAN -> notifyHumanSpec(actionSpec);
            case ADVISE -> {
                Set<String> keys = fieldNames(actionSpec);
                if (!keys.isEmpty() && !keys.equals(Set.of("advisorKind"))) {
                    throw invalid("advise actionSpec accepts only advisorKind");
                }
                JsonNode kind = actionSpec.get("advisorKind");
                boolean requiresKind = eventType != TriggerTypes.EventType.APPROVAL_REQUESTED
                        && (eventType == TriggerTypes.EventType.USER_QUESTION_ASKED
                        || eventType == TriggerTypes.EventType.RUN_CONTEXT_ASSEMBLED
                        || eventType == TriggerTypes.EventType.TOOL_SURFACE_ASSEMBLED
                        || eventType == TriggerTypes.EventType.SKILL_SURFACE_ASSEMBLED);
                if (requiresKind && kind == null) {
                    throw invalid("actionSpec.advisorKind is required for " + eventType.wireName());
                }
                if (kind != null && (!kind.isTextual() || kind.asText().isBlank()
                        || kind.asText().length() > 64)) {
                    throw invalid("actionSpec.advisorKind must be a non-blank string within "
                            + "64 characters");
                }
            }
            case DECIDE_ON_BEHALF -> {
                Set<String> keys = fieldNames(actionSpec);
                if (!keys.equals(Set.of("advisorKind"))) {
                    throw invalid("decide_on_behalf actionSpec requires only advisorKind");
                }
                JsonNode kind = actionSpec.get("advisorKind");
                if (!kind.isTextual() || kind.asText().isBlank()
                        || kind.asText().length() > 64) {
                    throw invalid("actionSpec.advisorKind must be a non-blank string within "
                            + "64 characters");
                }
            }
            case WAKE_AGENT -> TriggerActionSpec.wakeAgent(actionSpec);
            case START_AGENT_RUN -> TriggerActionSpec.startAgentRun(actionSpec);
            case START_WORKSPACE_JOB -> TriggerActionSpec.startWorkspaceJob(actionSpec);
        }
    }

    private static void requireStringArray(ObjectNode object, String key, boolean uuidValues,
                                           int maxItems, int maxLength) {
        JsonNode value = object.get(key);
        if (value == null) {
            return;
        }
        if (!value.isArray()) {
            throw invalid("filter." + key + " must be an array");
        }
        ArrayNode array = (ArrayNode) value;
        if (array.size() > maxItems) {
            throw invalid("filter." + key + " has too many items");
        }
        Set<String> unique = new HashSet<>();
        for (JsonNode item : array) {
            if (!item.isTextual()) {
                throw invalid("filter." + key + " items must be strings");
            }
            String text = item.asText();
            if (text.isBlank() || text.length() > maxLength) {
                throw invalid("filter." + key + " contains an invalid value");
            }
            if (uuidValues) {
                UUID.fromString(text);
            }
            if (!unique.add(text)) {
                throw invalid("filter." + key + " contains a duplicate");
            }
        }
    }

    private static Set<String> fieldNames(ObjectNode object) {
        return new HashSet<>(object.propertyNames());
    }

    private static String requiredString(ObjectNode object, String key, int maxLength) {
        JsonNode value = object.get(key);
        if (value == null || !value.isTextual() || value.asText().isBlank()
                || value.asText().length() > maxLength) {
            throw invalid("actionSpec." + key + " must be a non-blank string within "
                    + maxLength + " characters");
        }
        return value.asText();
    }

    private static String optionalString(ObjectNode object, String key, int maxLength) {
        JsonNode value = object.get(key);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isTextual() || value.asText().length() > maxLength) {
            throw invalid("actionSpec." + key + " must be a string within "
                    + maxLength + " characters");
        }
        String text = value.asText();
        return text.isBlank() ? null : text;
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
