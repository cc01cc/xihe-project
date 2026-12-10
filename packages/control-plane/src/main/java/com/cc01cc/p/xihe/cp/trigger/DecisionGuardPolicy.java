package com.cc01cc.p.xihe.cp.trigger;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * task-1913: the pure decision rule of the guard.
 *
 * <p>The guard is the user's proxy, never the Agent's own decision maker and never the Leader's
 * superior. It answers ONLY when all of the following hold: the user explicitly granted
 * {@code DECIDE_ON_BEHALF}; an enabled profile belongs to the same user; the action class is in
 * the low-risk reversible set; the subject belongs to the represented user; and the profile
 * confidence meets the threshold. Everything outside that box — no grant, no profile, out of
 * scope, irreversible, destructive, credential, permission, delete or cross-user — is
 * {@code DEFER}, and an explicit user deny preference is {@code DENY}.</p>
 */
public final class DecisionGuardPolicy {

    /** Default minimum confidence; a profile may only raise it. */
    public static final double DEFAULT_MIN_CONFIDENCE = 0.80;

    /** The only action classes the default personal profile may auto-decide. */
    public static final Set<String> LOW_RISK_ACTION_CLASSES = Set.of("read", "write");

    /** Action classes that can never be delegated, even with an ALLOW preference. */
    public static final Set<String> NEVER_DELEGABLE = Set.of(
            "delete", "credential_use", "credential_reveal", "credential_manage",
            "credential", "approve", "CREATE_ACCOUNT", "MANAGE_ROLES", "GRANT_ANY_ATOM",
            "MANAGE_WORKSPACE_AGENTS", "MANAGE_WORKSPACE_MEMBERS", "MANAGE_AGENT_PRINCIPALS",
            "AGENT_OWNER_BREAK_GLASS", "AGENT_OWNER_TRANSFER",
            "VIEW_SECRET_CONTENT", "MANAGE_SKILL_LIBRARY", "MANAGE_SECRETS");

    private DecisionGuardPolicy() {
    }

    /**
     * The decision inputs were already derived server-side: the represented user comes from the
     * grant/row, never from the request body.
     */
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

    /** One evaluation: the decision plus the concrete reason code used for the decision record. */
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
        // Both gates must pass: the action must be low-risk by class, AND the user's profile
        // must name that class. An empty user list is "nothing delegated", not "everything".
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
