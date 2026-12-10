package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.auth.repository.UserQuestionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * PLAN-0660 V13 follow-up: durable background expiry for {@code user_questions}.
 *
 * <p>The read faces still settle overdue rows lazily, so a missed scheduler tick never leaves an
 * answerable card visible. This sweeper exists so rows nobody reads are also durably settled and
 * do not accumulate as {@code pending}. It is one global conditional update, not a read-then-write
 * loop, and therefore idempotent against the lazy paths.</p>
 *
 * <p>Test profiles disable it with {@code cp.user-question.expiry-sweep.enabled=false}; production
 * runs it every 60 seconds unless the interval property overrides that.</p>
 */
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

    /** One sweep at an explicit instant; tests drive this instead of waiting for the timer. */
    public int sweep(Instant now) {
        int changed = questions.settleExpiredAll(now);
        if (changed > 0) {
            logger.info("[LIFECYCLE] service=cp event=user_question_expiry_swept changed={}", changed);
        }
        return changed;
    }
}
