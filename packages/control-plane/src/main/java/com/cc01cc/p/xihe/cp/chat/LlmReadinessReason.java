package com.cc01cc.p.xihe.cp.chat;

/**
 * Why the CP effective-model gate answered {@code LLM_NOT_CONFIGURED}.
 *
 * <p>The wire code stays stable; only the additive {@code reason}/{@code detail} is diagnostic. A
 * user- or workspace-layer profile is no longer described as "instance missing": by the time this
 * diagnosis is produced, the shared Session → Agent-intent → profile chain has already found no
 * effective model at any layer.</p>
 */
final class LlmReadinessReason {

    /** No Session binding, no Agent intent and no effective profile at workspace/user/instance. */
    static final String EFFECTIVE_MODEL_MISSING = "effective_model_missing";

    record Diagnosis(String reason, String detail) {
    }

    private LlmReadinessReason() {
    }

    static Diagnosis effectiveModelMissing() {
        return new Diagnosis(EFFECTIVE_MODEL_MISSING,
                "No effective model is configured. Set an Agent default model or a workspace/user/"
                        + "instance model-config profile, then retry.");
    }
}
