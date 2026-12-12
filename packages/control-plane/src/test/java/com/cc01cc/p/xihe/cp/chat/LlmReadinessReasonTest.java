package com.cc01cc.p.xihe.cp.chat;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LlmReadinessReasonTest {
    @Test
    void missingEffectiveModelIsActionableAndNotLayerSpecific() {
        LlmReadinessReason.Diagnosis diagnosis = LlmReadinessReason.effectiveModelMissing();
        assertEquals(LlmReadinessReason.EFFECTIVE_MODEL_MISSING, diagnosis.reason());
        assertTrue(diagnosis.detail().contains("Agent default model"), diagnosis.detail());
        assertTrue(diagnosis.detail().contains("workspace/user/instance"), diagnosis.detail());
        assertTrue(!diagnosis.detail().contains("instance 层未配置"), diagnosis.detail());
    }
}
