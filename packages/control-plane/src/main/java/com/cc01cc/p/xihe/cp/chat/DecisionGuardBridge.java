package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.trigger.DecisionGuardAsk;
import com.cc01cc.p.xihe.cp.trigger.DecisionGuardPort;
import com.cc01cc.p.xihe.cp.trigger.DecisionGuardRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import java.util.UUID;

@Component
public class DecisionGuardBridge implements DecisionGuardPort {
    private static final Logger logger = LoggerFactory.getLogger(DecisionGuardBridge.class);
    private final DecisionGuardAnswerer answerer;
    private final ApprovalService approvalService;
    private final UserQuestionService userQuestionService;
    public DecisionGuardBridge(DecisionGuardAnswerer answerer, ApprovalService approvalService,
                               UserQuestionService userQuestionService) {
        this.answerer = answerer;
        this.approvalService = approvalService;
        this.userQuestionService = userQuestionService;
    }
    @Override
    public DecisionGuardRecord.Decision evaluate(DecisionGuardAsk ask) {
        return answerer.evaluate(ask);
    }
    @Override
    public boolean apply(DecisionGuardAsk ask, DecisionGuardRecord.Outcome outcome) {
        if (ask == null || outcome == null || outcome == DecisionGuardRecord.Outcome.DEFER) {
            return false;
        }
        String represented = ask.representedUserId().toString();
        if (ask.subjectKind() == DecisionGuardRecord.SubjectKind.APPROVAL) {
            return applyApproval(ask, represented, outcome);
        }
        return applyQuestion(ask, represented, outcome);
    }
    private boolean applyApproval(DecisionGuardAsk ask, String represented,
                                  DecisionGuardRecord.Outcome outcome) {
        if (ask.workspaceId() == null) {
            return false;
        }
        try {
            UUID requestId = UUID.fromString(ask.subjectId());
            approvalService.decide(requestId.toString(), represented,
                    ask.workspaceId().toString(), ApprovalDecision.fromApproved(
                    outcome == DecisionGuardRecord.Outcome.ALLOW));
            return true;
        } catch (RuntimeException refused) {
            logger.warn("[LIFECYCLE] service=cp event=guard_approval_apply_refused requestId={}"
                    + " failureType={}", ask.subjectId(), refused.getClass().getName());
            return false;
        }
    }
    private boolean applyQuestion(DecisionGuardAsk ask, String represented,
                                  DecisionGuardRecord.Outcome outcome) {
        if (ask.workspaceId() == null) {
            return false;
        }
        try {
            UUID questionId = UUID.fromString(ask.subjectId());
            if (outcome == DecisionGuardRecord.Outcome.DENY) {
                return false;
            }
            userQuestionService.answerOnBehalf(questionId, ask.guardPrincipalId().toString(),
                    represented, ask.answerBody(), ask.workspaceId().toString());
            return true;
        } catch (RuntimeException refused) {
            logger.warn("[LIFECYCLE] service=cp event=guard_question_apply_refused questionId={}"
                    + " failureType={}", ask.subjectId(), refused.getClass().getName());
            return false;
        }
    }
}
