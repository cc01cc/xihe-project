package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import tools.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class HookAdvisorRegistry {
    private static final Logger logger = LoggerFactory.getLogger(HookAdvisorRegistry.class);
    public static final String ACTION_APPROVAL_REQUESTED = "approval.requested";
    public static final Set<String> ALLOWED_ACTION_CLASSES = Set.of(
            ACTION_APPROVAL_REQUESTED,
            "user.question.asked",
            "run.context.assembled",
            "tool.surface.assembled",
            "skill.surface.assembled");
    public static final String ENABLED_FIELD = "enabled";
    private final List<HookAdvisor> advisors;
    private final Set<String> warnedUnregisteredKinds = ConcurrentHashMap.newKeySet();
    public HookAdvisorRegistry(List<HookAdvisor> advisors) {
        this.advisors = List.copyOf(advisors);
    }
    public List<HookAdvisor> advisors() {
        return advisors;
    }
    public List<HookAdvisor> byKind(String kind) {
        if (kind == null) {
            return List.of();
        }
        return advisors.stream().filter(advisor -> kind.equals(advisor.kind())).toList();
    }
    public List<HookAdvisor> advisorsFor(JsonNode hooks, String actionClass) {
        Set<String> kinds = subscribedKinds(hooks, actionClass);
        if (kinds.isEmpty()) {
            return List.of();
        }
        warnUnregisteredKinds(kinds, actionClass);
        return advisors.stream().filter(advisor -> kinds.contains(advisor.kind())).toList();
    }
    public Set<String> unregisteredKinds(JsonNode hooks, String actionClass) {
        Set<String> subscribed = subscribedKinds(hooks, actionClass);
        if (subscribed.isEmpty()) {
            return Set.of();
        }
        Set<String> unknown = new LinkedHashSet<>(subscribed);
        unknown.removeAll(registeredKinds());
        return Set.copyOf(unknown);
    }
    private Set<String> registeredKinds() {
        Set<String> registered = new LinkedHashSet<>();
        for (HookAdvisor advisor : advisors) {
            registered.add(advisor.kind());
        }
        return registered;
    }
    private void warnUnregisteredKinds(Set<String> subscribed, String actionClass) {
        Set<String> unknown = new LinkedHashSet<>(subscribed);
        unknown.removeAll(registeredKinds());
        for (String kind : unknown) {
            if (warnedUnregisteredKinds.add(actionClass + "\u0000" + kind)) {
                logger.warn("[LIFECYCLE] service=cp event=hook_advisor_kind_unregistered"
                                + " actionClass={} kind={} registeredKinds={}",
                        actionClass, kind, registeredKinds());
            }
        }
    }
    public static Set<String> subscribedKinds(JsonNode hooks, String actionClass) {
        if (hooks == null || actionClass == null || !hooks.isObject()) {
            return Set.of();
        }
        Set<String> kinds = new LinkedHashSet<>();
        for (JsonNode entry : hooks.path("advisors")) {
            JsonNode on = entry.path("on");
            if (!on.isArray()) {
                continue;
            }
            for (JsonNode action : on) {
                if (actionClass.equals(action.asText())) {
                    kinds.add(entry.path("kind").asText());
                }
            }
        }
        kinds.remove("");
        return Set.copyOf(kinds);
    }
    public static JsonNode validateSubscriptions(JsonNode hooks) {
        if (hooks == null || hooks.isNull()) {
            return null;
        }
        if (!hooks.isObject()) {
            throw invalid("hooks must be an object with an advisors array");
        }
        JsonNode advisors = hooks.path("advisors");
        if (!advisors.isArray() || advisors.isEmpty()) {
            throw invalid("hooks.advisors must be a non-empty array of {kind, on}");
        }
        for (JsonNode entry : advisors) {
            if (!entry.isObject()) {
                throw invalid("each hooks.advisors entry must be an object {kind, on}");
            }
            String kind = entry.path("kind").asText("");
            if (kind.isBlank()) {
                throw invalid("hooks.advisors[].kind must be a non-empty string");
            }
            JsonNode enabled = entry.get(ENABLED_FIELD);
            if (enabled != null && !enabled.isNull() && !enabled.isBoolean()) {
                throw invalid("hooks.advisors[].enabled must be boolean");
            }
            JsonNode on = entry.path("on");
            if (!on.isArray() || on.isEmpty()) {
                throw invalid("hooks.advisors[].on must be a non-empty array of action classes");
            }
            for (JsonNode action : on) {
                if (!ALLOWED_ACTION_CLASSES.contains(action.asText())) {
                    throw invalid("hooks.advisors[].on contains an unknown action class '"
                            + action.asText() + "'; allowed: " + ALLOWED_ACTION_CLASSES);
                }
            }
        }
        return hooks.deepCopy();
    }
    public static boolean isEnabled(JsonNode hooks, String kind, String actionClass) {
        if (hooks == null || kind == null || actionClass == null) {
            return false;
        }
        for (JsonNode entry : hooks.path("advisors")) {
            if (!kind.equals(entry.path("kind").asText(""))) {
                continue;
            }
            if (!declares(entry, actionClass)) {
                continue;
            }
            return isEnabled(entry, actionClass);
        }
        return false;
    }
    public static boolean isEnabled(JsonNode advisorEntry, String actionClass) {
        if (advisorEntry == null || actionClass == null || !advisorEntry.isObject()) {
            return false;
        }
        if (!declares(advisorEntry, actionClass)) {
            return false;
        }
        JsonNode enabled = advisorEntry.get(ENABLED_FIELD);
        if (enabled != null && enabled.isBoolean()) {
            return enabled.asBoolean();
        }
        return ACTION_APPROVAL_REQUESTED.equals(actionClass);
    }
    public static boolean hasEnabledGuard(JsonNode hooks) {
        if (hooks == null || !hooks.isObject()) {
            return false;
        }
        for (JsonNode entry : hooks.path("advisors")) {
            String kind = entry.path("kind").asText("");
            if (!isGuardKind(kind)) {
                continue;
            }
            JsonNode enabled = entry.get(ENABLED_FIELD);
            if (enabled == null || !enabled.isBoolean() || !enabled.asBoolean()) {
                continue;
            }
            for (JsonNode action : entry.path("on")) {
                if (isEnabled(entry, action.asText())) {
                    return true;
                }
            }
        }
        return false;
    }
    private static boolean isGuardKind(String kind) {
        return "guard".equals(kind) || kind.endsWith("-guard");
    }
    private static boolean declares(JsonNode advisorEntry, String actionClass) {
        for (JsonNode action : advisorEntry.path("on")) {
            if (actionClass.equals(action.asText())) {
                return true;
            }
        }
        return false;
    }
    private static CpApiException invalid(String detail) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail);
    }
}
