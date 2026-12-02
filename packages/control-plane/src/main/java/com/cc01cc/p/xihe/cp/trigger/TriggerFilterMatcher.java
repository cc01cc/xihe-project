package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.HashSet;
import java.util.Set;

/** Applies only the closed filter keys. The matcher never evaluates user-provided expressions. */
public final class TriggerFilterMatcher {

    private TriggerFilterMatcher() {
    }

    public static boolean matches(TriggerRecords.Subscription subscription,
                                  TriggerRecords.EventFact event) {
        ObjectNode filter = subscription.filter();
        if (filter == null || filter.isEmpty()) {
            return true;
        }
        if (TriggerValidation.filterExcludesActor(filter)
                && subscription.ownerPrincipalKind().equals(event.actorKind().wireName())
                && subscription.ownerPrincipalId().toString().equals(event.actorId())) {
            return false;
        }
        JsonNode sessionIds = filter.get("sessionIds");
        if (sessionIds != null && !containsValue(sessionIds, event.payload().path("sessionId"))) {
            return false;
        }
        JsonNode runStatuses = filter.get("runStatuses");
        if (runStatuses != null && !containsValue(runStatuses, event.payload().path("status"))) {
            return false;
        }
        JsonNode jobStatuses = filter.get("jobStatuses");
        if (jobStatuses != null && !containsValue(jobStatuses, event.payload().path("status"))) {
            return false;
        }
        JsonNode changeTypes = filter.get("changeTypes");
        if (changeTypes != null && !containsValue(changeTypes, event.payload().path("changeType"))) {
            return false;
        }
        JsonNode actorKinds = filter.get("actorKinds");
        if (actorKinds != null && !containsValue(actorKinds,
                event.actorKind().wireName())) {
            return false;
        }
        JsonNode pathPrefixes = filter.get("pathPrefixes");
        if (pathPrefixes != null) {
            String path = event.payload().path("path").asText("");
            boolean matched = false;
            for (JsonNode prefix : pathPrefixes) {
                if (!path.isEmpty() && path.startsWith(prefix.asText())) {
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                return false;
            }
        }
        JsonNode refs = filter.get("refs");
        if (refs != null) {
            Set<String> wanted = new HashSet<>();
            refs.forEach(ref -> wanted.add(ref.asText()));
            JsonNode eventRefs = event.payload().path("refs");
            boolean matched = false;
            if (eventRefs.isArray()) {
                for (JsonNode ref : eventRefs) {
                    if (wanted.contains(ref.asText())) {
                        matched = true;
                        break;
                    }
                }
            }
            if (!matched) {
                return false;
            }
        }
        return true;
    }

    private static boolean containsValue(JsonNode values, JsonNode candidate) {
        if (!candidate.isTextual()) {
            return false;
        }
        String value = candidate.asText();
        for (JsonNode allowed : values) {
            if (allowed.asText().equals(value)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsValue(JsonNode values, String candidate) {
        for (JsonNode allowed : values) {
            if (allowed.asText().equals(candidate)) {
                return true;
            }
        }
        return false;
    }
}
