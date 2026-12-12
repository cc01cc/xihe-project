package com.cc01cc.p.xihe.cp.chat.service;

import java.util.UUID;

public interface JudgeModelClient {
    JudgeVerdict decide(JudgeRequest request) throws JudgeException;
    public record JudgeRequest(String modelProvider, String modelName, String prompt,
                               UUID sessionId, UUID runId) {
        public JudgeRequest(String modelProvider, String modelName, String prompt) {
            this(modelProvider, modelName, prompt, null, null);
        }
    }
    record JudgeVerdict(String verdictText, long promptTokens, long completionTokens, long latencyMs) {}
    final class JudgeException extends Exception {
        public enum Kind { FAILED, TIMEOUT }
        private final Kind kind;
        public JudgeException(Kind kind, String message) {
            super(message);
            this.kind = kind;
        }
        public JudgeException(Kind kind, String message, Throwable cause) {
            super(message, cause);
            this.kind = kind;
        }
        public Kind kind() {
            return kind;
        }
    }
}
