package com.cc01cc.p.xihe.cp.trigger;

import java.util.List;
import java.util.Locale;
import java.util.Set;

public final class DecisionGuardPolicy {
    public static final double DEFAULT_MIN_CONFIDENCE = 0.80;
    public static final Set<String> LOW_RISK_ACTION_CLASSES = Set.of("read", "write");
    public static final Set<String> NEVER_DELEGABLE = Set.of(
            "delete", "credential_use", "credential_reveal", "credential_manage",
            "credential", "approve", "CREATE_ACCOUNT", "MANAGE_ROLES", "GRANT_ANY_ATOM",
            "MANAGE_WORKSPACE_AGENTS", "MANAGE_WORKSPACE_MEMBERS", "MANAGE_AGENT_PRINCIPALS",
            "AGENT_OWNER_BREAK_GLASS", "AGENT_OWNER_TRANSFER",
            "VIEW_SECRET_CONTENT", "MANAGE_SKILL_LIBRARY", "MANAGE_SECRETS");
    private DecisionGuardPolicy() {
    }
    public record Facts(String representedUserId, String subjectUserId, String actionClass,
                        String tool, boolean grantPresent, boolean profileEnabled,
                        double profileConfidence, double minConfidence,
                        List<String> allowActionClasses, List<String> denyActionClasses,
                        List<String> basisRefs) {
        public Facts {
            allowActionClasses = allowActionClasses == null ? List.of()
                    : List.copyOf(allowActionClasses);
            denyActionClasses = denyActionClasses == null ? List.of()
                    : List.copyOf(denyActionClasses);
            basisRefs = basisRefs == null ? List.of() : List.copyOf(basisRefs);
        }
    }
    public record Verdict(DecisionGuardRecord.Decision decision, String reasonCode) {
    }
    public static Verdict evaluate(Facts facts) {
        if (facts == null || facts.representedUserId() == null) {
            throw new IllegalArgumentException("decision facts are required");
        }
        String action = normalize(facts.actionClass());
        String represented = facts.representedUserId().strip();
        if (!facts.grantPresent()) {
            return defer(facts, "no_grant");
        }
        if (!facts.profileEnabled()) {
            return defer(facts, "profile_disabled");
        }
        if (!sameSubjectUser(facts.subjectUserId(), represented)) {
            return defer(facts, "cross_user");
        }
        if (isNeverDelegable(action)) {
            return defer(facts, "sensitive_action");
        }
        if (!isLowRisk(action, facts.allowActionClasses())) {
            return defer(facts, "out_of_scope");
        }
        if (facts.profileConfidence() < effectiveThreshold(facts)) {
            return defer(facts, "below_confidence");
        }
        if (deniedByUser(action, facts.denyActionClasses())) {
            return new Verdict(DecisionGuardRecord.Decision.deny(represented,
                    facts.profileConfidence(), facts.basisRefs(),
                    "user preference denies " + safeAction(action)), "user_denied");
        }
        return new Verdict(DecisionGuardRecord.Decision.allow(represented,
                facts.profileConfidence(), facts.basisRefs(),
                "low-risk reversible " + safeAction(action) + " within the user's grant"),
                "allowed");
    }
    private static Verdict defer(Facts facts, String code) {
        return new Verdict(DecisionGuardRecord.Decision.defer(facts.representedUserId(),
                Math.max(0.0, Math.min(1.0, facts.profileConfidence())), facts.basisRefs(),
                "deferred: " + code), code);
    }
    private static double effectiveThreshold(Facts facts) {
        return Math.max(DEFAULT_MIN_CONFIDENCE, Math.min(1.0, facts.minConfidence()));
    }
    private static boolean sameSubjectUser(String subjectUserId, String representedUserId) {
        return subjectUserId != null
                && subjectUserId.strip().equalsIgnoreCase(representedUserId);
    }
    private static boolean isNeverDelegable(String action) {
        return NEVER_DELEGABLE.stream().anyMatch(forbidden ->
                forbidden.equalsIgnoreCase(action));
    }
    private static boolean isLowRisk(String action, List<String> allowActionClasses) {
        return LOW_RISK_ACTION_CLASSES.contains(action)
                && allowActionClasses.stream().anyMatch(item -> item.equalsIgnoreCase(action));
    }
    private static boolean deniedByUser(String action, List<String> denyActionClasses) {
        return denyActionClasses.stream().anyMatch(item -> item.equalsIgnoreCase(action)
                || item.equals("*"));
    }
    private static String normalize(String actionClass) {
        return actionClass == null ? "" : actionClass.strip().toLowerCase(Locale.ROOT);
    }
    private static String safeAction(String action) {
        String text = action == null || action.isBlank() ? "action" : action;
        return text.length() <= 64 ? text : text.substring(0, 64);
    }
}
