package com.cc01cc.p.xihe.cp.trigger;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Consumer-owned advice surface; verdict types never enter trigger.
 *
 * <p>Two fact shapes are supported without a second port: the approval-backed
 * {@link #findApproval}/{@link #evaluate} pair (task-1911 and earlier) and the assembled-surface
 * {@link #evaluateAssembled} form added by task-1912. The assembled form receives the event's own
 * payload — the guard advisors read exactly those fields — and answers an evaluation whose
 * presentation is settled on the delivery, because an assembled fact has no approval row to
 * patch.</p>
 */
public interface TriggerAdvicePort {

    record ApprovalView(String requestId, String state, String policySummary) {
    }

    interface AdviceEvaluation {

        boolean presented();

        /** The presented decision ({@code allow}/{@code ask}/{@code deny}) and its bounded reason. */
        Decision decision();

        String mergePolicySummary(String existing, Instant now);
    }

    /** The one presented outcome; {@code presented=false} always pairs with {@code null} values. */
    record Decision(boolean presented, String verdict, String reason) {

        public static Decision none() {
            return new Decision(false, null, null);
        }
    }

    boolean hasAdvisor(String advisorKind);

    Optional<ApprovalView> findApproval(String requestId);

    AdviceEvaluation evaluate(ApprovalView approval, UUID participantId,
                              UUID workspaceId, String advisorKind);

    /**
     * Evaluates one assembled-surface fact. The default is "no advice" so an older adapter keeps
     * compiling; the chat adapter overrides it.
     */
    default AdviceEvaluation evaluateAssembled(String eventType, Object payload, UUID sessionId,
                                               UUID runId, UUID principalId, UUID workspaceId,
                                               String advisorKind) {
        return noAdvice();
    }

    static AdviceEvaluation noAdvice() {
        return new AdviceEvaluation() {
            @Override
            public boolean presented() {
                return false;
            }

            @Override
            public Decision decision() {
                return Decision.none();
            }

            @Override
            public String mergePolicySummary(String existing, Instant now) {
                return existing;
            }
        };
    }
}
