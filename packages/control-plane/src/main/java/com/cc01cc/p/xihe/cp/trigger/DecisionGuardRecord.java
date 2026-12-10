package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.logging.LogRedactor;

import java.util.List;

/**
 * task-1913: the decision vocabulary of the guard — deliberately NOT {@code HookVerdict}.
 *
 * <p>A delegated decision is described by what was decided ({@link Outcome}), for whom
 * ({@code onBehalfOfUserId}), how sure the guard was ({@code confidence}), whether the action can
 * be undone ({@code reversible}), what it was based on ({@code basisRefs}) and a bounded, display
 * safe reason. {@code DEFER} keeps the human answerable; it is never a silent allow.</p>
 */
public final class DecisionGuardRecord {

    /** Decision outcomes; only ALLOW/DENY may be recorded as an actual decision. */
    public enum Outcome {
        ALLOW("allow"),
        DENY("deny"),
        DEFER("defer");

        private final String wireName;

        Outcome(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }
    }

    /** Subjects the guard may decide on (the closed V274 vocabulary). */
    public enum SubjectKind {
        APPROVAL("approval"),
        USER_QUESTION("user_question");

        private final String wireName;

        SubjectKind(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }
    }

    /** Max display-safe reason length, matching the V274 decision-record column. */
    public static final int MAX_REASON_LENGTH = 500;
    /** Max basis reference length; refs are identifiers, not prose. */
    public static final int MAX_BASIS_REF_LENGTH = 200;
    /** Max basis references per decision (bounded write, bounded display). */
    public static final int MAX_BASIS_REFS = 8;

    private DecisionGuardRecord() {
    }

    /**
     * A decided outcome plus its basis. The compact constructor is the single sanitiser: reason
     * is redacted and truncated, refs are trimmed, de-duplicated and bounded, and an ALLOW/DENY
     * without a reason or basis is refused because an untraceable delegation is not a decision.
     */
    public record Decision(Outcome outcome, String onBehalfOfUserId, double confidence,
                           boolean reversible, List<String> basisRefs, String reason) {

        public Decision {
            if (outcome == null) {
                throw new IllegalArgumentException("outcome is required");
            }
            if (onBehalfOfUserId == null || onBehalfOfUserId.isBlank()) {
                throw new IllegalArgumentException("onBehalfOfUserId is required");
            }
            if (!Double.isFinite(confidence) || confidence < 0 || confidence > 1) {
                throw new IllegalArgumentException("confidence must be within [0,1]");
            }
            basisRefs = safeRefs(basisRefs);
            reason = safeReason(reason);
            if (outcome != Outcome.DEFER && (basisRefs.isEmpty() || reason == null)) {
                throw new IllegalArgumentException(
                        "an allow/deny needs at least one basis ref and a reason");
            }
        }

        /** A deferral: the human stays responsible; the reason says why the guard abstained. */
        public static Decision defer(String onBehalfOfUserId, double confidence,
                                     List<String> basisRefs, String reason) {
            return new Decision(Outcome.DEFER, onBehalfOfUserId, confidence, false, basisRefs,
                    reason);
        }

        public static Decision allow(String onBehalfOfUserId, double confidence,
                                     List<String> basisRefs, String reason) {
            return new Decision(Outcome.ALLOW, onBehalfOfUserId, confidence, true, basisRefs,
                    reason);
        }

        public static Decision deny(String onBehalfOfUserId, double confidence,
                                    List<String> basisRefs, String reason) {
            return new Decision(Outcome.DENY, onBehalfOfUserId, confidence, true, basisRefs,
                    reason);
        }

        private static List<String> safeRefs(List<String> refs) {
            if (refs == null || refs.isEmpty()) {
                return List.of();
            }
            List<String> cleaned = refs.stream()
                    .filter(ref -> ref != null && !ref.isBlank())
                    .map(ref -> {
                        String trimmed = ref.strip();
                        return trimmed.length() <= MAX_BASIS_REF_LENGTH
                                ? trimmed : trimmed.substring(0, MAX_BASIS_REF_LENGTH);
                    })
                    .distinct()
                    .limit(MAX_BASIS_REFS)
                    .toList();
            return List.copyOf(cleaned);
        }

        private static String safeReason(String reason) {
            if (reason == null || reason.isBlank()) {
                return null;
            }
            String redacted = LogRedactor.redact(reason.strip());
            return redacted.length() <= MAX_REASON_LENGTH
                    ? redacted : redacted.substring(0, MAX_REASON_LENGTH - 1) + "…";
        }
    }
}
