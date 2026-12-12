package com.cc01cc.p.xihe.cp.trigger;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface TriggerAdvicePort {
    record ApprovalView(String requestId, String state, String policySummary) {
    }
    interface AdviceEvaluation {
        boolean presented();
        Decision decision();
        String mergePolicySummary(String existing, Instant now);
    }
    record Decision(boolean presented, String verdict, String reason) {
        public static Decision none() {
            return new Decision(false, null, null);
        }
    }
    boolean hasAdvisor(String advisorKind);
    Optional<ApprovalView> findApproval(String requestId);
    AdviceEvaluation evaluate(ApprovalView approval, UUID participantId,
                              UUID workspaceId, String advisorKind);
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
