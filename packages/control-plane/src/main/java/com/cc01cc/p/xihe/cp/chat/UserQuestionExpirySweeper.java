package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.auth.repository.UserQuestionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.time.Instant;

@Component
@ConditionalOnProperty(name = "cp.user-question.expiry-sweep.enabled",
        havingValue = "true", matchIfMissing = true)
public class UserQuestionExpirySweeper {
    private static final Logger logger = LoggerFactory.getLogger(UserQuestionExpirySweeper.class);
    private final UserQuestionRepository questions;
    public UserQuestionExpirySweeper(UserQuestionRepository questions) {
        this.questions = questions;
    }
    @Scheduled(fixedDelayString = "${cp.user-question.expiry-sweep-interval-ms:60000}")
    public void sweepScheduled() {
        sweep(Instant.now());
    }
    public int sweep(Instant now) {
        int changed = questions.settleExpiredAll(now);
        if (changed > 0) {
            logger.info("[LIFECYCLE] service=cp event=user_question_expiry_swept changed={}", changed);
        }
        return changed;
    }
}
