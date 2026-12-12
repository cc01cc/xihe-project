package com.cc01cc.p.xihe.cp.chat;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import java.util.List;

@Component
public class AnswererChain {
    private static final Logger logger = LoggerFactory.getLogger(AnswererChain.class);
    public static final String ANSWERER_NONE = "none";
    private final List<ApprovalAnswerer> answerers;
    public AnswererChain(List<ApprovalAnswerer> answerers) {
        this.answerers = List.copyOf(answerers);
    }
    public record Resolution(String answerer, ApprovalAnswerer.Outcome outcome, String reason) {
    }
    public Resolution resolve(ApprovalAnswerer.Ask ask) {
        ApprovalAnswerer.Answer deferred = null;
        String deferredBy = null;
        for (ApprovalAnswerer answerer : answerers) {
            ApprovalAnswerer.Answer answer = safeAnswer(answerer, ask);
            ApprovalAnswerer.Outcome outcome = answer.outcome();
            if (outcome == ApprovalAnswerer.Outcome.ALLOW
                    || outcome == ApprovalAnswerer.Outcome.DENY) {
                return new Resolution(answererId(answerer), outcome, answer.reason());
            }
            if (outcome == ApprovalAnswerer.Outcome.DEFER && deferred == null) {
                deferred = answer;
                deferredBy = answererId(answerer);
            }
        }
        if (deferred != null) {
            return new Resolution(deferredBy, deferred.outcome(), deferred.reason());
        }
        return new Resolution(ANSWERER_NONE, ApprovalAnswerer.Outcome.UNAVAILABLE,
                "no answerer is available");
    }
    private ApprovalAnswerer.Answer safeAnswer(ApprovalAnswerer answerer, ApprovalAnswerer.Ask ask) {
        try {
            ApprovalAnswerer.Answer answer = answerer.answer(ask);
            if (answer == null) {
                logger.warn("[LIFECYCLE] service=cp event=approval_answerer_misbehaved"
                        + " answerer={} reason=null_answer", answererId(answerer));
                return ApprovalAnswerer.Answer.unavailable("answerer returned no answer");
            }
            return answer;
        } catch (RuntimeException e) {
            logger.warn("[LIFECYCLE] service=cp event=approval_answerer_failed answerer={} failureType={}",
                    answererId(answerer), e.getClass().getName());
            return ApprovalAnswerer.Answer.unavailable("answerer failed");
        }
    }
    private static String answererId(ApprovalAnswerer answerer) {
        try {
            String id = answerer.id();
            return id == null || id.isBlank() ? "unknown" : id;
        } catch (RuntimeException e) {
            return "unknown";
        }
    }
}
