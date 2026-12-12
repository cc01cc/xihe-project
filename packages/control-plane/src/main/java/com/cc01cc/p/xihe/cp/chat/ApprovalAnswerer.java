package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.logging.LogRedactor;

public interface ApprovalAnswerer {
    String id();
    Answer answer(Ask ask);
    record Ask(String sessionId, String tool, String action, String details) {
    }
    enum Outcome {
        ALLOW, DENY, DEFER, UNAVAILABLE
    }
    record Answer(Outcome outcome, String reason) {
        private static final int MAX_REASON_LENGTH = 200;
        public Answer {
            if (outcome == null) {
                throw new IllegalArgumentException("outcome is required");
            }
            reason = safeReason(reason);
        }
        public static Answer allow(String reason) {
            return new Answer(Outcome.ALLOW, reason);
        }
        public static Answer deny(String reason) {
            return new Answer(Outcome.DENY, reason);
        }
        public static Answer defer(String reason) {
            return new Answer(Outcome.DEFER, reason);
        }
        public static Answer unavailable(String reason) {
            return new Answer(Outcome.UNAVAILABLE, reason);
        }
        private static String safeReason(String reason) {
            if (reason == null || reason.isBlank()) {
                return null;
            }
            String redacted = LogRedactor.redact(reason.trim());
            return redacted.length() <= MAX_REASON_LENGTH
                    ? redacted : redacted.substring(0, MAX_REASON_LENGTH) + "…";
        }
    }
}
