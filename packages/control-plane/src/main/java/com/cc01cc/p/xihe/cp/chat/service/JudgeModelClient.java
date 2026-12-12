package com.cc01cc.p.xihe.cp.chat.service;

import java.util.UUID;

/**
 * The transport seam between CP's judge assembly and the model.
 *
 * <p>The interface is deliberately provider-agnostic: the concrete caller is the Agent-side
 * internal endpoint {@code POST /internal/v1/agent/judge/decide} (embedding-test precedent), and
 * the integration decides whether the model behind it speaks the OpenAI-compatible shape or a
 * dedicated decision API. Neither shape leaks into this seam.</p>
 *
 * <p>Failure contract (fail-closed): any transport/HTTP/timeout problem is reported
 * as a {@link JudgeException} — the service records it and returns "do not speak". A judge that
 * cannot answer never produces a synthetic verdict.</p>
 */
public interface JudgeModelClient {

    /** One judge invocation. Never returns null; throws {@link JudgeException} on any failure. */
    JudgeVerdict decide(JudgeRequest request) throws JudgeException;

    /**
     * What the judge needs: the model identity, the fully assembled prompt and the
     * owner context needed to issue a short-lived credential lease.
     *
     * <p>{@code sessionId}/{@code runId} are null at the seams that have no owner
     * context ({@code JudgeSeamPassiveMemoryJudge}): the real client
     * then fails closed per spec §2 instead of borrowing another session's credential.</p>
     */
    public record JudgeRequest(String modelProvider, String modelName, String prompt,
                               UUID sessionId, UUID runId) {

        /** Seam without owner context — the call fails closed. */
        public JudgeRequest(String modelProvider, String modelName, String prompt) {
            this(modelProvider, modelName, prompt, null, null);
        }
    }

    /** What the judge returned: the raw verdict text plus the metered facts. */
    record JudgeVerdict(String verdictText, long promptTokens, long completionTokens, long latencyMs) {}

    /** Transport failure. {@link Kind#TIMEOUT} is reported separately so the audit shows it. */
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
