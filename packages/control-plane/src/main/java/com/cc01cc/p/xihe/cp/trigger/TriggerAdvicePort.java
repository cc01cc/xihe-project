package com.cc01cc.p.xihe.cp.trigger;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** Consumer-owned approval advice surface; verdict types never enter trigger. */
public interface TriggerAdvicePort {

    record ApprovalView(String requestId, String state, String policySummary) {
    }

    interface AdviceEvaluation {

        boolean presented();

        String mergePolicySummary(String existing, Instant now);
    }

    boolean hasAdvisor(String advisorKind);

    Optional<ApprovalView> findApproval(String requestId);

    AdviceEvaluation evaluate(ApprovalView approval, UUID participantId,
                              UUID workspaceId, String advisorKind);
}
