package com.cc01cc.p.xihe.cp.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "cp.memory.promotion")
public class AgentMemoryPromotionProperties {
    private boolean lowRiskEnabled = false;
    private float minimumConfidence = 0.95f;
    public boolean isLowRiskEnabled() {
        return lowRiskEnabled;
    }
    public void setLowRiskEnabled(boolean lowRiskEnabled) {
        this.lowRiskEnabled = lowRiskEnabled;
    }
    public float getMinimumConfidence() {
        return minimumConfidence;
    }
    public void setMinimumConfidence(float minimumConfidence) {
        if (Float.isNaN(minimumConfidence) || minimumConfidence < 0f || minimumConfidence > 1f) {
            throw new IllegalArgumentException(
                    "cp.memory.promotion.minimum-confidence must be within 0..1");
        }
        this.minimumConfidence = minimumConfidence;
    }
}
