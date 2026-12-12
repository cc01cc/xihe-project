package com.cc01cc.p.xihe.cp.chat;

final class LlmReadinessReason {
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
